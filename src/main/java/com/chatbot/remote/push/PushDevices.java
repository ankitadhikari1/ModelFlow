package com.chatbot.remote.push;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.databind.ObjectMapper;

@Component
@Profile("remote")
@ConditionalOnProperty(prefix = "chatbot.remote.apns", name = "enabled", havingValue = "true")
class PushDevices {

	private static final int LIMIT = 32;
	private final ObjectMapper json = new ObjectMapper();
	private final Path file;
	private LinkedHashMap<UUID, Device> devices = new LinkedHashMap<>();

	PushDevices(@Value("${chatbot.remote.apns.devices-file}") String location) throws IOException {
		file = Path.of(location).toAbsolutePath();
		if (Files.exists(file)) {
			for (Device device : json.readValue(file.toFile(), Device[].class)) {
				devices.put(device.id(), device);
			}
		}
	}

	synchronized List<Device> list() {
		return List.copyOf(devices.values());
	}

	synchronized void register(UUID id, String token, String encryptionKey) throws IOException {
		if (token == null || !token.matches("[a-fA-F0-9]{32,512}") || token.length() % 2 != 0
				|| encryptionKey == null || encryptionKey.length() != 44
				|| Base64.getDecoder().decode(encryptionKey).length != 32) {
			throw new IllegalArgumentException("A device token and 256-bit notification key are required");
		}
		String normalized = token.toLowerCase(Locale.ROOT);
		LinkedHashMap<UUID, Device> updated = new LinkedHashMap<>(devices);
		updated.values().removeIf(device -> device.token().equals(normalized) || device.id().equals(id));
		if (updated.size() >= LIMIT) {
			updated.pollFirstEntry();
		}
		updated.put(id, new Device(id, normalized, encryptionKey, Instant.now().toEpochMilli()));
		save(updated);
	}

	synchronized void remove(UUID id) throws IOException {
		if (devices.containsKey(id)) {
			LinkedHashMap<UUID, Device> updated = new LinkedHashMap<>(devices);
			updated.remove(id);
			save(updated);
		}
	}

	synchronized void removeIfCurrent(Device device) throws IOException {
		if (device.equals(devices.get(device.id()))) {
			remove(device.id());
		}
	}

	private void save(LinkedHashMap<UUID, Device> updated) throws IOException {
		Files.createDirectories(file.getParent());
		Path temporary = Files.createTempFile(file.getParent(), "push-devices-", ".tmp");
		try {
			json.writeValue(temporary.toFile(), new ArrayList<>(updated.values()));
			Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
			devices = updated;
		} finally {
			Files.deleteIfExists(temporary);
		}
	}

	record Device(UUID id, String token, String encryptionKey, long registeredAtMillis) {
	}
}
