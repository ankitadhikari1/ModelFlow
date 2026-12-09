package com.chatbot.remote;

import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import jakarta.servlet.http.HttpServletRequest;

@RestController
@Profile("remote")
@RequestMapping("/api/auth/session")
class CompanionSessionController {

	private final CompanionSessions sessions;

	CompanionSessionController(CompanionSessions sessions) {
		this.sessions = sessions;
	}

	@GetMapping
	@ResponseStatus(HttpStatus.NO_CONTENT)
	void session() {
	}

	@PostMapping
	ResponseEntity<Void> pair(HttpServletRequest request) {
		if (!Boolean.TRUE.equals(request.getAttribute(RemoteAccessFilter.BEARER_VERIFIED))) {
			throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
		}
		return ResponseEntity.noContent().header(HttpHeaders.SET_COOKIE, sessions.pair(request).toString()).build();
	}

	@DeleteMapping
	ResponseEntity<Void> unpair(HttpServletRequest request) {
		return ResponseEntity.noContent().header(HttpHeaders.SET_COOKIE, sessions.unpair(request).toString()).build();
	}
}
