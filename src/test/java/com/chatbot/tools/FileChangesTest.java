package com.chatbot.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

import com.chatbot.service.FileChange.Hunk;
import com.chatbot.service.FileChange.Kind;

class FileChangesTest {

	@Test
	void producesSeparateHunksWithOldAndNewLineNumbers() {
		String before = IntStream.rangeClosed(1, 16).mapToObj(line -> "line " + line + "\n").collect(Collectors.joining());
		String after = before.replace("line 1\n", "first\nsecond\n").replace("line 15\n", "last edit\n");

		var diff = FileChanges.compare("Test.java", Kind.MODIFIED, before, after);

		assertEquals(3, diff.added());
		assertEquals(2, diff.removed());
		assertEquals(List.of(
				new Hunk(1, 4, 1, 5, List.of("-line 1", "+first", "+second", " line 2", " line 3", " line 4")),
				new Hunk(12, 5, 13, 5, List.of(" line 12", " line 13", " line 14", "-line 15", "+last edit", " line 16"))),
				diff.hunks());
	}

	@Test
	void representsCreationDeletionAndMissingFinalNewlines() {
		var created = FileChanges.compare("new.txt", Kind.CREATED, "", "one\n\ntwo");
		assertEquals(3, created.added());
		assertEquals(0, created.removed());
		assertEquals(new Hunk(0, 0, 1, 3, List.of("+one", "+", "+two", "\\ No newline at end of file")),
				created.hunks().getFirst());

		var deleted = FileChanges.compare("old.txt", Kind.DELETED, "old\r\n", "");
		assertEquals(1, deleted.removed());
		assertEquals(new Hunk(1, 1, 0, 0, List.of("-old")), deleted.hunks().getFirst());
	}
}
