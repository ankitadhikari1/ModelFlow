package com.chatbot.models;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Updates single settings in the user's {@code .env} file (Java properties syntax), keeping every other line,
 * comment and key as it is. The file holds API keys, so it stays readable only by its owner.
 */
public final class SettingsFile {

	private final Path file;

	public SettingsFile(Path file) {
		this.file = file;
	}

	public Path path() {
		return file;
	}

	public synchronized void set(String key, String value) throws IOException {
		if (!key.matches("[A-Za-z0-9_.\\-]+")) {
			throw new IllegalArgumentException("Invalid setting name: " + key);
		}
		List<String> lines = Files.exists(file)
				? new ArrayList<>(Files.readAllLines(file, StandardCharsets.UTF_8))
				: new ArrayList<>();
		Pattern line = Pattern.compile("^\\s*" + Pattern.quote(key) + "\\s*[=:].*$");
		String entry = key + "=" + escape(value);
		boolean replaced = false;
		for (int index = 0; index < lines.size(); index++) {
			if (line.matcher(lines.get(index)).matches()) {
				if (replaced) {
					lines.remove(index--);
				} else {
					lines.set(index, entry);
					replaced = true;
				}
			}
		}
		if (!replaced) {
			lines.add(entry);
		}
		write(lines);
	}

	private void write(List<String> lines) throws IOException {
		Files.createDirectories(file.toAbsolutePath().getParent());
		Path temporary = file.resolveSibling(file.getFileName() + "." + ProcessHandle.current().pid() + ".tmp");
		// "\n" on every OS, matching the modelflow CLI; Java properties and the CLI read either ending.
		Files.writeString(temporary, lines.isEmpty() ? "" : String.join("\n", lines) + "\n", StandardCharsets.UTF_8);
		try {
			Files.setPosixFilePermissions(temporary, PosixFilePermissions.fromString("rw-------"));
		} catch (UnsupportedOperationException windows) {
			// Windows has no POSIX modes; the file is inside the user's profile.
		}
		try {
			Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
		} catch (AtomicMoveNotSupportedException exception) {
			Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
		}
	}

	/** Properties files treat backslashes as escapes; the model names we write never need more than this. */
	static String escape(String value) {
		return value.replace("\\", "\\\\").replace("\n", "\\n");
	}
}
