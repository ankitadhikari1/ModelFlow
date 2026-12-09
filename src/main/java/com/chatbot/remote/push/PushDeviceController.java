package com.chatbot.remote.push;

import java.io.IOException;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@Profile("remote")
@ConditionalOnProperty(prefix = "chatbot.remote.apns", name = "enabled", havingValue = "true")
@RequestMapping("/api/push")
class PushDeviceController {

	private final PushDevices devices;

	PushDeviceController(PushDevices devices) {
		this.devices = devices;
	}

	@PutMapping("/devices/{id}")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	void register(@PathVariable UUID id, @RequestBody Registration registration) throws IOException {
		try {
			devices.register(id, registration.token(), registration.encryptionKey());
		} catch (IllegalArgumentException exception) {
			throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid notification registration");
		}
	}

	@DeleteMapping("/devices/{id}")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	void remove(@PathVariable UUID id) throws IOException {
		devices.remove(id);
	}

	record Registration(String token, String encryptionKey) {
	}
}
