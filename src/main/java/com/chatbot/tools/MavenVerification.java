package com.chatbot.tools;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import jakarta.annotation.PreDestroy;

@Component
@Profile("remote")
public class MavenVerification {

	private static final List<String> INPUTS = List.of("pom.xml", "mvnw", "mvnw.cmd", ".mvn", "src");
	private static final List<String> ARGUMENTS = List.of("-B", "-ntp", "-Dgroups=!integration",
			"-DfailIfNoTests=true", "-Dmodelflow.build.directory=target/verification", "test");
	private static final Duration TIMEOUT = Duration.ofMinutes(5);
	private static final int MAX_RUNS = 5;
	private static final Pattern ANSI = Pattern.compile("\\x1b\\[[0-?]*[ -/]*[@-~]");
	private static final Pattern TEST_TOTALS = Pattern.compile(
			"(?m)^\\[(?:INFO|WARNING|ERROR)] Tests run: (\\d+), Failures: (\\d+), Errors: (\\d+), Skipped: (\\d+),?\\h*$");

	private final Path project;
	private final PathGuard guard;
	private final boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");
	private final String wrapper;
	private final ExecutorService worker = Executors.newVirtualThreadPerTaskExecutor();
	private final Deque<Run> completed = new ArrayDeque<>();
	private Run active;

	public MavenVerification(@Value("${user.dir}") String directory, PathGuard guard) {
		project = Path.of(directory).toAbsolutePath().normalize();
		this.guard = guard;
		wrapper = windows ? "mvnw.cmd" : "mvnw";
	}

	public synchronized Run start() {
		String unavailable = unavailableReason();
		if (unavailable != null) throw new IllegalArgumentException(unavailable);
		if (active != null) throw new IllegalStateException("Maven verification is already running.");
		Run run = new Run(UUID.randomUUID(), System.currentTimeMillis(), null, Status.RUNNING, null, null, null,
				null, null, null, null);
		worker.execute(() -> verify(run));
		active = run;
		return run;
	}

	public Report report() {
		List<Run> runs;
		synchronized (this) {
			runs = new ArrayList<>(completed.size() + 1);
			if (active != null) runs.add(active);
			runs.addAll(completed);
		}
		String unavailable = unavailableReason();
		String current = unavailable == null && !runs.isEmpty() ? readFingerprint() : null;
		return new Report(project.toString(), displayCommand(), unavailable,
				runs.stream().map(run -> new Result(run, freshness(run, current))).toList());
	}

	private void verify(Run run) {
		String before = readFingerprint();
		String changes = "Git status unavailable.";
		String patch = "";
		String output;
		Status status;
		Integer exit = null;
		Totals totals = null;
		try {
			changes = gitOutput("Git status unavailable.", "status", "--short", "--untracked-files=all", "--no-renames");
			patch = gitOutput("", "diff", "--no-ext-diff", "--no-textconv", "HEAD");
			SystemTools.Exec result = SystemTools.runForVerification(command(), project, TIMEOUT);
			output = plainOutput(result.output());
			status = result.timedOut() ? Status.TIMED_OUT : result.exitCode() == 0 ? Status.PASSED : Status.FAILED;
			exit = result.timedOut() ? null : result.exitCode();
			totals = testTotals(output);
		} catch (InterruptedException exception) {
			Thread.currentThread().interrupt();
			status = Status.ERROR;
			output = "Verification was interrupted.";
		} catch (IOException | RuntimeException exception) {
			status = Status.ERROR;
			output = "Could not run Maven: " + exception.getMessage();
		}
		String after = readFingerprint();
		synchronized (this) {
			completed.addFirst(new Run(run.id(), run.startedAt(), System.currentTimeMillis(), status, exit,
					output, changes, patch, totals, before, after));
			if (completed.size() > MAX_RUNS) completed.removeLast();
			active = null;
		}
	}

