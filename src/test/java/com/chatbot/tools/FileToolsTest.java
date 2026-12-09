package com.chatbot.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.chatbot.cli.ConsoleInput;

class FileToolsTest {

	@TempDir
	Path root;

	/** Builds the tools with the given terminal answers for approval prompts (e.g. "y\n"). */
	private FileTools tools(String answers) {
		ConsoleInput input = new ConsoleInput(new ByteArrayInputStream(answers.getBytes(StandardCharsets.UTF_8)));
		PathGuard guard = new PathGuard(root.toString());
		return new FileTools(guard, new ActionConfirmer(input), root.resolve(".Trash").toString());
	}

	@Test
	void findsFilesByGlobAndByPartOfName() throws Exception {
		Files.createDirectories(root.resolve("docs/sub"));
		Files.writeString(root.resolve("docs/sub/report-2026.pdf"), "x");
		Files.writeString(root.resolve("docs/notes.txt"), "x");

		FileTools tools = tools("");

		String byGlob = tools.findFiles("*.pdf", root.toString());
		assertTrue(byGlob.contains("report-2026.pdf"), byGlob);
		assertFalse(byGlob.contains("notes.txt"), byGlob);
		assertTrue(tools.findFiles("REPORT", root.toString()).contains("report-2026.pdf"));
	}

	@Test
	void createReadAndEditRoundTrip() throws Exception {
		FileTools tools = tools("");
		Path file = root.resolve("todo.txt");

		assertTrue(tools.createFile(file.toString(), "buy milk\nbuy eggs").startsWith("Created"));
		assertTrue(tools.readTextFile(file.toString()).contains("buy eggs"));

		assertTrue(tools.editFile(file.toString(), "milk", "bread").startsWith("Edited"));
		assertEquals("buy bread\nbuy eggs", Files.readString(file));

		// "buy" now appears twice, so the edit must be refused rather than guessed.
		assertTrue(tools.editFile(file.toString(), "buy", "get").startsWith("ERROR"));
		assertTrue(tools.editFile(file.toString(), "tea", "x").startsWith("ERROR"));
	}

	@Test
	void editsAndAppendsWithTheFilesExistingLineEndings() throws Exception {
		Path file = Files.writeString(root.resolve("example.cpp"), "first\r\nsecond\r\nlast");
		FileTools tools = tools("");

		assertTrue(tools.editFile(file.toString(), "first\nsecond", "first\ninserted\nsecond").startsWith("Edited"));
		assertTrue(tools.appendToFile(file.toString(), "more\ncode\n").startsWith("Appended"));
		assertEquals("first\r\ninserted\r\nsecond\r\nlast\r\nmore\r\ncode\r\n", Files.readString(file));
	}

	@Test
	void wholeFileReplacementRequiresApprovalAndRejectsAStaleEdit() throws Exception {
		Path file = Files.writeString(root.resolve("example.cpp"), "old\n").toRealPath();
		assertTrue(tools("n\n").replaceFile(file.toString(), "fresh\n").startsWith("Cancelled"));
		assertEquals("old\n", Files.readString(file));
		ActionConfirmer confirmer = mock(ActionConfirmer.class);
		when(confirmer.confirm("Overwrite existing file " + file + "?")).thenAnswer(invocation -> {
			Files.writeString(file, "other editor\n");
			return true;
		});
		FileTools editing = new FileTools(new PathGuard(root.toString()), confirmer, "");
		assertTrue(editing.replaceFile(file.toString(), "fresh\n").contains("File changed"));
		assertEquals("other editor\n", Files.readString(file));
		assertTrue(tools("y\n").replaceFile(file.toString(), "fresh\n").startsWith("Overwrote"));
		assertEquals("fresh\n", Files.readString(file));
	}

	@Test
	void refusesPathsOutsideTheAllowedFolder() throws Exception {
		FileTools tools = tools("");

		assertTrue(tools.readTextFile("/etc/hosts").startsWith("ERROR"));
		assertTrue(tools.createFile(root.resolve("../escape.txt").toString(), "x").startsWith("ERROR"));
		assertFalse(Files.exists(root.getParent().resolve("escape.txt")));
	}

	@Test
	void refusesSymlinksThatPointOutsideTheAllowedFolder() throws Exception {
		Path outside = Files.createTempFile("outside", ".txt");
		try {
			Files.writeString(outside, "secret");
			Files.createSymbolicLink(root.resolve("link.txt"), outside);

			assertTrue(tools("").readTextFile(root.resolve("link.txt").toString()).startsWith("ERROR"));
		} finally {
			Files.deleteIfExists(outside);
		}
	}

	@Test
	void refusesProtectedFolders() {
		assertTrue(tools("").createFile(root.resolve(".ssh/id_test").toString(), "x").startsWith("ERROR"));
	}

	@Test
	void overwritingNeedsApproval() throws Exception {
		Path file = root.resolve("a.txt");
		Files.writeString(file, "old");

		assertTrue(tools("no\n").createFile(file.toString(), "new").startsWith("Cancelled"));
		assertEquals("old", Files.readString(file));
	}

	@Test
	void unavailableTrashLeavesTheFileInPlace() throws Exception {
		Path file = Files.writeString(root.resolve("old.txt"), "x");

		String result = tools("y\n").deleteFile(file.toString());

		assertTrue(result.contains("Trash directory is unavailable"), result);
		assertEquals("x", Files.readString(file));
	}

	@Test
	void disabledTrashRequiresExplicitPermanentDeletionApproval() throws Exception {
		Path file = Files.writeString(root.resolve("old.txt"), "x").toRealPath();
		ActionConfirmer confirmer = mock(ActionConfirmer.class);
		FileTools tools = new FileTools(new PathGuard(root.toString()), confirmer, "");
		String action = "Permanently delete " + file + "?";
		when(confirmer.confirm(action)).thenReturn(false, true);

		assertTrue(tools.deleteFile(file.toString()).startsWith("Cancelled"));
		assertTrue(Files.exists(file));
		assertTrue(tools.deleteFile(file.toString()).startsWith("Permanently deleted"));
		assertFalse(Files.exists(file));
	}

	@Test
	void deletingNeedsApprovalAndMovesFileToTrash() throws Exception {
		Path file = root.resolve("old.txt");
		Files.writeString(file, "x");
		Files.createDirectories(root.resolve(".Trash"));

		assertTrue(tools("n\n").deleteFile(file.toString()).startsWith("Cancelled"));
		assertTrue(Files.exists(file));

		assertTrue(tools("y\n").deleteFile(file.toString()).startsWith("Moved"));
		assertFalse(Files.exists(file));
		assertTrue(Files.exists(root.resolve(".Trash/old.txt")));
	}
}
