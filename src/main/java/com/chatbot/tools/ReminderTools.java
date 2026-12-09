package com.chatbot.tools;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public final class ReminderTools {

	private static final Logger log = LoggerFactory.getLogger(ReminderTools.class);
	private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(
			Thread.ofPlatform().daemon().name("modelflow-reminders").factory());
	private final InteractionTools interaction;
	private final ActionConfirmer confirmer;
	private final Path directory;

	public ReminderTools(InteractionTools interaction, ActionConfirmer confirmer,
			@Value("${chatbot.reminders.directory:history/reminders}") String directory) {
		this.interaction = interaction;
		this.confirmer = confirmer;
		this.directory = Path.of(directory).toAbsolutePath().normalize();
	}

	@PostConstruct
	void restoreReminders() {
		if (Files.notExists(directory)) {
			return;
		}
		try (var files = Files.newDirectoryStream(directory, "*.reminder")) {
			for (Path path : files) {
				try {
					String[] record = Files.readString(path).split("\n", 2);
					enqueue(path, Instant.parse(record[0]), record[1]);
				} catch (IOException | RuntimeException exception) {
					log.warn("Could not restore reminder {}", path.getFileName());
				}
			}
		} catch (IOException exception) {
			log.warn("Could not read reminders in {}", directory, exception);
		}
	}

	@Tool(description = "Schedule a one-time task reminder after approval. Delivers a host notification at the "
			+ "requested time, or when ModelFlow next starts if it was offline.")
	public String scheduleTask(
			@ToolParam(description = "When to notify, as an ISO-8601 date and time with UTC offset, e.g. 2026-12-11T09:00:00+05:30") String when,
			@ToolParam(description = "Reminder or task description, up to 1,000 characters") String message) {
		try {
			OffsetDateTime date = OffsetDateTime.parse(when);
			Instant due = date.toInstant();
			if (!InteractionTools.validMessage(message) || !due.isAfter(Instant.now())) {
				return "ERROR: give a future time with UTC offset and a reminder of up to 1,000 characters.";
			}
			if (!confirmer.confirm("Schedule reminder for " + date + ": " + message)) {
				return "Cancelled by the user. The reminder was not scheduled.";
			}
			Files.createDirectories(directory);
			String id = UUID.randomUUID().toString();
			Path record = directory.resolve(id + ".reminder");
			Path temporary = Files.createTempFile(directory, ".reminder-", ".tmp");
			try {
				Files.writeString(temporary, due + "\n" + message);
				Files.move(temporary, record, StandardCopyOption.ATOMIC_MOVE);
			} finally {
				Files.deleteIfExists(temporary);
			}
			enqueue(record, due, message);
			return "Scheduled reminder " + id + " for " + date + ".";
		} catch (Exception exception) {
			return ToolText.error(exception);
		}
	}

	private void enqueue(Path path, Instant due, String message) {
		long delay = Math.max(0, Duration.between(Instant.now(), due).toMillis());
		scheduler.schedule(() -> {
			try {
				if (Files.exists(path)) {
					String result = interaction.deliverNotification(message);
					if (!result.startsWith("ERROR:")) {
						Files.deleteIfExists(path);
					}
				}
			} catch (IOException | RuntimeException exception) {
				log.warn("Could not complete reminder {}", path.getFileName(), exception);
			}
		}, delay, TimeUnit.MILLISECONDS);
	}

	@PreDestroy
	void stop() {
		scheduler.shutdownNow();
	}
}
