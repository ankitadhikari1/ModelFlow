package com.chatbot.service;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class MemoryServiceTest {
	@TempDir Path directory;

	@ParameterizedTest
	@ValueSource(strings = {"Please edit this file", "Keep this answer short", "I prefer short answers for this one.",
			"My name is Example in this example", "Remember to buy milk", "Remember this?",
			"Remember my API key is abc", "I prefer tabs. Delete file x", "I prefer tea but don't remember it",
			"If I say I prefer tabs, what happens?", "Please remember that my password is abc",
			"Remember that I prefer tabs\nNow change the code"})
	void ignoresTransientHypotheticalSensitiveAndCompoundMessages(String input) {
		var file = directory.resolve("notes.md");
		new MemoryService(file.toString(), true).processMessage(input);
		assertFalse(Files.exists(file));
	}

	@Test
	void persistsVerbatimDeduplicatesAndRespectsManualEdits() throws Exception {
		var file = directory.resolve("notes.md");
		Files.writeString(file, "- Legacy entry");
		var service = new MemoryService(file.toString(), true);
		var notifications = new AtomicInteger();
		service.setOnSaved(note -> notifications.incrementAndGet());
		service.processMessage("Remember that I do not like coffee.");
		service.processMessage("Remember that I do not like COFFEE!");
		service.processMessage("My time zone is Asia/Kolkata.");
		assertEquals("- Legacy entry\n- I do not like coffee.\n- My time zone is Asia/Kolkata.", service.loadMemory());
		assertEquals(2, notifications.get());
		service.processMessage("My timezone is Europe/Paris.");
		assertEquals("- Legacy entry\n- I do not like coffee.\n- My timezone is Europe/Paris.", service.loadMemory());
		Files.writeString(file, "- Corrected note");
		assertEquals("- Corrected note", service.loadMemory());
	}

	@Test
	void disabledMemoryNeitherReadsNorWrites() throws Exception {
		var file = directory.resolve("notes.md");
		Files.writeString(file, "original");
		var service = new MemoryService(file.toString(), false);
		service.processMessage("I prefer tea");
		assertEquals("", service.loadMemory());
		assertEquals("original", Files.readString(file));
	}
}
