package com.chatbot.tools;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.COPY_ATTRIBUTES;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;
import static java.nio.file.StandardOpenOption.CREATE_NEW;
import static java.nio.file.StandardOpenOption.TRUNCATE_EXISTING;
import static java.nio.file.StandardOpenOption.WRITE;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.FileSystems;
import java.nio.file.FileVisitOption;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.chatbot.service.FileChange.Kind;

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
	private static final int MAX_RANGE_BYTES = 2_000_000;
	private static final int MAX_RANGE_LINES = 150;
	private static final int MAX_CODE_SEARCH_ENTRIES = 5_000;
	private static final int MAX_CODE_SEARCH_BYTES = 16_000_000;
	private static final int MAX_CODE_MATCHES = 30;
	private static final Pattern LINE_ENDING = Pattern.compile("\\r\\n|\\n|\\r");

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

			record Hit(Path path, FileTime modified) {}
			List<Hit> hits = new ArrayList<>();
			boolean[] stoppedEarly = { false };
			Files.walkFileTree(start, EnumSet.noneOf(FileVisitOption.class), MAX_DEPTH, new SimpleFileVisitor<>() {
				private long visited;

				@Override
				public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
					if (dir.equals(start)) {
						return FileVisitResult.CONTINUE;
					}
					return skipSearchFolder(dir) ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
				}

				@Override
				public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
					visited++;
					if (attrs.isRegularFile()) {
						String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
						boolean matches = glob ? matcher.matches(Path.of(name)) : name.contains(wanted);
						if (matches) {
							hits.add(new Hit(file, attrs.lastModifiedTime()));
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
			hits.sort(Comparator.comparing(Hit::modified).reversed().thenComparing(Hit::path));

			StringBuilder result = new StringBuilder();
			result.append("Found ").append(hits.size()).append(" file(s) under ").append(start);
			result.append(stoppedEarly[0] ? " (search stopped early; try a narrower folder)" : "").append(":\n");
			hits.stream().limit(MAX_RESULTS).map(Hit::path).forEach(p -> result.append(p).append('\n'));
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

	@Tool(description = "Read unnumbered text from a file. Use before editFile to copy a unique exact snippet. "
			+ "Long files are truncated. For a specific range use readFileLines.")
	public String readTextFile(@ToolParam(description = "File path, such as '~/Desktop/notes.txt'") String path) {
		try {
			Path file = guard.check(path);
			requireRegularFile(file);
			ToolText.announce("Read", file.toString());
			byte[] bytes = readBytes(file, MAX_READ_BYTES);
			if (looksBinary(bytes)) {
				return "ERROR: " + file + " is a binary file and cannot be read as text.";
			}
			return ToolText.truncate(new String(bytes, UTF_8), MAX_READ_CHARS);
		} catch (Exception exception) {
			return ToolText.error(exception);
		}
	}

	@Tool(description = "Find a literal string or code identifier inside project files. Returns full paths, "
			+ "line numbers and matching lines. Hidden folders and generated directories are skipped.")
	public String searchCode(
			@ToolParam(description = "Literal text or identifier to find (case-sensitive)") String query,
			@ToolParam(description = "Project folder to search recursively") String folder,
			@ToolParam(description = "Optional file name glob such as *.java", required = false) String fileGlob) {
		if (ToolText.isBlank(query) || query.length() > 256 || query.indexOf('\n') >= 0 || query.indexOf('\r') >= 0) {
			return "ERROR: give a single-line search string of 1 to 256 characters.";
		}
		try {
			Path start = guard.check(folder);
			if (!Files.isDirectory(start)) {
				return "ERROR: not a folder: " + start;
			}
			PathMatcher matcher = ToolText.isBlank(fileGlob) ? null
					: FileSystems.getDefault().getPathMatcher("glob:" + fileGlob);
			ToolText.announce("Searched code", start.toString());
			StringBuilder matches = new StringBuilder();
			var search = new SimpleFileVisitor<Path>() {
				int visited;
				int bytesRead;
				int hits;
				boolean stopped;
				boolean skipped;

				private boolean shouldStop() {
					stopped = ++visited > MAX_CODE_SEARCH_ENTRIES || bytesRead >= MAX_CODE_SEARCH_BYTES
							|| Thread.currentThread().isInterrupted();
					return stopped;
				}

				@Override
				public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
					if (shouldStop()) {
						return FileVisitResult.TERMINATE;
					}
					return start.equals(dir) || !skipSearchFolder(dir) ? FileVisitResult.CONTINUE : FileVisitResult.SKIP_SUBTREE;
				}

				@Override
				public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
					if (shouldStop()) {
						return FileVisitResult.TERMINATE;
					}
					if (attrs.isDirectory()) {
						skipped |= !skipSearchFolder(file);
					}
					if (!attrs.isRegularFile() || file.getFileName().toString().startsWith(".")
							|| PathGuard.PROTECTED_NAMES.contains(file.getFileName().toString())
							|| (matcher != null && !matcher.matches(file.getFileName()))) {
						return FileVisitResult.CONTINUE;
					}
					int remaining = Math.min(MAX_READ_BYTES, MAX_CODE_SEARCH_BYTES - bytesRead);
					if (attrs.size() > remaining) {
						skipped = true;
						return FileVisitResult.CONTINUE;
					}
					try {
						Path checked = guard.check(file.toString());
						// The walk does not follow links. Skip paths changed since the visit began.
						if (!checked.equals(file) || !Files.isRegularFile(checked, LinkOption.NOFOLLOW_LINKS)) {
							return FileVisitResult.CONTINUE;
						}
						byte[] bytes = readBytes(checked, remaining + 1);
						bytesRead += bytes.length;
						if (bytes.length > remaining || looksBinary(bytes)) {
							skipped |= bytes.length > remaining;
							return FileVisitResult.CONTINUE;
						}
						try (var lines = new String(bytes, UTF_8).lines()) {
							var iterator = lines.iterator();
							for (int number = 1; iterator.hasNext(); number++) {
								String line = iterator.next();
								int offset = line.indexOf(query);
								if (offset >= 0) {
									int from = Math.max(0, offset - 60);
									int to = Math.min(line.length(), Math.max(from + 240, offset + query.length()));
									matches.append(file).append(':').append(number).append(": ")
											.append(from > 0 ? "..." : "").append(line.substring(from, to).strip())
											.append(to < line.length() ? "..." : "").append('\n');
									if (++hits >= MAX_CODE_MATCHES || matches.length() >= ToolText.MAX_OUTPUT_CHARS) {
										stopped = true;
										return FileVisitResult.TERMINATE;
									}
								}
							}
						}
					} catch (IOException | IllegalArgumentException exception) {
						skipped = true;
					}
					return FileVisitResult.CONTINUE;
				}

				@Override
				public FileVisitResult visitFileFailed(Path file, IOException exception) {
					skipped = true;
					return shouldStop() ? FileVisitResult.TERMINATE : FileVisitResult.CONTINUE;
				}
			};
			Files.walkFileTree(start, EnumSet.noneOf(FileVisitOption.class), MAX_DEPTH, search);
			String results = matches.isEmpty() ? "No matching lines under " + start + "."
					: ToolText.truncate(matches.toString(), ToolText.MAX_OUTPUT_CHARS);
			return results + (search.stopped || search.skipped
					? "\nSearch was partial. Try a narrower folder or file glob." : "");
		} catch (Exception exception) {
			return ToolText.error(exception);
		}
	}

	@Tool(description = "Read a range of lines from a text file with line numbers. Use after code search or "
			+ "to inspect part of a file. Returns up to 150 lines within the first 2 MB.")
	public String readFileLines(
			@ToolParam(description = "Full path of the text file") String path,
			@ToolParam(description = "First line to read, counted from 1") Integer startLine,
			@ToolParam(description = "Last line to read, inclusive") Integer endLine) {
		if (startLine == null || endLine == null || startLine < 1 || endLine < startLine
				|| endLine - startLine >= MAX_RANGE_LINES) {
			return "ERROR: give a 1-based range of up to 150 lines.";
		}
		try {
			Path file = guard.check(path);
			if (!Files.isRegularFile(file)) {
				return "ERROR: not a regular file: " + file;
			}
			byte[] bytes = readBytes(file, MAX_RANGE_BYTES + 1);
			if (looksBinary(bytes)) {
				return "ERROR: " + file + " is a binary file and cannot be read as text.";
			}
			boolean bounded = bytes.length > MAX_RANGE_BYTES;
			String text = new String(bytes, 0, Math.min(bytes.length, MAX_RANGE_BYTES), UTF_8);
			if (bounded) {
				text = text.substring(0, Math.max(text.lastIndexOf('\n'), text.lastIndexOf('\r')) + 1);
			}
			StringBuilder result = new StringBuilder();
			int number = startLine;
			try (var lines = text.lines()) {
				var iterator = lines.skip(startLine - 1L).iterator();
				while (number <= endLine && iterator.hasNext() && result.length() < MAX_READ_CHARS) {
					result.append(number++).append(": ").append(iterator.next()).append('\n');
				}
			}
			ToolText.announce("Read", file.toString());
			if (result.isEmpty()) {
				return bounded ? "Requested lines were not found within the first 2 MB." : "Requested lines are past the end of the file.";
			}
			String output = ToolText.truncate(result.toString(), MAX_READ_CHARS);
			if (number <= endLine) {
				output += result.length() >= MAX_READ_CHARS ? "\nOutput limit reached. Continue at line " + number + "."
						: bounded ? "\nRead stopped at the 2 MB limit." : "\nEnd of file.";
			}
			return output;
		} catch (Exception exception) {
			return ToolText.error(exception);
		}
	}

	@Tool(description = "Create a folder and missing parents. Returns the absolute path. Existing folders are accepted.")
	public String createDirectory(@ToolParam(description = "Folder path") String path) {
		try {
			return "Folder ready: " + Files.createDirectories(guard.check(path));
		} catch (Exception exception) {
			return ToolText.error(exception);
		}
	}

	@Tool(description = "Inspect a path: existence, type, size in bytes for files, and last modified time.")
	public String getFileInfo(@ToolParam(description = "File or folder path") String path) {
		try {
			Path file = guard.check(path);
			if (Files.notExists(file)) return "Missing: " + file;
			BasicFileAttributes info = Files.readAttributes(file, BasicFileAttributes.class);
			String type = info.isDirectory() ? "Directory" : info.isRegularFile() ? "File" : "Other";
			return type + ": " + file + (info.isRegularFile() ? " (" + info.size() + " bytes)" : "")
					+ ", modified " + info.lastModifiedTime();
		} catch (Exception exception) {
			return ToolText.error(exception);
		}
	}

	@Tool(description = "Copy one regular file to a new file in an existing folder. Existing destinations are refused.")
	public String copyFile(@ToolParam(description = "Existing file path") String source,
			@ToolParam(description = "New file path") String destination) {
		try {
			Path from = guard.check(source);
			requireRegularFile(from);
			Path target = Files.copy(from, guard.check(destination));
			FileChanges.record(target, Kind.CREATED, "", FileChanges.readForDiff(target));
			return "Copied to " + target;
		} catch (Exception exception) {
			return ToolText.error(exception);
		}
	}

	@Tool(description = "Move or rename one regular file after approval. Destination must be a new file path.")
	public String moveFile(@ToolParam(description = "Existing file path") String source,
			@ToolParam(description = "New file path in an existing folder") String destination) {
		try {
			Path from = guard.check(source);
			Path target = guard.check(destination);
			requireRegularFile(from);
			if (Files.exists(target)) return "ERROR: destination already exists: " + target;
			if (!confirmer.confirm("Move " + from + " to " + target + "?")) return "Cancelled by the user.";
			if (!guard.check(source).equals(from) || !guard.check(destination).equals(target)) {
				return "ERROR: path changed during approval.";
			}
			requireRegularFile(from);
			Files.move(from, target);
			String text = FileChanges.readForDiff(target);
			FileChanges.record(from, Kind.DELETED, text, "");
			FileChanges.record(target, Kind.CREATED, "", text);
			return "Moved to " + target;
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
			if (content == null) return "ERROR: supply the file contents (an empty string creates an empty file).";
			Path file = guard.check(path);
			if (Files.exists(file)) {
				return replaceFile(path, content);
			}
			return writeNewFile(file, content);
		} catch (Exception exception) {
			return ToolText.error(exception);
		}
	}

	@Tool(description = "Replace one unique snippet in an existing text file, or insert next to it by including "
			+ "the original snippet in newText. Copy oldText from readTextFile. For the end of a file use appendToFile. "
			+ "For a whole-file rewrite use replaceFile.")
	public String editFile(
			@ToolParam(description = "Path of the file to edit") String path,
			@ToolParam(description = "Exact existing text to replace, including spaces and line breaks") String oldText,
			@ToolParam(description = "Text to put in its place. Use an empty string to delete the old text.") String newText) {
		try {
			if (oldText == null || oldText.isEmpty()) {
				return "ERROR: oldText must not be empty.";
			}
			if (newText == null) {
				return "ERROR: supply newText. Use an empty string for intentional deletion.";
			}
			Path file = guard.check(path);
			String text = readEditableText(file);
			String ending = lineEnding(text);
			String anchor = text.contains(oldText) ? oldText : normalizeLineEndings(oldText, ending);
			int start = text.indexOf(anchor);
			if (start < 0) {
				return "ERROR: oldText was not found in " + file
						+ ". Copy a smaller unique snippet from readTextFile, or use appendToFile or replaceFile if appropriate.";
			}
			if (text.indexOf(anchor, start + 1) >= 0) {
				return "ERROR: oldText appears more than once in " + file + ". Include more surrounding text.";
			}
			String revised = text.substring(0, start) + normalizeLineEndings(newText, ending)
					+ text.substring(start + anchor.length());
			if (text.equals(revised)) {
				return "No changes needed in " + file + ".";
			}
			writeEdit(file, text, revised, "Edited");
			return "Edited " + file + ": replaced 1 occurrence.";
		} catch (Exception exception) {
			return ToolText.error(exception);
		}
	}

	@Tool(description = "Add text or code at the end of an existing text file. Keeps all existing contents and "
			+ "starts a new line if needed. Pass only the text to add.")
	public String appendToFile(@ToolParam(description = "Path to the existing text file") String path,
			@ToolParam(description = "New text to append") String content) {
		try {
			if (content == null || content.isEmpty()) {
				return "ERROR: supply the text to append.";
			}
			Path file = guard.check(path);
			String text = readEditableText(file);
			String ending = lineEnding(text);
			String addition = normalizeLineEndings(content, ending);
			String separator = text.isEmpty() || text.endsWith("\n") || text.endsWith("\r") || addition.startsWith(ending)
					? "" : ending;
			writeEdit(file, text, text + separator + addition, "Appended to");
			return "Appended to " + file + ".";
		} catch (Exception exception) {
			return ToolText.error(exception);
		}
	}

	@Tool(description = "Write complete text file contents. Creates a missing file and parent folders. "
			+ "The app requests overwrite approval. Use this for whole-file rewrites.")
	public String replaceFile(@ToolParam(description = "Path to the text file") String path,
			@ToolParam(description = "Complete new file contents. An empty string clears the file.") String content) {
		try {
			if (content == null) {
				return "ERROR: supply the complete new file contents.";
			}
			Path file = guard.check(path);
			if (Files.notExists(file)) return writeNewFile(file, content);
			String text = readEditableText(file);
			String revised = normalizeLineEndings(content, lineEnding(text));
			if (text.equals(revised)) {
				return "No changes needed in " + file + ".";
			}
			if (!confirmer.confirm("Overwrite existing file " + file + "?")) {
				return "Cancelled by the user. " + file + " was not changed.";
			}
			writeEdit(file, text, revised, "Overwrote");
			return "Overwrote " + file + " (" + revised.length() + " characters).";
		} catch (Exception exception) {
			return ToolText.error(exception);
		}
	}

	private String writeNewFile(Path file, String text) throws IOException {
		Files.createDirectories(file.getParent());
		Files.writeString(file, text, UTF_8, WRITE, CREATE_NEW);
		if (!FileChanges.record(file, Kind.CREATED, "", text)) {
			ToolText.announce("Created", file.toString());
		}
		return "Created " + file + " (" + text.length() + " characters).";
	}

	private String readEditableText(Path file) throws IOException {
		requireRegularFile(file);
		String text = Files.readString(file, UTF_8);
		if (text.indexOf('\0') >= 0) {
			throw new IOException("Cannot edit a binary file: " + file);
		}
		return text;
	}

	private synchronized void writeEdit(Path file, String before, String revised, String action) throws IOException {
		if (revised.indexOf('\0') >= 0) {
			throw new IOException("The replacement must be text.");
		}
		if (!guard.check(file.toString()).equals(file) || !before.equals(readEditableText(file))) {
			throw new IOException("File changed while preparing the edit. Read it again: " + file);
		}
		Path temporary = Files.createTempFile(file.getParent(), ".modelflow-", ".tmp");
		try {
			Files.copy(file, temporary, REPLACE_EXISTING, COPY_ATTRIBUTES, LinkOption.NOFOLLOW_LINKS);
			if (!Files.isRegularFile(temporary, LinkOption.NOFOLLOW_LINKS)) {
				throw new IOException("File changed while preparing the edit: " + file);
			}
			Files.writeString(temporary, revised, UTF_8, WRITE, TRUNCATE_EXISTING);
			if (!guard.check(file.toString()).equals(file) || !before.equals(readEditableText(file))) {
				throw new IOException("File changed while preparing the edit. Read it again: " + file);
			}
			Files.move(temporary, file, ATOMIC_MOVE, REPLACE_EXISTING);
		} finally {
			Files.deleteIfExists(temporary);
		}
		if (!FileChanges.record(file, Kind.MODIFIED, before, revised)) {
			ToolText.announce(action, file.toString());
		}
	}

	private static String lineEnding(String text) {
		var match = LINE_ENDING.matcher(text);
		return match.find() ? match.group() : "\n";
	}

	private static String normalizeLineEndings(String text, String ending) {
		return text.replace("\r\n", "\n").replace('\r', '\n').replace("\n", ending);
	}

	@Tool(description = "Delete a file after user approval. Uses Trash when configured, or explicitly asks "
			+ "for permanent deletion when Trash is disabled. Folders cannot be deleted with this tool.")
	public String deleteFile(@ToolParam(description = "Path of the file to delete") String path) {
		return deleteFile(path, trashDir);
	}

	@Tool(description = "Permanently delete a file after explicit user approval, bypassing the Trash.")
	public String permanentlyDeleteFile(@ToolParam(description = "Path of the file to permanently delete") String path) {
		return deleteFile(path, null);
	}

	@Tool(description = "Permanently delete an empty folder after explicit user approval.")
	public String deleteFolder(@ToolParam(description = "Path of the empty folder") String path) {
		try {
			Path directory = guard.check(path);
			if (guard.roots().contains(directory) || !Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)
					|| Files.isSymbolicLink(guard.resolve(path))) {
				return "ERROR: choose an empty folder below an allowed root.";
			}
			try (var entries = Files.list(directory)) {
				if (entries.findAny().isPresent()) {
					return "ERROR: folder must be empty: " + directory;
				}
			}
			if (!confirmer.confirm("Permanently delete empty folder " + directory + "?")) {
				return "Cancelled by the user. The folder was not deleted.";
			}
			Files.delete(directory);
			return "Permanently deleted folder " + directory + ".";
		} catch (Exception exception) {
			return ToolText.error(exception);
		}
	}

	private String deleteFile(String path, Path trashDir) {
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
			String before = FileChanges.readForDiff(file);
			if (trashDir != null) {
				Path target = uniqueName(trashDir, file.getFileName().toString());
				Files.move(file, target);
				if (!FileChanges.record(file, Kind.DELETED, before, "")) {
					ToolText.announce("Moved to Trash", file.toString());
				}
				return "Moved " + file + " to the Trash (" + target + ").";
			}
			Files.delete(file);
			if (!FileChanges.record(file, Kind.DELETED, before, "")) {
				ToolText.announce("Deleted", file.toString());
			}
			return "Permanently deleted " + file + ".";
		} catch (Exception exception) {
			return ToolText.error(exception);
		}
	}

	private void requireRegularFile(Path file) {
		if (!Files.exists(file)) {
			throw new IllegalArgumentException("File not found: " + file);
		}
		if (!Files.isRegularFile(file)) {
			throw new IllegalArgumentException("Not a regular file: " + file);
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

	private static boolean skipSearchFolder(Path dir) {
		String name = dir.getFileName().toString();
		return name.startsWith(".") || SKIP_FOLDERS.contains(name) || PathGuard.PROTECTED_NAMES.contains(name);
	}

	private static byte[] readBytes(Path file, int limit) throws IOException {
		try (InputStream in = Files.newInputStream(file)) {
			return in.readNBytes(limit);
		}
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
