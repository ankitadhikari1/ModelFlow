package com.chatbot.remote;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;

import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Component;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;

@Component
@Profile("remote")
class CompanionSessions {

	private static final String COOKIE_NAME = "modelflow_session";
	private static final Duration LIFETIME = Duration.ofDays(30);
	private static final int MAX_SESSIONS = 32;

	private final SecureRandom random = new SecureRandom();
	private final LinkedHashMap<String, Instant> sessions = new LinkedHashMap<>();

	synchronized ResponseCookie pair(HttpServletRequest request) {
		sessions.remove(cookieId(request));
		Instant now = Instant.now();
		sessions.values().removeIf(expiry -> !expiry.isAfter(now));
		if (sessions.size() >= MAX_SESSIONS) {
			sessions.pollFirstEntry();
		}
		byte[] entropy = new byte[32];
		random.nextBytes(entropy);
		String id = Base64.getUrlEncoder().withoutPadding().encodeToString(entropy);
		sessions.put(id, now.plus(LIFETIME));
		return cookie(request, id, LIFETIME);
	}

	synchronized boolean isPaired(HttpServletRequest request) {
		String id = cookieId(request);
		Instant expiry = sessions.get(id);
		if (expiry == null) {
			return false;
		}
		if (!expiry.isAfter(Instant.now())) {
			sessions.remove(id);
			return false;
		}
		return true;
	}

	synchronized ResponseCookie unpair(HttpServletRequest request) {
		sessions.remove(cookieId(request));
		return cookie(request, "", Duration.ZERO);
	}

	private static ResponseCookie cookie(HttpServletRequest request, String value, Duration lifetime) {
		String host = request.getServerName();
		boolean localHost = "127.0.0.1".equals(host) || "localhost".equalsIgnoreCase(host);
		return ResponseCookie.from(COOKIE_NAME, value).httpOnly(true).sameSite("Strict").path("/")
				.secure(request.isSecure() || !localHost).maxAge(lifetime).build();
	}

	private static String cookieId(HttpServletRequest request) {
		Cookie[] cookies = request.getCookies();
		if (cookies != null) {
			for (Cookie cookie : cookies) {
				if (COOKIE_NAME.equals(cookie.getName())) {
					return cookie.getValue();
				}
			}
		}
		return null;
	}
}
