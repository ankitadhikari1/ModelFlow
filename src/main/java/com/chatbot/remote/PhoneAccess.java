package com.chatbot.remote;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import com.chatbot.tools.HostPlatform;

import jakarta.annotation.PreDestroy;

/**
 * Shares the browser companion with the user's other devices through Tailscale Serve (/phone). The companion
 * keeps listening only on 127.0.0.1; {@code tailscale serve} gives devices signed in to the same Tailscale
 * account a private HTTPS address. Serve runs in the foreground as a child process, so sharing ends with
 * /phone off or when ModelFlow exits.
 */
@Component
@Profile("remote")
public class PhoneAccess {

	private static final Pattern TS_URL = Pattern.compile("(https://[A-Za-z0-9.-]+\\.ts\\.net)/?");
	private static final Pattern ENABLE_URL = Pattern.compile("(https://login\\.tailscale\\.com/\\S+)");
	private static final Pattern READY = Pattern.compile("Available within your tailnet|Press Ctrl\\+C to exit|\\|-- proxy",
			Pattern.CASE_INSENSITIVE);

	private final int port;
	private final String configuredBinary;
	private Process serve;
	private String url;

	public PhoneAccess(@Value("${server.port:8765}") int port, @Value("${MODELFLOW_TAILSCALE:}") String configuredBinary) {
		this.port = port;
		this.configuredBinary = configuredBinary;
		// A child process outlives the JVM unless stopped, which would keep sharing after ModelFlow quits.
		// The hook covers every exit path (exit command, Ctrl+C, closed terminal); only a forced kill skips it.
		Runtime.getRuntime().addShutdownHook(new Thread(this::stop, "phone-access-stop"));
	}

	public synchronized Optional<String> url() {
		return serve != null && serve.isAlive() ? Optional.ofNullable(url) : Optional.empty();
	}

	/** Where the Tailscale command line is, if installed. */
	public Optional<Path> tailscale() {
		if (configuredBinary != null && !configuredBinary.isBlank()) {
			Path configured = Path.of(configuredBinary);
			return Files.isExecutable(configured) ? Optional.of(configured) : Optional.empty();
		}
		Optional<Path> onPath = HostPlatform.findExecutable("tailscale");
		if (onPath.isPresent()) {
			return onPath;
		}
		List<String> candidates = switch (HostPlatform.OS) {
			case MAC -> List.of("/Applications/Tailscale.app/Contents/MacOS/Tailscale", "/usr/local/bin/tailscale",
					"/opt/homebrew/bin/tailscale");
			case WINDOWS -> List.of(System.getenv().getOrDefault("ProgramFiles", "C:\\Program Files") + "\\Tailscale\\tailscale.exe");
			case LINUX -> List.of("/usr/bin/tailscale", "/usr/sbin/tailscale");
		};
		return candidates.stream().map(Path::of).filter(Files::isExecutable).findFirst();
	}

	/**
	 * Starts sharing and returns the HTTPS address. {@code progress} receives one-time instructions, such as
	 * enabling HTTPS for the tailnet. Throws with a message that says what to fix.
	 */
	public synchronized String start(Consumer<String> progress) throws IOException, InterruptedException {
		Optional<String> running = url();
		if (running.isPresent()) {
			return running.get();
		}
		Path tailscale = tailscale().orElseThrow(() -> new IOException(
				"Tailscale is not installed. Run `modelflow setup` and turn on phone access, or install it from https://tailscale.com/download"));
		String state = backendState(tailscale);
		if (!"Running".equals(state)) {
			throw new IOException(switch (state) {
				case "NeedsLogin" -> "Tailscale is not signed in. Open the Tailscale app and sign in, then run /phone again.";
				case "NotRunning" -> "The Tailscale app is not running. Open it, then run /phone again.";
				default -> "Tailscale is not connected. Open the Tailscale app and connect"
						+ (HostPlatform.OS == HostPlatform.Os.WINDOWS ? "" : " (or run: tailscale up)") + ", then run /phone again.";
			});
		}
		Process process = new ProcessBuilder(tailscale.toString(), "serve", "http://127.0.0.1:" + port)
				.redirectErrorStream(true).start();
		StringBuilder output = new StringBuilder();
		CompletableFuture<Boolean> ready = new CompletableFuture<>();
		Thread.ofVirtual().name("tailscale-serve").start(() -> {
			boolean prompted = false;
			try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
				String line;
				while ((line = reader.readLine()) != null) {
					synchronized (output) {
						output.append(line).append('\n');
					}
					Matcher enable = ENABLE_URL.matcher(line);
					if (enable.find() && !prompted) {
						prompted = true;
						progress.accept("Tailscale needs HTTPS turned on for your network (one time). Open "
								+ enable.group(1) + " , enable it, and sharing will continue.");
					}
					if (READY.matcher(line).find()) {
						ready.complete(true);
					}
				}
			} catch (IOException ignored) {
				// The process ended; handled below.
			}
			ready.complete(false);
		});
		boolean started;
		try {
			started = ready.get(5, TimeUnit.MINUTES);
		} catch (TimeoutException exception) {
			started = false;
		} catch (java.util.concurrent.ExecutionException exception) {
			started = false;
		}
		String text;
		synchronized (output) {
			text = output.toString();
		}
		if (!started || !process.isAlive()) {
			process.destroy();
			String detail = text.strip().lines().filter(l -> !l.isBlank()).reduce((a, b) -> b).orElse("");
			throw new IOException("tailscale serve did not start" + (detail.isEmpty() ? "." : ": " + detail)
					+ (detail.toLowerCase().contains("already") ? " Check `tailscale serve status`." : ""));
		}
		Matcher address = TS_URL.matcher(text);
		serve = process;
		url = address.find() ? address.group(1) : dnsUrl(tailscale);
		return url;
	}

	/** Stops sharing; foreground serve removes its own configuration when it exits. */
	@PreDestroy
	public synchronized boolean stop() {
		if (serve == null) {
			return false;
		}
		Process process = serve;
		serve = null;
		url = null;
		process.destroy();
		try {
			if (!process.waitFor(5, TimeUnit.SECONDS)) {
				process.destroyForcibly();
			}
			// If the process could not clean up (killed on Windows), remove the HTTPS listener it added.
			tailscale().ifPresent(tailscale -> {
				String status = run(tailscale, "serve", "status", "--json");
				if (status.contains("127.0.0.1:" + port)) {
					run(tailscale, "serve", "--https=443", "off");
				}
			});
		} catch (InterruptedException exception) {
			Thread.currentThread().interrupt();
		}
		return true;
	}

	private String backendState(Path tailscale) {
		Matcher state = Pattern.compile("\"BackendState\"\\s*:\\s*\"(\\w+)\"").matcher(run(tailscale, "status", "--json"));
		return state.find() ? state.group(1) : "NotRunning";
	}

	private String dnsUrl(Path tailscale) {
		Matcher dns = Pattern.compile("\"DNSName\"\\s*:\\s*\"([^\"]+?)\\.?\"").matcher(run(tailscale, "status", "--json"));
		return dns.find() ? "https://" + dns.group(1) : "your Tailscale address";
	}

	private static String run(Path tailscale, String... args) {
		List<String> command = new ArrayList<>();
		command.add(tailscale.toString());
		command.addAll(List.of(args));
		try {
			Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
			byte[] bytes = process.getInputStream().readAllBytes();
			process.waitFor(15, TimeUnit.SECONDS);
			return new String(bytes, StandardCharsets.UTF_8);
		} catch (IOException exception) {
			return "";
		} catch (InterruptedException exception) {
			Thread.currentThread().interrupt();
			return "";
		}
	}
}
