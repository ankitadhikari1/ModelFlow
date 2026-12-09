package com.chatbot.tools;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

import com.chatbot.service.ChatRun;
import com.chatbot.service.FileChange;
import com.chatbot.service.FileChange.Hunk;
import com.chatbot.service.FileChange.Kind;
import com.github.difflib.DiffUtils;
import com.github.difflib.algorithm.myers.MyersDiffWithLinearSpace;
import com.github.difflib.patch.AbstractDelta;

/** Captures changes made by the native file tools as line-numbered patches. */
final class FileChanges {

	private static final int MAX_BYTES = 128 * 1024;
	private static final int MAX_LINES = 6_000;
	private static final int CONTEXT = 3;
	private static final Pattern LINE_BOUNDARY = Pattern.compile("(?<=\\n)|(?<=\\r)(?!\\n)");

	private FileChanges() {
	}

	static String readForDiff(Path file) {
		if (ChatRun.currentToolRun() == null || !Files.isRegularFile(file)) {
			return null;
		}
		try (var input = Files.newInputStream(file)) {
			byte[] bytes = input.readNBytes(MAX_BYTES + 1);
			if (bytes.length <= MAX_BYTES) {
				return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
			}
		} catch (IOException exception) {
			// This snapshot is only used for the display. The original file operation handles its own I/O.
		}
		return null;
	}

	static boolean record(Path file, Kind kind, String before, String after) {
		ChatRun run = ChatRun.currentToolRun();
		if (run == null || (kind == Kind.MODIFIED && before != null && before.equals(after))) {
			return false;
		}
		return run.recordFileChange(compare(file.toString(), kind, before, after));
	}

	static FileChange compare(String path, Kind kind, String before, String after) {
		UUID id = UUID.randomUUID();
		if (!displayable(before) || !displayable(after)) {
			return new FileChange(id, path, kind, null, null, List.of(), "Text diff unavailable for this file.");
		}
		List<String> oldLines = lines(before);
		List<String> newLines = lines(after);
		if (oldLines.size() + newLines.size() > MAX_LINES) {
			return new FileChange(id, path, kind, null, null, List.of(), "This file exceeds the diff display limit.");
		}
		var deltas = DiffUtils.diff(oldLines, newLines, new MyersDiffWithLinearSpace<String>()).getDeltas();
		int added = deltas.stream().mapToInt(delta -> delta.getTarget().size()).sum();
		int removed = deltas.stream().mapToInt(delta -> delta.getSource().size()).sum();
		List<Hunk> hunks = new ArrayList<>();
		for (int first = 0; first < deltas.size();) {
			int end = first + 1;
			int lastChangedLine = endOf(deltas.get(first));
			while (end < deltas.size() && deltas.get(end).getSource().getPosition() - lastChangedLine <= CONTEXT * 2) {
				lastChangedLine = Math.max(lastChangedLine, endOf(deltas.get(end++)));
			}
			hunks.add(hunk(oldLines, deltas.subList(first, end), lastChangedLine));
			first = end;
		}
		return new FileChange(id, path, kind, added, removed, hunks, hunks.isEmpty() ? "Empty file." : null);
	}

	private static boolean displayable(String text) {
		return text != null && text.length() <= MAX_BYTES && text.indexOf('\0') < 0;
	}

	private static List<String> lines(String text) {
		return text.isEmpty() ? List.of() : List.of(LINE_BOUNDARY.split(text));
	}

	private static int endOf(AbstractDelta<String> delta) {
		return delta.getSource().getPosition() + delta.getSource().size();
	}

	private static Hunk hunk(List<String> oldLines, List<AbstractDelta<String>> deltas, int lastChangedLine) {
		var first = deltas.getFirst();
		int oldStart = Math.max(0, first.getSource().getPosition() - CONTEXT);
		int newStart = first.getTarget().getPosition() - (first.getSource().getPosition() - oldStart);
		int oldEnd = Math.min(oldLines.size(), lastChangedLine + CONTEXT);
		int oldPosition = oldStart;
		int newCount = oldEnd - oldStart;
		List<String> rows = new ArrayList<>();
		List<String> removed = new ArrayList<>();
		List<String> added = new ArrayList<>();
		for (var delta : deltas) {
			int position = delta.getSource().getPosition();
			if (position > oldPosition) {
				append(rows, '-', removed);
				append(rows, '+', added);
				removed.clear();
				added.clear();
				append(rows, ' ', oldLines.subList(oldPosition, position));
			}
			removed.addAll(delta.getSource().getLines());
			added.addAll(delta.getTarget().getLines());
			oldPosition = Math.max(oldPosition, endOf(delta));
			newCount += delta.getTarget().size() - delta.getSource().size();
		}
		append(rows, '-', removed);
		append(rows, '+', added);
		append(rows, ' ', oldLines.subList(oldPosition, oldEnd));
		int oldCount = oldEnd - oldStart;
		return new Hunk(oldCount == 0 ? oldStart : oldStart + 1, oldCount,
				newCount == 0 ? newStart : newStart + 1, newCount, rows);
	}

	private static void append(List<String> rows, char prefix, List<String> lines) {
		for (String line : lines) {
			int end = line.length();
			if (line.endsWith("\r\n")) {
				end -= 2;
			} else if (line.endsWith("\n") || line.endsWith("\r")) {
				end--;
			}
			rows.add(prefix + line.substring(0, end));
			if (end == line.length()) {
				rows.add("\\ No newline at end of file");
			}
		}
	}
}