	private List<String> command() {
		List<String> command = new ArrayList<>(windows
				? List.of("cmd.exe", "/d", "/v:off", "/c", wrapper)
				: List.of("./" + wrapper));
		command.addAll(ARGUMENTS);
		return command;
	}

	private String displayCommand() {
		String flags = String.join(" ", ARGUMENTS);
		return windows ? wrapper + " " + flags : "./" + wrapper + " " + flags.replace("!integration", "'!integration'");
	}

	private String unavailableReason() {
		try {
			if (!Files.isDirectory(guard.check(project.toString()))
					|| !Files.isRegularFile(guard.check(project.resolve("pom.xml").toString()))
					|| !Files.isRegularFile(guard.check(project.resolve(wrapper).toString()))) {
				return "Open ModelFlow from a Maven project root with its Maven wrapper.";
			}
		} catch (IllegalArgumentException exception) {
			return "The project or its Maven wrapper is outside the allowed folders.";
		}
		return null;
	}

	private String gitOutput(String fallback, String... arguments) throws InterruptedException {
		List<String> command = new ArrayList<>(List.of("git", "--no-optional-locks"));
		command.addAll(List.of(arguments));
		command.addAll(List.of("--", "."));
		try {
			SystemTools.Exec status = SystemTools.runForVerification(command, project, Duration.ofSeconds(5));
			if (status.exitCode() == 0) return plainOutput(status.output()).stripTrailing();
		} catch (IOException exception) {
			// Maven verification also works without a Git checkout.
		}
		return fallback;
	}

	private static String plainOutput(String text) {
		return ANSI.matcher(text).replaceAll("");
	}

	private static Totals testTotals(String output) {
		Totals totals = null;
		var matcher = TEST_TOTALS.matcher(output);
		while (matcher.find()) {
			totals = new Totals(Long.parseLong(matcher.group(1)), Long.parseLong(matcher.group(2)),
					Long.parseLong(matcher.group(3)), Long.parseLong(matcher.group(4)));
		}
		return totals;
	}

	private String readFingerprint() {
		try {
			MessageDigest snapshot = MessageDigest.getInstance("SHA-256");
			for (String name : INPUTS) {
				Path root = project.resolve(name);
				if (Files.notExists(root, LinkOption.NOFOLLOW_LINKS)) continue;
				try (var files = Files.walk(root)) {
					for (Path file : files.sorted().toList()) {
						if (Files.isDirectory(file, LinkOption.NOFOLLOW_LINKS)) continue;
						if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return null;
						snapshot.update(project.relativize(file).toString().getBytes(StandardCharsets.UTF_8));
						snapshot.update((byte) 0);
						MessageDigest content = MessageDigest.getInstance("SHA-256");
						try (InputStream input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
							byte[] buffer = new byte[8192];
							int read;
							while ((read = input.read(buffer)) != -1) content.update(buffer, 0, read);
						}
						snapshot.update(content.digest());
					}
				}
			}
			return HexFormat.of().formatHex(snapshot.digest());
		} catch (IOException | NoSuchAlgorithmException | RuntimeException exception) {
			return null;
		}
	}

	private static Freshness freshness(Run run, String current) {
		if (run.status() == Status.RUNNING) return Freshness.PENDING;
		if (run.before() == null || run.after() == null || current == null) return Freshness.UNKNOWN;
		return run.before().equals(run.after()) && run.before().equals(current) ? Freshness.CURRENT : Freshness.STALE;
	}

	@PreDestroy
	void stop() {
		worker.shutdownNow();
	}

	public enum Status { RUNNING, PASSED, FAILED, TIMED_OUT, ERROR }
	public enum Freshness { PENDING, CURRENT, STALE, UNKNOWN }

	public record Totals(long tests, long failures, long errors, long skipped) {}
	public record Run(UUID id, long startedAt, Long finishedAt, Status status, Integer exitCode, String output,
			String changes, String patch, Totals totals, String before, String after) {}
	public record Result(Run run, Freshness freshness) {}
	public record Report(String project, String command, String unavailableReason, List<Result> results) {}
}
