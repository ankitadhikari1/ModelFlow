package com.chatbot.service;

import java.util.List;
import java.util.UUID;

/** Display information for one completed file operation. */
public record FileChange(UUID id, String path, Kind kind, Integer added, Integer removed, List<Hunk> hunks,
		String notice) {

	public FileChange {
		hunks = List.copyOf(hunks);
	}

	int detailSize() {
		return hunks.stream().flatMap(hunk -> hunk.lines().stream()).mapToInt(line -> line.length() + 4).sum();
	}

	FileChange withoutDetails() {
		return new FileChange(id, path, kind, added, removed, List.of(), "This turn reached its diff display limit.");
	}

	public enum Kind {
		CREATED, MODIFIED, DELETED
	}

	/** Lines carry their unified diff prefix: space, plus, minus, or backslash for a note. */
	public record Hunk(int oldStart, int oldCount, int newStart, int newCount, List<String> lines) {

		public Hunk {
			lines = List.copyOf(lines);
		}
	}
}
