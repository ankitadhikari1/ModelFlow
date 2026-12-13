package com.chatbot.tools;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * Operating-system specifics in one place: clipboard, notifications, Trash and opening files or links.
 * Uses only tools that ship with each OS (or common Linux desktop utilities), never AWT, because Spring Boot
 * runs headless.
 */
public final class HostPlatform {

	public enum Os { MAC, WINDOWS, LINUX }

	public static final Os OS = detect(System.getProperty("os.name", ""));
	private static final Duration TIMEOUT = Duration.ofSeconds(10);
	private static final String POWERSHELL_PREFIX = "$ErrorActionPreference='Stop';"
			+ "[Console]::InputEncoding=[Text.Encoding]::UTF8;[Console]::OutputEncoding=[Text.Encoding]::UTF8;";

	private HostPlatform() {
	}

	static Os detect(String osName) {
		String name = osName.toLowerCase(Locale.ROOT);
		return name.contains("mac") || name.contains("darwin") ? Os.MAC
				: name.contains("win") ? Os.WINDOWS : Os.LINUX;
	}

	/** Finds an executable on PATH (with Windows extensions), like {@code which}. */
	public static Optional<Path> findExecutable(String name) {
		String path = System.getenv("PATH");
		if (path == null) {
			return Optional.empty();
		}
		List<String> suffixes = OS == Os.WINDOWS ? List.of(".exe", ".cmd", ".bat", "") : List.of("");
		for (String folder : path.split(File.pathSeparator)) {
			if (folder.isBlank()) {
				continue;
			}
			for (String suffix : suffixes) {
				try {
					Path candidate = Path.of(folder.strip(), name + suffix);
					if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) {
						return Optional.of(candidate);
					}
				} catch (RuntimeException invalidPathEntry) {
					// Skip malformed PATH entries.
				}
			}
		}
		return Optional.empty();
	}

	private static boolean has(String name) {
		return findExecutable(name).isPresent();
	}

	static List<String> powershell(String script) {
		String shell = OS == Os.WINDOWS && !has("powershell") && has("pwsh") ? "pwsh" : "powershell";
		return List.of(shell, "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-Command",
				POWERSHELL_PREFIX + script);
	}

	// ---------------------------------------------------------------- clipboard

	public static boolean clipboardAvailable() {
		return switch (OS) {
			case MAC, WINDOWS -> true;
			case LINUX -> linuxClipboardWriter().isPresent();
		};
	}

	public static void copyToClipboard(String text) throws IOException, InterruptedException {
		List<String> command = switch (OS) {
			case MAC -> List.of("/usr/bin/env", "LC_ALL=en_US.UTF-8", "/usr/bin/pbcopy");
			case WINDOWS -> powershell("Set-Clipboard -Value ([Console]::In.ReadToEnd())");
			case LINUX -> linuxClipboardWriter().orElseThrow(() -> new IOException(
					"No clipboard tool found. Install wl-clipboard (Wayland), xclip or xsel."));
		};
		SystemTools.Exec result = SystemTools.run(command, null, TIMEOUT, text.getBytes(StandardCharsets.UTF_8));
		if (result.timedOut() || result.exitCode() != 0) {
			throw new IOException("could not write to the clipboard. " + result.output().strip());
		}
	}

	public static String pasteFromClipboard() throws IOException, InterruptedException {
		List<String> command = switch (OS) {
			case MAC -> List.of("/usr/bin/env", "LC_ALL=en_US.UTF-8", "/usr/bin/pbpaste", "-Prefer", "txt");
			case WINDOWS -> powershell("$t = Get-Clipboard -Raw; if ($t) { [Console]::Out.Write($t) }");
			case LINUX -> linuxClipboardReader().orElseThrow(() -> new IOException(
					"No clipboard tool found. Install wl-clipboard (Wayland), xclip or xsel."));
		};
		SystemTools.Exec result = SystemTools.run(command, null, TIMEOUT);
		if (result.timedOut() || result.exitCode() != 0) {
			throw new IOException("could not read the clipboard.");
		}
		return result.output();
	}

	private static Optional<List<String>> linuxClipboardWriter() {
		if (System.getenv("WAYLAND_DISPLAY") != null && has("wl-copy")) {
			return Optional.of(List.of("wl-copy"));
		}
		if (has("xclip")) {
			return Optional.of(List.of("xclip", "-selection", "clipboard", "-in"));
		}
		return has("xsel") ? Optional.of(List.of("xsel", "--clipboard", "--input")) : Optional.empty();
	}

	private static Optional<List<String>> linuxClipboardReader() {
		if (System.getenv("WAYLAND_DISPLAY") != null && has("wl-paste")) {
			return Optional.of(List.of("wl-paste", "--no-newline"));
		}
		if (has("xclip")) {
			return Optional.of(List.of("xclip", "-selection", "clipboard", "-out"));
		}
		return has("xsel") ? Optional.of(List.of("xsel", "--clipboard", "--output")) : Optional.empty();
	}

	// ---------------------------------------------------------------- notifications

	private static final String MAC_NOTIFICATION = """
			on run argv
			  display notification (item 1 of argv) with title "ModelFlow"
			end run
			""";
	// The message arrives on standard input, so it is never parsed as PowerShell code.
	private static final String WINDOWS_NOTIFICATION = "Add-Type -AssemblyName System.Windows.Forms;"
			+ "Add-Type -AssemblyName System.Drawing;$t=[Console]::In.ReadToEnd();"
			+ "$n=New-Object System.Windows.Forms.NotifyIcon;$n.Icon=[System.Drawing.SystemIcons]::Information;"
			+ "$n.Visible=$true;$n.ShowBalloonTip(8000,'ModelFlow',$t,'Info');Start-Sleep -Seconds 6;$n.Dispose()";

	/** Shows a desktop notification. Returns false when the OS offers no way to show one. */
	public static boolean notify(String text) throws InterruptedException {
		try {
			SystemTools.Exec result = switch (OS) {
				case MAC -> SystemTools.run(List.of("/usr/bin/osascript", "-e", MAC_NOTIFICATION, "--", text),
						null, TIMEOUT);
				case WINDOWS -> SystemTools.run(powershell(WINDOWS_NOTIFICATION), null, TIMEOUT,
						text.getBytes(StandardCharsets.UTF_8));
				case LINUX -> has("notify-send")
						? SystemTools.run(List.of("notify-send", "--app-name=ModelFlow", "--", "ModelFlow", text),
								null, TIMEOUT)
						: null;
			};
			return result != null && !result.timedOut() && result.exitCode() == 0;
		} catch (IOException unavailable) {
			return false;
		}
	}

	// ---------------------------------------------------------------- opening files and links

	/** The command that opens a file, folder or http(s) link with its default app. Never goes through a shell. */
	static List<String> openCommand(String target) throws IOException {
		return switch (OS) {
			case MAC -> List.of("open", target);
			case WINDOWS -> List.of("rundll32.exe", "url.dll,FileProtocolHandler", target);
			case LINUX -> {
				if (has("xdg-open")) {
					yield List.of("xdg-open", target);
				}
				if (has("gio")) {
					yield List.of("gio", "open", target);
				}
				throw new IOException("no program for opening files and links was found. Install xdg-utils.");
			}
		};
	}

	/** The shell used by runCommand. */
	static List<String> shell(String command) {
		return switch (OS) {
			case MAC -> List.of(Files.isExecutable(Path.of("/bin/zsh")) ? "/bin/zsh" : "/bin/bash", "-lc", command);
			case WINDOWS -> List.of("cmd.exe", "/d", "/s", "/c", command);
			case LINUX -> List.of(Files.isExecutable(Path.of("/bin/bash")) ? "/bin/bash" : "/bin/sh", "-lc", command);
		};
	}

	// ---------------------------------------------------------------- Trash

	/** Where deleted files go when no Trash folder is configured: the OS's own Trash or Recycle Bin. */
	public static Optional<Path> defaultTrashFolder() {
		Path home = Path.of(System.getProperty("user.home"));
		return switch (OS) {
			case MAC -> Optional.of(home.resolve(".Trash")).filter(Files::isDirectory);
			case WINDOWS -> Optional.empty(); // The Recycle Bin is reached through the shell, not a folder.
			case LINUX -> Optional.of(xdgDataHome(home).resolve("Trash"));
		};
	}

	static Path xdgDataHome(Path home) {
		String configured = System.getenv("XDG_DATA_HOME");
		return configured == null || configured.isBlank() ? home.resolve(".local/share") : Path.of(configured);
	}

	public static boolean systemTrashAvailable() {
		return OS == Os.WINDOWS || defaultTrashFolder().isPresent();
	}

	/**
	 * Moves a file to the system Trash and returns a description of where it went. On Linux this follows the
	 * freedesktop.org Trash specification, so the file can be restored from the file manager.
	 */
	public static String moveToSystemTrash(Path file) throws IOException, InterruptedException {
		switch (OS) {
			case WINDOWS -> {
				// The path arrives on standard input and is used as a literal path.
				String method = Files.isDirectory(file, java.nio.file.LinkOption.NOFOLLOW_LINKS) ? "DeleteDirectory" : "DeleteFile";
				SystemTools.Exec result = SystemTools.run(powershell("Add-Type -AssemblyName Microsoft.VisualBasic;"
						+ "$p=[Console]::In.ReadToEnd();[Microsoft.VisualBasic.FileIO.FileSystem]::" + method + "($p,"
						+ "'OnlyErrorDialogs','SendToRecycleBin')"), null, Duration.ofSeconds(120),
						file.toString().getBytes(StandardCharsets.UTF_8));
				if (result.timedOut() || result.exitCode() != 0 || Files.exists(file)) {
					throw new IOException("could not move the file to the Recycle Bin. " + result.output().strip());
				}
				return "the Recycle Bin";
			}
			case LINUX -> {
				Path trash = defaultTrashFolder().orElseThrow();
				return moveToFreedesktopTrash(file, trash).toString();
			}
			default -> {
				Path trash = defaultTrashFolder().orElseThrow(() -> new IOException("the Trash is unavailable."));
				return moveToFolder(file, trash).toString();
			}
		}
	}

	static Path moveToFreedesktopTrash(Path file, Path trash) throws IOException {
		Path files = Files.createDirectories(trash.resolve("files"));
		Path info = Files.createDirectories(trash.resolve("info"));
		String name = file.getFileName().toString();
		for (int i = 1; ; i++) {
			String candidate = i == 1 ? name : withCounter(name, i);
			Path infoFile = info.resolve(candidate + ".trashinfo");
			try {
				// Creating the .trashinfo first reserves the name, as the specification requires.
				Files.writeString(infoFile, "[Trash Info]\nPath=" + encodePath(file.toAbsolutePath().toString())
						+ "\nDeletionDate=" + LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS) + "\n",
						StandardCharsets.UTF_8, java.nio.file.StandardOpenOption.CREATE_NEW,
						java.nio.file.StandardOpenOption.WRITE);
			} catch (java.nio.file.FileAlreadyExistsException taken) {
				continue;
			}
			Path target = files.resolve(candidate);
			try {
				Files.move(file, target);
				return target;
			} catch (IOException failure) {
				Files.deleteIfExists(infoFile);
				throw failure;
			}
		}
	}

	/** Moves a file into a folder, renaming "report.pdf" to "report 2.pdf" when the name is taken. */
	public static Path moveToFolder(Path file, Path folder) throws IOException {
		String name = file.getFileName().toString();
		for (int i = 1; i < 10_000; i++) {
			Path candidate = folder.resolve(i == 1 ? name : withCounter(name, i));
			if (Files.exists(candidate, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
				continue;
			}
			try {
				return Files.move(file, candidate);
			} catch (java.nio.file.FileAlreadyExistsException raced) {
				// Try the next name.
			}
		}
		throw new IOException("could not find a free name in " + folder);
	}

	private static String withCounter(String name, int counter) {
		int dot = name.lastIndexOf('.');
		return dot > 0 ? name.substring(0, dot) + " " + counter + name.substring(dot) : name + " " + counter;
	}

	private static String encodePath(String path) {
		StringBuilder out = new StringBuilder();
		for (byte b : path.getBytes(StandardCharsets.UTF_8)) {
			int c = b & 0xff;
			if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || "/-_.~".indexOf(c) >= 0) {
				out.append((char) c);
			} else {
				out.append('%').append(String.format(Locale.ROOT, "%02X", c));
			}
		}
		return out.toString();
	}
}
