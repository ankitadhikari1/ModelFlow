package com.chatbot.tools;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.timeout;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.OffsetDateTime;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ReminderToolsTest {

	@TempDir
	Path directory;

	@Test
	void storesApprovedRemindersAndRestoresAnOverdueReminder() throws Exception {
		var confirmer = mock(ActionConfirmer.class);
		when(confirmer.confirm(anyString())).thenReturn(false, true);
		var interaction = mock(InteractionTools.class);
		when(interaction.deliverNotification(anyString())).thenReturn("Delivered");
		String when = OffsetDateTime.now().plusHours(1).toString();
		var first = new ReminderTools(interaction, confirmer, directory.toString());
		try {
			assertTrue(first.scheduleTask(when, "Review notes").startsWith("Cancelled"));
			assertTrue(first.scheduleTask(when, "Review notes").startsWith("Scheduled reminder"));
		} finally {
			first.stop();
		}
		Path saved;
		try (var records = Files.list(directory)) {
			saved = records.findFirst().orElseThrow();
		}
		assertTrue(Files.readString(saved).endsWith("\nReview notes"));
		Files.writeString(saved, Instant.now().minusSeconds(1) + "\nReview notes");
		var restarted = new ReminderTools(interaction, confirmer, directory.toString());
		try {
			restarted.restoreReminders();
			verify(interaction, timeout(2000)).deliverNotification("Review notes");
		} finally {
			restarted.stop();
		}
	}
}
