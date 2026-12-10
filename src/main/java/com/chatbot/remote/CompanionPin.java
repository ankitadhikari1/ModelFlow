package com.chatbot.remote;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Locale;
import java.util.Optional;

import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
@Profile("remote")
public class CompanionPin {

	private static final int CODE_COUNT = 10_000;
	private static final int MAX_ATTEMPTS = 5;
	private final SecureRandom random = new SecureRandom();
	private int pin = random.nextInt(CODE_COUNT);
	private int attemptsRemaining = MAX_ATTEMPTS;
	private boolean redeemed;

	public synchronized Optional<String> availableCode() {
		return redeemed || attemptsRemaining == 0 ? Optional.empty() : Optional.of(formattedCode());
	}

	public synchronized String refresh() {
		pin = (pin + 1 + random.nextInt(CODE_COUNT - 1)) % CODE_COUNT;
		attemptsRemaining = MAX_ATTEMPTS;
		redeemed = false;
		return formattedCode();
	}

	private String formattedCode() {
		return String.format(Locale.ROOT, "%04d", pin);
	}

	synchronized void redeem(String code) {
		if (attemptsRemaining == 0) {
			throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS);
		}
		if (redeemed) {
			throw new ResponseStatusException(HttpStatus.GONE);
		}
		if (code == null || !code.matches("[0-9]{4}")
				|| !MessageDigest.isEqual(formattedCode().getBytes(StandardCharsets.US_ASCII),
						code.getBytes(StandardCharsets.US_ASCII))) {
			attemptsRemaining--;
			throw new ResponseStatusException(attemptsRemaining == 0
					? HttpStatus.TOO_MANY_REQUESTS : HttpStatus.UNAUTHORIZED);
		}
		redeemed = true;
	}
}
