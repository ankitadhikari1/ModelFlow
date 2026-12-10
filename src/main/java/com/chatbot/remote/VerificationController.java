package com.chatbot.remote;

import java.util.Map;
import java.util.UUID;

import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.chatbot.tools.MavenVerification;

@RestController
@Profile("remote")
@RequestMapping("/api/verification")
class VerificationController {

	private final MavenVerification verification;

	VerificationController(MavenVerification verification) {
		this.verification = verification;
	}

	@GetMapping
	MavenVerification.Report report() {
		return verification.report();
	}

	@PostMapping
	@ResponseStatus(HttpStatus.ACCEPTED)
	Map<String, UUID> run() {
		try {
			return Map.of("id", verification.start().id());
		} catch (IllegalArgumentException exception) {
			throw new ResponseStatusException(HttpStatus.BAD_REQUEST, exception.getMessage(), exception);
		} catch (IllegalStateException exception) {
			throw new ResponseStatusException(HttpStatus.CONFLICT, exception.getMessage(), exception);
		}
	}
}
