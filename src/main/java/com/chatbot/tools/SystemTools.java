package com.chatbot.tools;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Stream;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

/** System tools: computer facts, opening files, launching apps and running shell commands. */
@Component
public class SystemTools {

	private static final Duration COMMAND_TIMEOUT = Duration.ofSeconds(60);
	private static final Duration OPEN_TIMEOUT = Duration.ofSeconds(15);

	/** Characters that could break out of an application name passed to a shell on Windows. */
	private static final String UNSAFE_NAME_CHARS = "&|<>^\"%;`$";

	private final PathGuard guard;
	private final ActionConfirmer confirmer;
	private final ConcurrentHashMap<Long, Process> managed = new ConcurrentHashMap<>();

	public SystemTools(PathGuard guard, ActionConfirmer confirmer) {
		this.guard = guard;
		this.confirmer = confirmer;
	}

	@Tool(description = "Get facts about this computer: operating system, user name, home folder, current folder, "
			+ "time zone and the folders the assistant may use. Call it before building paths from words like "
			+ "'Desktop' or 'Downloads'.")
	public String getSystemInfo() {
		ToolText.announce("Checked", "system info");
		return "OS: " + System.getProperty("os.name") + " " + System.getProperty("os.version") + "\n"
				+ "User: " + System.getProperty("user.name") + "\n"
				+ "Home folder: " + System.getProperty("user.home") + "\n"
				+ "Working folder: " + System.getProperty("user.dir") + "\n"
				+ "Time zone: " + ZoneId.systemDefault() + "\n"
				+ "Folders the assistant may use: " + guard.roots();
	}

	@Tool(description = "Open a file or folder with its default app, like double-clicking it in Finder. "
			+ "Use it when the user wants to see or open something you found.")
	public String openPath(@ToolParam(description = "Full path of the file or folder to open") String path) {
		try {
			Path target = guard.check(path);
			if (!Files.exists(target)) {
				return "ERROR: not found: " + target;
			}
			// Opening an app bundle, script or executable runs it, so it needs the same approval as a command.
			if (launchesCode(target) && !confirmer.confirm("Open (and run) " + target + "?")) {
				return "Cancelled by the user. " + target + " was not opened.";
			}
			Exec result = run(HostPlatform.openCommand(target.toString()), null, OPEN_TIMEOUT);
			if (result.exitCode() != 0) {
				return "ERROR: could not open " + target + ": " + result.output();
			}
			ToolText.announce("Opened", target.toString());
			return "Opened " + target + ".";
		} catch (Exception exception) {
			return ToolText.error(exception);
		}
	}

