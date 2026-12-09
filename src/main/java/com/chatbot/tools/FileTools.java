package com.chatbot.tools;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.StandardOpenOption.CREATE_NEW;
import static java.nio.file.StandardOpenOption.TRUNCATE_EXISTING;
import static java.nio.file.StandardOpenOption.WRITE;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.FileSystems;
import java.nio.file.FileVisitOption;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** File tools: find, read, list, create, edit and delete. Every path goes through {@link PathGuard}. */
@Component
public class FileTools {

	private static final int MAX_DEPTH = 12;
	private static final int MAX_MATCHES = 500;
	private static final int MAX_RESULTS = 50;
	private static final long MAX_VISITED = 200_000;
	private static final int MAX_READ_BYTES = 200_000;
	private static final int MAX_READ_CHARS = 12_000;
	private static final int MAX_LIST_ENTRIES = 200;

	/** Folders skipped while searching: huge, generated, or not where people keep their files. */
	private static final List<String> SKIP_FOLDERS = List.of(
			"node_modules", "target", "build", "venv", "__pycache__", "Library", "Applications");

	private final PathGuard guard;
	private final ActionConfirmer confirmer;
	private final Path trashDir;

	public FileTools(PathGuard guard, ActionConfirmer confirmer,
			@Value("${agent.tools.trash-dir:${user.home}/.Trash}") String trashDir) {
		this.guard = guard;
		this.confirmer = confirmer;
		// A blank setting means "delete permanently" instead of moving to the Trash.
		this.trashDir = ToolText.isBlank(trashDir) ? null : Path.of(trashDir);
	}

	@Tool(description = "Find files by name under a folder, including subfolders. Use this whenever the user asks "
			+ "to find, locate or search for a file. Returns full paths, newest first.")
	public String findFiles(
			@ToolParam(description = "File name to look for. A glob such as '*.pdf' or '*invoice*', or a plain "
					+ "word such as 'invoice' that matches any part of the name (case-insensitive).") String namePattern,
			@ToolParam(description = "Folder to search, such as '~/Desktop' or '~/Documents'. "
					+ "Leave empty to search the whole home folder.", required = false) String folder) {
		try {
			if (ToolText.isBlank(namePattern)) {
				return "ERROR: give a file name or pattern to search for.";
			}
			Path start = guard.check(ToolText.isBlank(folder) ? "~" : folder);
			if (!Files.isDirectory(start)) {
				return "ERROR: not a folder: " + start;
			}
			ToolText.announce("Explored", "'" + namePattern + "' in " + start);

			String wanted = namePattern.trim().toLowerCase(Locale.ROOT);
			boolean glob = wanted.contains("*") || wanted.contains("?");
			PathMatcher matcher = glob ? FileSystems.getDefault().getPathMatcher("glob:" + wanted) : null;

			List<Path> hits = new ArrayList<>();
			boolean[] stoppedEarly = { false };
			Files.walkFileTree(start, EnumSet.noneOf(FileVisitOption.class), MAX_DEPTH, new SimpleFileVisitor<>() {
				private long visited;

				@Override
				public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
					if (dir.equals(start)) {
						return FileVisitResult.CONTINUE;
					}
					String name = dir.getFileName().toString();
					boolean skip = name.startsWith(".") || SKIP_FOLDERS.contains(name)
							|| PathGuard.PROTECTED_NAMES.contains(name);
					return skip ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
				}

				@Override
				public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
					visited++;
					if (attrs.isRegularFile()) {
						String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
						boolean matches = glob ? matcher.matches(Path.of(name)) : name.contains(wanted);
						if (matches) {
							hits.add(file);
						}
						if (hits.size() >= MAX_MATCHES) {
							stoppedEarly[0] = true;
							return FileVisitResult.TERMINATE;
						}
					}
					if (visited > MAX_VISITED) {
						stoppedEarly[0] = true;
						return FileVisitResult.TERMINATE;
					}
					return FileVisitResult.CONTINUE;
				}

				@Override
				public FileVisitResult visitFileFailed(Path file, IOException exception) {
					return FileVisitResult.CONTINUE; // unreadable entries are skipped
				}
			});

