package com.chatbot.tools;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.ZoneId;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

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
	private final String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);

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
			ToolText.announce("Opened", target.toString());
			List<String> command = switch (platform()) {
				case MAC -> List.of("open", target.toString());
				case WINDOWS -> List.of("cmd", "/c", "start", "", target.toString());
				case OTHER -> List.of("xdg-open", target.toString());
			};
			Exec result = run(command, null, OPEN_TIMEOUT);
			return result.exitCode() == 0 ? "Opened " + target + "." : "ERROR: could not open " + target + ": " + result.output();
		} catch (Exception exception) {
			return ToolText.error(exception);
		}
	}

	@Tool(description = "Start an installed application by its name, such as 'Safari', 'Calculator', "
			+ "'Visual Studio Code' or 'Spotify'. Use it when the user says open, start or run an app.")
	public String runApplication(@ToolParam(description = "Application name as shown in Finder, such as 'Calculator'") String appName) {
		try {
			if (ToolText.isBlank(appName) || containsUnsafe(appName)) {
				return "ERROR: give a plain application name such as 'Calculator'.";
			}
			String name = appName.trim();
			ToolText.announce("Launched", name);
			switch (platform()) {
				case MAC -> {
					Exec result = run(List.of("open", "-a", name), null, OPEN_TIMEOUT);
					if (result.exitCode() != 0) {
						return "ERROR: could not start " + name + ": " + result.output();
					}
				}
				case WINDOWS -> launchDetached(List.of("cmd", "/c", "start", "", name));
				case OTHER -> launchDetached(List.of(name));
			}
			return "Started " + name + ".";
		} catch (Exception exception) {
			return ToolText.error(exception);
		}
	}

	@Tool(description = "Run a shell command on this computer and return its output and exit code. Use it for "
			+ "developer tasks such as 'git status', 'ls -la', 'python script.py' or 'mvn test'. "
			+ "The user must approve every command. Commands stop after 60 seconds.")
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
			List<String> shell = switch (platform()) {
				case MAC -> List.of("/bin/zsh", "-lc", command.trim());
				case WINDOWS -> List.of("cmd", "/c", command.trim());
				case OTHER -> List.of("/bin/sh", "-lc", command.trim());
			};
			Exec result = run(shell, cwd, COMMAND_TIMEOUT);
			if (result.timedOut()) {
				return "The command timed out after 60 seconds. Output so far:\n" + result.output();
			}
			return "Exit code " + result.exitCode() + "\n" + result.output();
		} catch (InterruptedException exception) {
			Thread.currentThread().interrupt();
			return "ERROR: command interrupted.";
		} catch (Exception exception) {
			return ToolText.error(exception);
		}
	}

	private enum Platform { MAC, WINDOWS, OTHER }

	private Platform platform() {
		if (os.contains("mac")) {
			return Platform.MAC;
		}
		return os.contains("win") ? Platform.WINDOWS : Platform.OTHER;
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
		ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
		if (cwd != null) {
			builder.directory(cwd.toFile());
		}
		Process process = builder.start();
		CommandOutput output = new CommandOutput();
		Thread reader = Thread.startVirtualThread(() -> output.drain(process.getInputStream()));
		try {
			process.getOutputStream().close();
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
		private final StringBuilder prefix = new StringBuilder();
		private long omittedChars;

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
			int kept = Math.min(read, ToolText.MAX_OUTPUT_CHARS - prefix.length());
			prefix.append(buffer, 0, kept);
			omittedChars += read - kept;
		}

		synchronized String snapshot() {
			return omittedChars == 0 ? prefix.toString()
					: prefix + "\n...[truncated, " + omittedChars + " more characters]";
		}
	}
}