	@Tool(description = "Open a web page in the default browser, such as 'https://github.com'. Only http and https "
			+ "links are opened. To read a page's text yourself use fetchWebPage instead.")
	public String openUrl(@ToolParam(description = "Absolute http or https URL") String url) {
		try {
			java.net.URI uri = java.net.URI.create(url == null ? "" : url.strip());
			if (!("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))
					|| uri.getHost() == null || uri.getUserInfo() != null) {
				return "ERROR: give an absolute http or https URL without credentials.";
			}
			String link = uri.toASCIIString();
			Exec result = run(HostPlatform.openCommand(link), null, OPEN_TIMEOUT);
			if (result.exitCode() != 0) {
				return "ERROR: could not open " + link + ": " + result.output();
			}
			ToolText.announce("Opened", link);
			return "Opened " + link + " in the browser.";
		} catch (IllegalArgumentException exception) {
			return "ERROR: that is not a valid URL.";
		} catch (InterruptedException exception) {
			Thread.currentThread().interrupt();
			return "ERROR: interrupted.";
		} catch (Exception exception) {
			return ToolText.error(exception);
		}
	}

	@Tool(description = "Start an installed application by its name, such as 'Safari', 'Calculator', "
			+ "'Visual Studio Code' or 'Spotify'. Use it when the user says open, start or run an app.")
	public String runApplication(@ToolParam(description = "Application name as shown in Finder, such as 'Calculator'") String appName) {
		try {
			if (ToolText.isBlank(appName) || containsUnsafe(appName) || appName.contains("/") || appName.contains("\\")
					|| appName.trim().startsWith("-")) {
				return "ERROR: give a plain application name such as 'Calculator'.";
			}
			String name = appName.trim();
			// Outside macOS the name is executed directly, so it is treated like a command.
			if (platform() != Platform.MAC && !confirmer.confirm("Start application " + name + "?")) {
				return "Cancelled by the user. " + name + " was not started.";
			}
			ToolText.announce("Launched", name);
			switch (platform()) {
				case MAC -> {
					Exec result = run(List.of("open", "-a", name), null, OPEN_TIMEOUT);
					if (result.exitCode() != 0) {
						return "ERROR: could not start " + name + ": " + result.output();
					}
				}
				case WINDOWS -> launchDetached(List.of("cmd", "/c", "start", "", name));
				case OTHER -> launchDetached(List.of(linuxLauncher(name)));
			}
			return "Started " + name + ".";
		} catch (Exception exception) {
			return ToolText.error(exception);
		}
	}

	@Tool(description = "Run a shell command on this computer and return its output and exit code. Use it for "
			+ "developer tasks such as 'git status', 'ls -la', 'python script.py' or 'mvn test'. "
			+ "Runs in zsh on macOS, bash on Linux and cmd.exe on Windows (use 'dir', 'type' and PowerShell via "
			+ "'powershell -Command ...' there). The user must approve every command. Commands stop after 60 seconds.")
	public String runCommand(
			@ToolParam(description = "Shell command to run, such as 'git status'") String command,
			@ToolParam(description = "Folder to run the command in, such as '~/Desktop/project'. "
					+ "Leave empty for the home folder.", required = false) String workingFolder) {
		try {
			if (ToolText.isBlank(command)) {
				return "ERROR: give a command to run.";
			}
			Path cwd = guard.check(ToolText.isBlank(workingFolder) ? "~" : workingFolder);
			if (!Files.isDirectory(cwd)) {
				return "ERROR: not a working directory: " + cwd;
			}
			if (!confirmer.confirm("Run command in " + cwd + ":  " + command.trim())) {
				return "Cancelled by the user. The command was not run.";
			}
			ToolText.announce("Ran", "`" + command.trim() + "` in " + cwd);
			Exec result = run(HostPlatform.shell(command.trim()), cwd, COMMAND_TIMEOUT);
			if (result.timedOut()) {
				return "ERROR: The command timed out after 60 seconds. Output so far:\n" + result.output();
			}
			return (result.exitCode() == 0 ? "" : "ERROR: ") + "Exit code " + result.exitCode() + "\n" + result.output();
		} catch (InterruptedException exception) {
			Thread.currentThread().interrupt();
			return "ERROR: command interrupted.";
		} catch (Exception exception) {
			return ToolText.error(exception);
		}
	}

	@Tool(description = "Start a managed background program after approval. Returns a PID for stopProcess.")
	public String startProcess(
			@ToolParam(description = "Executable name from PATH or absolute executable path") String executable,
			@ToolParam(description = "Individual command-line arguments", required = false) List<String> arguments,
			@ToolParam(description = "Working folder. Defaults to the home folder.", required = false) String workingFolder) {
		try {
			if (ToolText.isBlank(executable)) {
				return "ERROR: give an executable name or path.";
			}
			Path cwd = guard.check(ToolText.isBlank(workingFolder) ? "~" : workingFolder);
			if (!Files.isDirectory(cwd)) {
				return "ERROR: not a working directory: " + cwd;
			}
			Path program = Path.of(executable);
			if (program.isAbsolute() || executable.contains("/") || executable.contains("\\")) {
				executable = guard.check(cwd.resolve(program).toString()).toString();
			}
			var command = new ArrayList<String>();
			command.add(executable);
			if (arguments != null) {
				command.addAll(arguments);
			}
			if (!confirmer.confirm("Start background program in " + cwd + ": " + command + "?")) {
				return "Cancelled by the user. The program was not started.";
			}
			Process process = new ProcessBuilder(command).directory(cwd.toFile())
					.redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start();
			try {
				process.getOutputStream().close();
			} catch (IOException exception) {
				stopProcessTree(process);
				throw exception;
			}
			long pid = process.pid();
			managed.put(pid, process);
			process.onExit().thenRun(() -> managed.remove(pid, process));
			return "Started process " + pid + ".";
		} catch (Exception exception) {
			return ToolText.error(exception);
		}
	}

	@Tool(description = "Stop a background process started by startProcess in this app instance, after approval.")
	public String stopProcess(@ToolParam(description = "PID returned by startProcess") long pid) {
		Process process = managed.get(pid);
		if (process == null || !process.isAlive()) {
			return "ERROR: no running managed process with PID " + pid + ".";
		}
		if (!confirmer.confirm("Stop process " + pid + " and its child processes?")) {
			return "Cancelled by the user. The process was not stopped.";
		}
		try {
			var children = process.descendants().toList();
			children.reversed().forEach(ProcessHandle::destroy);
			process.destroy();
			var exits = Stream.concat(Stream.of(process.toHandle()), children.stream())
					.map(ProcessHandle::onExit).toArray(CompletableFuture<?>[]::new);
			CompletableFuture.allOf(exits).get(5, TimeUnit.SECONDS);
			return "Stopped process " + pid + ".";
		} catch (InterruptedException exception) {
			Thread.currentThread().interrupt();
			return "ERROR: stop request interrupted.";
		} catch (TimeoutException exception) {
			return "ERROR: some processes are still running after the stop request.";
		} catch (ExecutionException exception) {
			return ToolText.error(exception);
		}
	}

	private enum Platform { MAC, WINDOWS, OTHER }

	private Platform platform() {
		return switch (HostPlatform.OS) {
			case MAC -> Platform.MAC;
			case WINDOWS -> Platform.WINDOWS;
			case LINUX -> Platform.OTHER;
		};
	}

	/** File types that the OS default handler executes instead of displaying. */
	private static final Set<String> LAUNCHABLE_EXTENSIONS = Set.of("app", "command", "tool", "sh", "bash", "zsh",
			"csh", "fish", "py", "pl", "rb", "js", "jar", "scpt", "scptd", "applescript", "workflow", "action",
			"terminal", "pkg", "mpkg", "dmg", "prefpane", "saver", "webloc", "inetloc", "url", "fileloc",
			"exe", "bat", "cmd", "com", "msi", "ps1", "vbs", "lnk", "desktop", "appimage", "run");

	static boolean launchesCode(Path target) {
		String name = target.getFileName() == null ? "" : target.getFileName().toString().toLowerCase(Locale.ROOT);
		int dot = name.lastIndexOf('.');
		if (dot > 0 && LAUNCHABLE_EXTENSIONS.contains(name.substring(dot + 1))) {
			return true;
		}
		// Windows marks nearly every file executable, so only the extension counts there.
		return HostPlatform.OS != HostPlatform.Os.WINDOWS && Files.isRegularFile(target) && Files.isExecutable(target);
	}

	/** Linux app names are usually lower-case commands ("Firefox" is "firefox"). */
	private static String linuxLauncher(String name) {
		if (HostPlatform.findExecutable(name).isPresent()) {
			return name;
		}
		String command = name.toLowerCase(Locale.ROOT).replace(' ', '-');
		return HostPlatform.findExecutable(command).isPresent() ? command : name;
	}

	private static boolean containsUnsafe(String text) {
		for (char c : text.toCharArray()) {
			if (UNSAFE_NAME_CHARS.indexOf(c) >= 0) {
				return true;
			}
		}
		return false;
	}

	/** Starts a GUI program without waiting for it, since apps stay open. */
	private static void launchDetached(List<String> command) throws IOException {
		new ProcessBuilder(command)
				.redirectErrorStream(true)
				.redirectOutput(ProcessBuilder.Redirect.DISCARD)
				.start();
	}

	record Exec(int exitCode, String output, boolean timedOut) {
	}

	/** Runs a process, collects its output and kills it if it runs past the timeout. */
	static Exec run(List<String> command, Path cwd, Duration timeout)
			throws IOException, InterruptedException {
		return run(command, cwd, timeout, new byte[0]);
	}

	static Exec run(List<String> command, Path cwd, Duration timeout, byte[] input)
			throws IOException, InterruptedException {
		return run(command, cwd, timeout, input, new CommandOutput(ToolText.MAX_OUTPUT_CHARS, 0));
	}

	static Exec run(List<String> command, Path cwd, Duration timeout, int maxChars)
			throws IOException, InterruptedException {
		return run(command, cwd, timeout, new byte[0], new CommandOutput(maxChars, 0));
	}

	static Exec runForVerification(List<String> command, Path cwd, Duration timeout)
			throws IOException, InterruptedException {
		return run(command, cwd, timeout, new byte[0], new CommandOutput(4_000, 20_000));
	}

	private static Exec run(List<String> command, Path cwd, Duration timeout, byte[] input, CommandOutput output)
			throws IOException, InterruptedException {
		ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
		if (cwd != null) {
			builder.directory(cwd.toFile());
		}
		Process process = builder.start();
		Thread reader = Thread.startVirtualThread(() -> output.drain(process.getInputStream()));
		try {
			try (var stdin = process.getOutputStream()) {
				stdin.write(input);
			}
			boolean finished = process.waitFor(timeout.toNanos(), TimeUnit.NANOSECONDS);
			if (!finished) {
				stopProcessTree(process);
			}
			reader.join(Duration.ofSeconds(2));
			return new Exec(finished ? process.exitValue() : -1, output.snapshot(), !finished);
		} catch (IOException | InterruptedException exception) {
			stopProcessTree(process);
			throw exception;
		} finally {
			if (reader.isAlive()) {
				reader.interrupt();
			}
		}
	}

	private static void stopProcessTree(Process process) {
		List<ProcessHandle> descendants = process.descendants().toList();
		process.destroyForcibly();
		descendants.reversed().forEach(ProcessHandle::destroyForcibly);
	}

	private static final class CommandOutput {
		private final int prefixLimit;
		private final int tailLimit;
		private final StringBuilder prefix = new StringBuilder();
		private final StringBuilder tail = new StringBuilder();
		private long omittedChars;

		CommandOutput(int prefixLimit, int tailLimit) {
			this.prefixLimit = prefixLimit;
			this.tailLimit = tailLimit;
		}

		void drain(InputStream input) {
			try (InputStreamReader reader = new InputStreamReader(input, StandardCharsets.UTF_8)) {
				char[] buffer = new char[4096];
				int read;
				while ((read = reader.read(buffer)) != -1) {
					append(buffer, read);
				}
			} catch (IOException exception) {
				// A killed process can close its pipe mid-read. Keep the output already captured.
			}
		}

		private synchronized void append(char[] buffer, int read) {
			int kept = Math.min(read, prefixLimit - prefix.length());
			prefix.append(buffer, 0, kept);
			tail.append(buffer, kept, read - kept);
			int overflow = Math.max(0, tail.length() - tailLimit);
			tail.delete(0, overflow);
			omittedChars += overflow;
		}

		synchronized String snapshot() {
			String gap = omittedChars == 0 ? "" : "\n...[truncated, " + omittedChars + " more characters]\n";
			return prefix + (tailLimit == 0 ? gap.stripTrailing() : gap + tail);
		}
	}
}
