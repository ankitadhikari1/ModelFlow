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
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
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

	synchronized List<Turn> save(UUID id, List<Turn> turns, int inheritedTurns, int expectedSavedTurns)
			throws IOException {
		return save(id, turns, inheritedTurns, expectedSavedTurns, false);
	}

	synchronized List<Turn> save(UUID id, List<Turn> turns, int inheritedTurns, int expectedSavedTurns,
			boolean initialPrivateMode) throws IOException {
		return update(id, saved -> {
			if (saved == null) {
				return new Session(id, Instant.now().toEpochMilli(), turns, inheritedTurns, initialPrivateMode);
			}
			// Only turns already present when this window last loaded or saved can be shared.
			SharedHistory shared = mergePrivacy(saved.turns(), turns, expectedSavedTurns);
			if (saved.turns().size() != expectedSavedTurns || shared.count() != saved.turns().size()) {
				throw new ConflictException(shared.count(), shared.turns(), saved.privateMode());
			}
			return new Session(id, Instant.now().toEpochMilli(), shared.turns(), inheritedTurns, saved.privateMode());
		}).turns();
	}

	boolean privateMode(UUID id) throws IOException {
		requireAvailable(id);
		Session saved = readIfPresent(id);
		return saved != null && saved.privateMode();
	}

	synchronized void setPrivateMode(UUID id, boolean enabled) throws IOException {
		update(id, saved -> new Session(id, Instant.now().toEpochMilli(), saved == null ? List.of() : saved.turns(),
				saved == null ? 0 : saved.inheritedTurns(), enabled));
	}

	private Session readIfPresent(UUID id) throws IOException {
		try {
			return read(directory.resolve(id + ".json"));
		} catch (NoSuchFileException exception) {
			return null;
		}
	}

	private Session update(UUID id, SessionUpdate update) throws IOException {
		return withSessionLock(id, () -> {
			requireAvailable(id);
			Session session = update.apply(readIfPresent(id));
			Path temporary = Files.createTempFile(directory, id.toString(), ".tmp");
			try {
				json.writeValue(temporary.toFile(), session);
				Files.move(temporary, directory.resolve(id + ".json"), StandardCopyOption.ATOMIC_MOVE,
						StandardCopyOption.REPLACE_EXISTING);
			} finally {
				Files.deleteIfExists(temporary);
			}
			return session;
		});
	}

	synchronized void delete(UUID id) throws IOException {
		withSessionLock(id, () -> {
			requireAvailable(id);
			// Keep an empty marker so another process with this session in memory cannot save it again.
			Path marker = Files.createFile(deletedMarker(id));
			try {
				Files.deleteIfExists(directory.resolve(id + ".json"));
			} catch (IOException exception) {
				try {
					Files.deleteIfExists(marker);
				} catch (IOException rollback) {
					exception.addSuppressed(rollback);
				}
				throw exception;
			}
			return null;
		});
	}

	boolean isDeleted(UUID id) {
		return Files.exists(deletedMarker(id));
	}

	void requireAvailable(UUID id) {
		if (isDeleted(id)) {
			throw new IllegalArgumentException("This session was deleted.");
		}
	}

	private Path deletedMarker(UUID id) {
		return directory.resolve(id + ".deleted");
	}

	private <T> T withSessionLock(UUID id, SessionOperation<T> operation) throws IOException {
		Files.createDirectories(directory);
		try (FileChannel channel = FileChannel.open(directory.resolve(id + ".lock"),
				StandardOpenOption.CREATE, StandardOpenOption.WRITE);
				FileLock lock = channel.lock()) {
			return operation.run();
		} catch (OverlappingFileLockException exception) {
			throw new IOException("This session is being saved in another window.", exception);
		}
	}

	@FunctionalInterface
	private interface SessionOperation<T> {
		T run() throws IOException;
	}

	@FunctionalInterface
	private interface SessionUpdate {
		Session apply(Session saved) throws IOException;
	}

	List<Turn> syncPrivacy(UUID id, List<Turn> turns, int expectedSavedTurns) throws IOException {
		requireAvailable(id);
		if (expectedSavedTurns == 0) {
			return turns;
		}
		try {
			return mergePrivacy(read(directory.resolve(id + ".json")).turns(), turns, expectedSavedTurns).turns();
		} catch (NoSuchFileException exception) {
			return turns;
		}
	}

	private static SharedHistory mergePrivacy(List<Turn> saved, List<Turn> turns, int expectedSavedTurns) {
		int limit = Math.min(expectedSavedTurns, Math.min(saved.size(), turns.size()));
		int count = 0;
		List<Turn> merged = null;
		while (count < limit) {
			Turn current = turns.get(count);
			Turn stored = saved.get(count);
			if (!current.equals(stored) && !current.withPrivateContext().equals(stored.withPrivateContext())) {
				break;
			}
			if (stored.privateContext() && !current.privateContext()) {
				if (merged == null) {
					merged = new ArrayList<>(turns);
				}
				merged.set(count, stored);
			}
			count++;
		}
		return new SharedHistory(count, merged == null ? turns : List.copyOf(merged));
	}

	private record SharedHistory(int count, List<Turn> turns) {
	}

	public List<Summary> list() throws IOException {
		List<Summary> sessions = new ArrayList<>();
		for (Path file : sessionFiles()) {
			try {
				Session session = read(file);
				sessions.add(new Summary(session.id(), Instant.ofEpochMilli(session.updatedAtMillis()),
						firstMessage(session.turns())));
			} catch (IOException exception) {
				log.warn("Could not read session history file {}", file.getFileName());
			}
		}
		sessions.sort(Comparator.comparing(Summary::updatedAt).reversed().thenComparing(Summary::id));
		return sessions;
	}

	static String firstMessage(List<Turn> turns) {
		return turns.isEmpty() ? "" : turns.getFirst().user();
	}

	ArchivedUsage archivedUsage() throws IOException {
		List<ModelUsage> usage = new ArrayList<>();
		long requests = 0;
		long requestsWithoutUsage = 0;
		int sessions = 0;
		int unreadableSessions = 0;
		for (Path file : sessionFiles()) {
			try {
				Session session = read(file);
				if (session.turns().isEmpty()) {
					continue;
				}
				sessions++;
				// A fork stores its shared context for resume. Those requests belong to the original session.
				List<Turn> ownTurns = session.turns().subList(session.inheritedTurns(), session.turns().size());
				requests += ownTurns.size();
				for (Turn turn : ownTurns) {
					if (turn.usage().isEmpty()) {
						requestsWithoutUsage++;
					}
					usage.addAll(turn.usage());
				}
			} catch (IOException exception) {
				unreadableSessions++;
				log.warn("Could not read session history file {}", file.getFileName());
			}
		}
		return new ArchivedUsage(sessions, requests, requestsWithoutUsage, unreadableSessions, List.copyOf(usage));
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
						&& !Files.exists(path.resolveSibling(path.getFileName().toString().replace(".json", ".deleted")))
						&& Files.isRegularFile(path))) {
			List<Path> paths = new ArrayList<>();
			files.forEach(paths::add);
			return paths;
		} catch (NoSuchFileException exception) {
			return List.of();
		}
	}

	private Session read(Path path) throws IOException {
		try (var input = Files.newInputStream(path)) {
			Session session = json.readValue(input, Session.class);
			if (session == null || !path.getFileName().toString().equals(session.id() + ".json")) {
				throw new IOException("Invalid session file " + path.getFileName());
			}
			return session;
		}
	}

	static final class ConflictException extends IOException {
		private final int sharedTurns;
		private final List<Turn> turns;
		private final boolean privateMode;

		ConflictException(int sharedTurns, List<Turn> turns, boolean privateMode) {
			super("This session was updated in another window.");
			this.sharedTurns = sharedTurns;
			this.turns = turns;
			this.privateMode = privateMode;
		}

		int sharedTurns() {
			return sharedTurns;
		}

		List<Turn> turns() {
			return turns;
		}

		boolean privateMode() {
			return privateMode;
		}
	}

	record Session(UUID id, long updatedAtMillis, List<Turn> turns, int inheritedTurns, boolean privateMode) {
		Session {
			Objects.requireNonNull(id);
			turns = List.copyOf(turns);
			if (inheritedTurns < 0 || inheritedTurns > turns.size()) {
				throw new IllegalArgumentException("Invalid inherited turn count");
			}
		}
	}

	@JsonIgnoreProperties("cloudContextEligible")
	public record Turn(String user, String assistant, ModelType model, List<ModelUsage> usage,
			boolean privateContext, List<FileChange> fileChanges, GeneratedImage image) {

		public Turn(String user, String assistant, ModelType model) {
			this(user, assistant, model, List.of());
		}

		public Turn(String user, String assistant, ModelType model, List<ModelUsage> usage) {
			this(user, assistant, model, usage, false, List.of());
		}

		public Turn(String user, String assistant, ModelType model, List<ModelUsage> usage,
				boolean privateContext, List<FileChange> fileChanges) {
			this(user, assistant, model, usage, privateContext, fileChanges, null);
		}

		public Turn {
			Objects.requireNonNull(user);
			Objects.requireNonNull(assistant);
			if (image == null) {
				Objects.requireNonNull(model);
			}
			usage = usage == null ? List.of() : List.copyOf(usage);
			fileChanges = fileChanges == null ? List.of() : List.copyOf(fileChanges);
		}

		Turn withPrivateContext() {
			return privateContext ? this : new Turn(user, assistant, model, usage, true, fileChanges, image);
		}
	}

	public record GeneratedImage(String filename, String model) {
	}

	public record ArchivedUsage(int sessions, long requests, long requestsWithoutUsage, int unreadableSessions,
			List<ModelUsage> usage) {
	}

	public record Summary(UUID id, Instant updatedAt, String firstMessage) {
	}
}
