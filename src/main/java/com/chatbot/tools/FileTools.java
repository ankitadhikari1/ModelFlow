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
	private static final int MAX_LIST_DEPTH = 3;
	private static final int MAX_RANGE_BYTES = 2_000_000;
	private static final int MAX_RANGE_LINES = 150;
	private static final int MAX_CODE_SEARCH_ENTRIES = 5_000;
	private static final int MAX_CODE_SEARCH_BYTES = 16_000_000;
	private static final int MAX_CODE_MATCHES = 30;
	private static final Pattern LINE_ENDING = Pattern.compile("\\r\\n|\\n|\\r");

	/** Folders skipped while searching: huge, generated, or not where people keep their files. */
	private static final List<String> SKIP_FOLDERS = List.of(
			"node_modules", "target", "build", "dist", "out", "coverage", "venv", "__pycache__", "Library", "Applications",
			"AppData", "$RECYCLE.BIN", "System Volume Information");

	private final PathGuard guard;
	private final ActionConfirmer confirmer;
	/** A Trash folder to move deleted files into; null with {@link #systemTrash} or for permanent deletion. */
	private final Path trashDir;
	/** Use the operating system's Trash or Recycle Bin. */
	private final boolean systemTrash;

	public FileTools(PathGuard guard, ActionConfirmer confirmer,
			@Value("${agent.tools.trash-dir:auto}") String trashDir) {
		this.guard = guard;
		this.confirmer = confirmer;
		// A blank setting means "delete permanently" instead of moving to the Trash.
		// "auto" uses the OS Trash or Recycle Bin, a path uses that folder, and a blank value deletes permanently.
		this.systemTrash = "auto".equalsIgnoreCase(trashDir == null ? "" : trashDir.strip());
		this.trashDir = systemTrash || ToolText.isBlank(trashDir) ? null : Path.of(trashDir.strip());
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

	@Tool(description = "List the files and subfolders inside a folder. Folders end with '/'. Use depth 2 or 3 to "
			+ "see a project's structure in one call; hidden and generated folders are not expanded.")
	public String listFolder(@ToolParam(description = "Folder path, such as '~/Downloads'") String folder,
			@ToolParam(description = "How many levels to show, 1 to 3. Default 1.", required = false) Integer depth) {
		try {
			Path dir = guard.check(folder);
			if (!Files.isDirectory(dir)) {
				return "ERROR: not a folder: " + dir;
			}
			int levels = depth == null ? 1 : Math.clamp(depth, 1, MAX_LIST_DEPTH);
			ToolText.announce("Explored", dir.toString());
			StringBuilder result = new StringBuilder("Contents of " + dir + ":\n");
			int[] shown = { 0 };
			boolean complete = listTree(dir, "", levels, result, shown);
			if (!complete) {
				result.append("...more entries not shown. List a subfolder for the rest.\n");
			}
			return result.toString();
		} catch (Exception exception) {
			return ToolText.error(exception);
		}
	}

	/** Appends an indented tree. Returns false when the entry limit cut the listing short. */
	private boolean listTree(Path dir, String indent, int levels, StringBuilder result, int[] shown) throws IOException {
		List<Path> sorted;
		try (Stream<Path> entries = Files.list(dir)) {
			sorted = entries.sorted().limit(MAX_LIST_ENTRIES + 1L).toList();
		}
		for (Path entry : sorted) {
			if (shown[0]++ >= MAX_LIST_ENTRIES) {
				return false;
			}
			boolean folder = Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS);
			result.append(indent).append(entry.getFileName()).append(folder ? "/" : "").append('\n');
			if (folder && levels > 1 && !skipSearchFolder(entry)) {
				try {
					if (!listTree(entry, indent + "  ", levels - 1, result, shown)) {
						return false;
					}
				} catch (IOException unreadable) {
					result.append(indent).append("  (unreadable)\n");
				}
			}
		}
		return true;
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
			@ToolParam(description = "Literal text or identifier to find") String query,
			@ToolParam(description = "Project folder to search recursively") String folder,
			@ToolParam(description = "Optional file name glob such as *.java", required = false) String fileGlob,
			@ToolParam(description = "Match regardless of letter case. Default false.", required = false) Boolean ignoreCase) {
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
			boolean anyCase = Boolean.TRUE.equals(ignoreCase);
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
							|| PathGuard.isProtected(file.getFileName().toString())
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
								int offset = anyCase ? indexOfIgnoreCase(line, query) : line.indexOf(query);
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

	@Tool(description = "Write a whole text file: creates it (and missing folders) or rewrites an existing file. "
			+ "Overwriting needs user approval. For small changes to an existing file prefer editFile or appendToFile.")
	public String createFile(
			@ToolParam(description = "Path of the file, such as '~/Desktop/todo.txt'") String path,
			@ToolParam(description = "Complete file contents. An empty string creates or clears the file.") String content) {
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
			+ "For a whole-file rewrite use createFile.")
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
						+ ". Copy a smaller unique snippet from readTextFile, or use appendToFile or createFile if appropriate.";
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

	/** Whole-file rewrite behind {@link #createFile}. Not a separate model tool: one write tool is enough. */
	public String replaceFile(String path, String content) {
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

	@Tool(description = "Delete a file or a folder (with everything in it) after user approval. Use this whenever the "
			+ "user asks to delete or remove a file or folder; never empty a file instead. It goes to the Trash or "
			+ "Recycle Bin (recoverable) when available; otherwise the user approves permanent deletion.")
	public String deletePath(@ToolParam(description = "Path of the file or folder to delete") String path) {
		try {
			Path target = guard.check(path);
			if (Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) {
				return deleteDirectory(target);
			}
		} catch (Exception exception) {
			return ToolText.error(exception);
		}
		return deleteFile(path, false);
	}

	/** Deletes a file permanently, skipping the Trash, after approval. Not offered to the model. */
	public String permanentlyDeleteFile(String path) {
		return deleteFile(path, true);
	}

	/** Deletes one file. Kept for callers that only handle files; the model uses {@link #deletePath}. */
	public String deleteFile(String path) {
		return deleteFile(path, false);
	}

	private String deleteDirectory(Path directory) throws Exception {
		if (guard.roots().contains(directory) || directory.equals(Path.of(System.getProperty("user.home")).toRealPath())
				|| directory.getParent() == null) {
			return "ERROR: refusing to delete " + directory + ". Choose a folder inside an allowed folder.";
		}
		long[] counts = countEntries(directory);
		String contents = counts[0] + counts[1] == 0 ? "empty folder"
				: "folder with " + counts[0] + (counts[0] == 1 ? " file" : " files")
						+ (counts[1] > 0 ? " and " + counts[1] + (counts[1] == 1 ? " subfolder" : " subfolders") : "")
						+ (counts[2] > 0 ? " (or more)" : "");
		boolean toSystemTrash = systemTrash;
		boolean toFolder = trashDir != null;
		if (toFolder && !Files.isDirectory(trashDir)) {
			return "ERROR: the configured Trash directory is unavailable: " + trashDir;
		}
		if (toSystemTrash && !HostPlatform.systemTrashAvailable()) {
			return "ERROR: this system has no Trash. Set agent.tools.trash-dir to a folder, or to an empty "
					+ "value to allow permanent deletion with approval.";
		}
		boolean recoverable = toSystemTrash || toFolder;
		if (!confirmer.confirm((recoverable ? "Delete (move to Trash) " : "Permanently delete ") + contents + " "
				+ directory + "?")) {
			return "Cancelled by the user. " + directory + " was not deleted.";
		}
		if (recoverable) {
			String target = toFolder ? HostPlatform.moveToFolder(directory, trashDir).toString()
					: HostPlatform.moveToSystemTrash(directory);
			ToolText.announce("Moved to Trash", directory.toString());
			return "Moved " + contents + " " + directory + " to the Trash (" + target + ").";
		}
		deleteTree(directory);
		ToolText.announce("Deleted", directory.toString());
		return "Permanently deleted " + contents + " " + directory + ".";
	}

	/** Files, folders, and 1 when the count stopped early (very large trees). Symbolic links count as files. */
	private static long[] countEntries(Path directory) throws IOException {
		long[] counts = new long[3];
		try (var walk = Files.walk(directory)) {
			walk.skip(1).limit(100_000).forEach(entry -> counts[Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS) ? 1 : 0]++);
		}
		counts[2] = counts[0] + counts[1] >= 100_000 ? 1 : 0;
		return counts;
	}

	/** Deletes a tree without following symbolic links, so a link never leads outside the folder. */
	private static void deleteTree(Path directory) throws IOException {
		Files.walkFileTree(directory, new java.nio.file.SimpleFileVisitor<>() {
			@Override
			public java.nio.file.FileVisitResult visitFile(Path file, java.nio.file.attribute.BasicFileAttributes attributes)
					throws IOException {
				Files.delete(file);
				return java.nio.file.FileVisitResult.CONTINUE;
			}

			@Override
			public java.nio.file.FileVisitResult postVisitDirectory(Path folder, IOException failure) throws IOException {
				if (failure != null) {
					throw failure;
				}
				Files.delete(folder);
				return java.nio.file.FileVisitResult.CONTINUE;
			}
		});
	}

	private String deleteFile(String path, boolean permanent) {
		try {
			Path file = guard.check(path);
			requireRegularFile(file);
			boolean toSystemTrash = !permanent && systemTrash;
			boolean toFolder = !permanent && trashDir != null;
			if (toFolder && !Files.isDirectory(trashDir)) {
				return "ERROR: the configured Trash directory is unavailable: " + trashDir;
			}
			if (toSystemTrash && !HostPlatform.systemTrashAvailable()) {
				return "ERROR: this system has no Trash. Set agent.tools.trash-dir to a folder, or to an empty "
						+ "value to allow permanent deletion with approval.";
			}
			String action = toSystemTrash || toFolder ? "Delete (move to Trash) " : "Permanently delete ";
			if (!confirmer.confirm(action + file + "?")) {
				return "Cancelled by the user. " + file + " was not deleted.";
			}
			String before = FileChanges.readForDiff(file);
			if (toSystemTrash || toFolder) {
				String target = toFolder ? HostPlatform.moveToFolder(file, trashDir).toString()
						: HostPlatform.moveToSystemTrash(file);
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

	/** Case-insensitive indexOf that keeps offsets valid for the original line. */
	static int indexOfIgnoreCase(String line, String query) {
		for (int i = 0, last = line.length() - query.length(); i <= last; i++) {
			if (line.regionMatches(true, i, query, 0, query.length())) {
				return i;
			}
		}
		return -1;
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
		return name.startsWith(".") || SKIP_FOLDERS.contains(name) || PathGuard.isProtected(name);
	}

	private static byte[] readBytes(Path file, int limit) throws IOException {
		try (InputStream in = Files.newInputStream(file)) {
			return in.readNBytes(limit);
		}
	}

}
