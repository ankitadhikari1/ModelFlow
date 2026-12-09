package com.chatbot.service;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import com.chatbot.router.ModelType;
import com.fasterxml.jackson.databind.ObjectMapper;

@Service
public class SessionHistory {

	private static final Logger log = LoggerFactory.getLogger(SessionHistory.class);
	private static final Pattern SESSION_FILENAME = Pattern.compile(
			"[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}\\.json");
	private final ObjectMapper json = new ObjectMapper();
	private final Path directory;

	public SessionHistory(@Value("${chatbot.history.directory:history/sessions}") String directory) {
		this.directory = Path.of(directory);
	}

	synchronized void save(UUID id, List<Turn> turns) throws IOException {
		Files.createDirectories(directory);
		Path target = directory.resolve(id + ".json");
		try (FileChannel channel = FileChannel.open(directory.resolve(id + ".lock"),
				StandardOpenOption.CREATE, StandardOpenOption.WRITE);
				FileLock lock = channel.lock()) {
			if (Files.exists(target)) {
				List<Turn> saved = read(target).turns();
				if (saved.size() > turns.size() || !saved.equals(turns.subList(0, saved.size()))) {
					throw new IOException("This session was updated in another window. Resume it to reload history.");
				}
			}

			Path temporary = Files.createTempFile(directory, id.toString(), ".tmp");
			try {
				json.writeValue(temporary.toFile(), new Session(id, Instant.now().toEpochMilli(), turns));
				Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
			} finally {
				Files.deleteIfExists(temporary);
			}
		} catch (OverlappingFileLockException exception) {
			throw new IOException("This session is being saved in another window.", exception);
		}
	}

	public List<Summary> list() throws IOException {
		List<Summary> sessions = new ArrayList<>();
		for (Path file : sessionFiles()) {
			try {
				Session session = read(file);
				sessions.add(new Summary(session.id(), Instant.ofEpochMilli(session.updatedAtMillis()),
						session.turns().getFirst().user()));
			} catch (IOException exception) {
				log.warn("Could not read session history file {}", file.getFileName());
			}
		}
		sessions.sort(Comparator.comparing(Summary::updatedAt).reversed().thenComparing(Summary::id));
		return sessions;
	}

	Session load(String idPrefix) throws IOException {
		String prefix = idPrefix.toLowerCase(Locale.ROOT);
		if (!prefix.matches("[0-9a-f-]{8,36}")) {
			throw new IllegalArgumentException("Use a session ID from /history.");
		}
		List<Path> matches = sessionFiles().stream()
				.filter(file -> file.getFileName().toString().startsWith(prefix))
				.toList();
		if (matches.isEmpty()) {
			throw new IllegalArgumentException("Session not found. Use /history to list saved sessions.");
		}
		if (matches.size() > 1) {
			throw new IllegalArgumentException("That ID matches several sessions. Use the full ID from /history.");
		}
		return read(matches.getFirst());
	}

	private List<Path> sessionFiles() throws IOException {
		try (var files = Files.newDirectoryStream(directory, path ->
				SESSION_FILENAME.matcher(path.getFileName().toString()).matches()
						&& Files.isRegularFile(path))) {
			List<Path> paths = new ArrayList<>();
			files.forEach(paths::add);
			return paths;
		} catch (NoSuchFileException exception) {
			return List.of();
		}
	}

	private Session read(Path path) throws IOException {
		Session session = json.readValue(path.toFile(), Session.class);
		if (session == null || !path.getFileName().toString().equals(session.id() + ".json")
				|| session.turns().isEmpty()) {
			throw new IOException("Invalid session file " + path.getFileName());
		}
		return session;
	}

	record Session(UUID id, long updatedAtMillis, List<Turn> turns) {
		Session {
			Objects.requireNonNull(id);
			turns = List.copyOf(turns);
		}
	}

	public record Turn(String user, String assistant, ModelType model, List<ModelUsage> usage) {
		public Turn(String user, String assistant, ModelType model) {
			this(user, assistant, model, List.of());
		}
		public Turn {
			Objects.requireNonNull(user);
			Objects.requireNonNull(assistant);
			Objects.requireNonNull(model);
			usage = usage == null ? List.of() : List.copyOf(usage);
		}
	}

	public record Summary(UUID id, Instant updatedAt, String firstMessage) {
	}
}
