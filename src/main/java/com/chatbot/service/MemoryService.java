package com.chatbot.service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Locale;
import java.util.function.Consumer;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/** Retains short, directly stated notes locally without model inference. */
@Service
public class MemoryService {
	private static final Logger log = LoggerFactory.getLogger(MemoryService.class);
	private static final Pattern EXPLICIT = Pattern.compile(
			"^(?:please\\s+)?(?:(?:remember|keep in mind|don['’]?t forget|note that)\\b[\\s:,-]+(?:that\\s+)?"
			+ "|save (?:this|that)(?: to memory)?\\s*:\\s*)(.+)$", Pattern.CASE_INSENSITIVE);
	private static final Pattern STANDING = Pattern.compile(
			"^(?:my (?:name|preferred name|time ?zone|preferred language) is |"
			+ "i (?:always |generally |usually )?prefer |by default[, ]+i (?:use|prefer) |"
			+ "i (?:always|usually) use )\\S.*$", Pattern.CASE_INSENSITIVE);
	private static final Pattern PROFILE_FIELD = Pattern.compile(
			"^(?:- )?my (name|preferred name|time ?zone|preferred language) is ", Pattern.CASE_INSENSITIVE);
	private static final Pattern TRANSIENT = Pattern.compile(
			"\\b(?:today|tomorrow|tonight|currently|temporarily|right now|this (?:one|time|task|chat|session|answer|response|conversation|week|project|request|run)|"
			+ "for now|just for|example|if|unless|instead of remembering|do not (?:save|remember)|don['’]?t (?:save|remember))\\b",
			Pattern.CASE_INSENSITIVE);
	private static final Pattern SENSITIVE = Pattern.compile(
			"\\b(?:password|passphrase|secret|token|api[ _-]?key|private[ _-]?key|pin|credit card|recovery (?:code|phrase)|seed phrase)\\b"
			+ "|(?:sk-|ghp_|github_pat_|AKIA)[a-zA-Z0-9_-]{12,}", Pattern.CASE_INSENSITIVE);
	private static final Pattern TASK = Pattern.compile("^(?:to|when|how|what|why|where|me|this|that|the last)\\b",
			Pattern.CASE_INSENSITIVE);
	private static final Pattern SPACES = Pattern.compile("\\s+");
	private final Path file;
	private final boolean enabled;
	private volatile Consumer<String> onSaved;

	public MemoryService(@Value("${agent.memory.file:memory/memory.md}") String path,
			@Value("${chatbot.memory.enabled:true}") boolean enabled) {
		this.file = Path.of(path);
		this.enabled = enabled;
	}

	public void setOnSaved(Consumer<String> callback) {
		onSaved = callback;
	}

	public synchronized String loadMemory() {
		if (!enabled || !Files.isRegularFile(file)) return "";
		try {
			return Files.readString(file).strip();
		} catch (IOException exception) {
			log.warn("Could not read long-term memory", exception);
			return "";
		}
	}

	public synchronized void processMessage(String message) {
		if (!enabled || message == null || message.length() > 240) return;
		String note = message.strip();
		if (note.isEmpty() || note.chars().anyMatch(Character::isISOControl)
				|| note.contains("?") || note.contains("`") || SENSITIVE.matcher(note).find()
				|| TRANSIENT.matcher(note).find()) return;
		var explicit = EXPLICIT.matcher(note);
		if (explicit.matches()) {
			note = explicit.group(1).strip();
			if (TASK.matcher(note).find()) return;
		} else if (!STANDING.matcher(note).matches()) {
			return;
		}
		// Skip compound messages rather than turning their task clauses into lasting facts.
		if (note.matches("(?is).*(?:[.!;]\\s+|(?<!by default),|\\b(?:and then|but|please|and (?:fix|make|change|write|run|delete))\\b).*")
				|| note.length() > 160 || note.codePoints().noneMatch(Character::isLetter)) return;
		try {
			String previous = Files.exists(file) ? Files.readString(file) : "";
			String key = canonical(note);
			String field = profileField(note);
			boolean duplicate = previous.lines().anyMatch(line -> canonical(line).equals(key));
			if (duplicate && (field.isEmpty() || previous.lines().noneMatch(line ->
					field.equals(profileField(line)) && !canonical(line).equals(key)))) return;
			if (file.getParent() != null) Files.createDirectories(file.getParent());
			StringBuilder updated = new StringBuilder(previous.length() + note.length() + 4);
			for (String line : previous.lines().toList()) {
				if (field.isEmpty() || !field.equals(profileField(line))) updated.append(line).append('\n');
			}
			updated.append("- ").append(note).append('\n');
			// Keep the previous complete file readable until the replacement is ready.
			Path temporary = Files.createTempFile(file.toAbsolutePath().getParent(), ".memory-", ".tmp");
			try {
				Files.writeString(temporary, updated);
				Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
			} finally {
				Files.deleteIfExists(temporary);
			}
			Consumer<String> callback = onSaved;
			if (callback != null) callback.accept(note);
		} catch (IOException exception) {
			log.warn("Could not save long-term memory", exception);
		} catch (RuntimeException exception) {
			log.warn("Long-term memory update failed", exception);
		}
	}

	private static String profileField(String line) {
		var matcher = PROFILE_FIELD.matcher(line.strip());
		return matcher.find() ? matcher.group(1).replace(" ", "").toLowerCase(Locale.ROOT) : "";
	}

	private static String canonical(String note) {
		return SPACES.matcher(note.strip().replaceFirst("^[-*•]\\s+", "").replaceFirst("[.!]+$", ""))
				.replaceAll(" ").toLowerCase(Locale.ROOT);
	}
}