			if (hits.isEmpty()) {
				return "No files matching '" + namePattern + "' under " + start
						+ (stoppedEarly[0] ? " (search stopped early; try a narrower folder)." : ".");
			}
			hits.sort(Comparator.comparing(FileTools::lastModified).reversed());

			StringBuilder result = new StringBuilder();
			result.append("Found ").append(hits.size()).append(" file(s) under ").append(start);
			result.append(stoppedEarly[0] ? " (search stopped early; try a narrower folder)" : "").append(":\n");
			hits.stream().limit(MAX_RESULTS).forEach(p -> result.append(p).append('\n'));
			if (hits.size() > MAX_RESULTS) {
				result.append("...and ").append(hits.size() - MAX_RESULTS).append(" more.\n");
			}
			return result.toString();
		} catch (Exception exception) {
			return ToolText.error(exception);
		}
	}

	@Tool(description = "List the files and subfolders directly inside a folder. Folders end with '/'.")
	public String listFolder(@ToolParam(description = "Folder path, such as '~/Downloads'") String folder) {
		try {
			Path dir = guard.check(folder);
			if (!Files.isDirectory(dir)) {
				return "ERROR: not a folder: " + dir;
			}
			ToolText.announce("Explored", dir.toString());
			try (Stream<Path> entries = Files.list(dir)) {
				List<Path> sorted = entries.sorted().limit(MAX_LIST_ENTRIES + 1).toList();
				StringBuilder result = new StringBuilder("Contents of " + dir + ":\n");
				sorted.stream().limit(MAX_LIST_ENTRIES).forEach(p -> result.append(p.getFileName())
						.append(Files.isDirectory(p) ? "/" : "").append('\n'));
				if (sorted.size() > MAX_LIST_ENTRIES) {
					result.append("...more entries not shown.\n");
				}
				return result.toString();
			}
		} catch (Exception exception) {
			return ToolText.error(exception);
		}
	}

	@Tool(description = "Read the text content of a file, such as notes, code, CSV, JSON, XML, Markdown or logs. "
			+ "Does not work for PDF, Word, Excel, images or other binary files.")
	public String readTextFile(@ToolParam(description = "File path, such as '~/Desktop/notes.txt'") String path) {
		try {
			Path file = guard.check(path);
			requireRegularFile(file);
			ToolText.announce("Read", file.toString());
			byte[] bytes;
			try (InputStream in = Files.newInputStream(file)) {
				bytes = in.readNBytes(MAX_READ_BYTES);
			}
			if (looksBinary(bytes)) {
				return "ERROR: " + file + " is a binary file and cannot be read as text.";
			}
			return ToolText.truncate(new String(bytes, UTF_8), MAX_READ_CHARS);
		} catch (Exception exception) {
			return ToolText.error(exception);
		}
	}

	@Tool(description = "Create a new text file with the given content. Creates missing folders too. "
			+ "If the file already exists the user is asked to approve overwriting it.")
	public String createFile(
			@ToolParam(description = "Path of the file to create, such as '~/Desktop/todo.txt'") String path,
			@ToolParam(description = "Text to write into the file") String content) {
		try {
			Path file = guard.check(path);
			if (Files.isDirectory(file)) {
				return "ERROR: " + file + " is a folder.";
			}
			boolean exists = Files.exists(file);
			if (exists && !confirmer.confirm("Overwrite existing file " + file + "?")) {
				return "Cancelled by the user. " + file + " was not changed.";
			}
			String text = content == null ? "" : content;
			Files.createDirectories(file.getParent());
			Files.writeString(file, text, UTF_8, WRITE, exists ? TRUNCATE_EXISTING : CREATE_NEW);
			ToolText.announce(exists ? "Overwrote" : "Created", file.toString());
			return (exists ? "Overwrote " : "Created ") + file + " (" + text.length() + " characters).";
		} catch (Exception exception) {
			return ToolText.error(exception);
		}
	}

	@Tool(description = "Edit a text file by replacing one exact piece of text with new text. Read the file first so "
			+ "the old text is copied exactly. The old text must occur exactly once in the file.")
	public String editFile(
			@ToolParam(description = "Path of the file to edit") String path,
			@ToolParam(description = "Exact existing text to replace, including spaces and line breaks") String oldText,
			@ToolParam(description = "Text to put in its place. Use an empty string to delete the old text.") String newText) {
		try {
			Path file = guard.check(path);
			requireRegularFile(file);
			if (oldText == null || oldText.isEmpty()) {
				return "ERROR: oldText must not be empty.";
			}
			String text = Files.readString(file, UTF_8);
			int count = countOccurrences(text, oldText);
			if (count == 0) {
				return "ERROR: the old text was not found in " + file
						+ ". Read the file again and copy the text exactly.";
			}
			if (count > 1) {
				return "ERROR: the old text appears " + count + " times in " + file
						+ ". Include more surrounding text so it matches once.";
			}
			ToolText.announce("Edited", file.toString());
			Files.writeString(file, text.replace(oldText, newText == null ? "" : newText), UTF_8);
			return "Edited " + file + ": replaced 1 occurrence.";
		} catch (Exception exception) {
			return ToolText.error(exception);
		}
	}

	@Tool(description = "Delete a file after user approval. Uses Trash when configured, or explicitly asks "
			+ "for permanent deletion when Trash is disabled. Folders cannot be deleted with this tool.")
	public String deleteFile(@ToolParam(description = "Path of the file to delete") String path) {
		try {
			Path file = guard.check(path);
			requireRegularFile(file);
			if (trashDir != null && !Files.isDirectory(trashDir)) {
				return "ERROR: the configured Trash directory is unavailable: " + trashDir;
			}
			String action = trashDir == null ? "Permanently delete " : "Delete (move to Trash) ";
			if (!confirmer.confirm(action + file + "?")) {
				return "Cancelled by the user. " + file + " was not deleted.";
			}
			if (trashDir != null) {
				Path target = uniqueName(trashDir, file.getFileName().toString());
				Files.move(file, target);
				ToolText.announce("Moved to Trash", file.toString());
				return "Moved " + file + " to the Trash (" + target + ").";
			}
			Files.delete(file);
			ToolText.announce("Deleted", file.toString());
			return "Permanently deleted " + file + ".";
		} catch (Exception exception) {
			return ToolText.error(exception);
		}
	}

	private void requireRegularFile(Path file) {
		if (!Files.exists(file)) {
			throw new IllegalArgumentException("File not found: " + file);
		}
		if (Files.isDirectory(file)) {
			throw new IllegalArgumentException(file + " is a folder, not a file.");
		}
	}

	private static Instant lastModified(Path file) {
		try {
			return Files.getLastModifiedTime(file).toInstant();
		} catch (IOException exception) {
			return Instant.EPOCH;
		}
	}

	private static boolean looksBinary(byte[] bytes) {
		int checked = Math.min(bytes.length, 8_000);
		for (int i = 0; i < checked; i++) {
			if (bytes[i] == 0) {
				return true;
			}
		}
		return false;
	}

	private static int countOccurrences(String text, String needle) {
		int count = 0;
		int index = text.indexOf(needle);
		while (index >= 0) {
			count++;
			index = text.indexOf(needle, index + needle.length());
		}
		return count;
	}

	/** "report.pdf" becomes "report 2.pdf" if that name is already taken in the folder. */
	private static Path uniqueName(Path dir, String name) {
		Path candidate = dir.resolve(name);
		int dot = name.lastIndexOf('.');
		String base = dot > 0 ? name.substring(0, dot) : name;
		String extension = dot > 0 ? name.substring(dot) : "";
		for (int i = 2; Files.exists(candidate); i++) {
			candidate = dir.resolve(base + " " + i + extension);
		}
		return candidate;
	}
}
