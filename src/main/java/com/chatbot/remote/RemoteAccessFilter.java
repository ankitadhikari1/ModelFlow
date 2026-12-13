package com.chatbot.remote;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Set;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

@Component
@Profile("remote")
@Order(Ordered.HIGHEST_PRECEDENCE)
public class RemoteAccessFilter extends OncePerRequestFilter {

	static final String BEARER_VERIFIED = RemoteAccessFilter.class.getName() + ".bearerVerified";
	static final String SESSION_PATH = "/api/auth/session";
	static final String PIN_PATH = "/pin";
	private static final String BEARER = "Bearer ";
	private static final Set<String> PUBLIC_ASSETS = Set.of("/", "/index.html", "/companion.css",
			"/companion.js", "/vendor/markdown-it-15.0.3.min.js", "/manifest.webmanifest",
			"/icon-192.png", "/icon-512.png", "/chat-welcome.webp",
			// Offline page kept by the browser's service worker, shown when this computer is unreachable.
			"/sw.js", "/offline.html", "/offline.css", "/offline.js");
	private final byte[] token;
	private final CompanionSessions sessions;

	public RemoteAccessFilter(@Value("${chatbot.remote.token:}") String token, CompanionSessions sessions) {
		if (!token.isEmpty() && !token.matches("[A-Za-z0-9_-]{32,}")) {
			throw new IllegalArgumentException("Set MODELFLOW_REMOTE_TOKEN to a random token of at least 32 characters");
		}
		this.token = token.getBytes(StandardCharsets.US_ASCII);
		this.sessions = sessions;
	}

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
			throws ServletException, IOException {
		response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
		response.setHeader("X-Content-Type-Options", "nosniff");
		response.setHeader("Referrer-Policy", "no-referrer");
		response.setHeader("Content-Security-Policy", "default-src 'self'; object-src 'none'; base-uri 'none'; "
				+ "frame-ancestors 'none'; form-action 'self'");

		String path = request.getRequestURI().substring(request.getContextPath().length());
		boolean read = "GET".equals(request.getMethod()) || "HEAD".equals(request.getMethod());
		if (read && PUBLIC_ASSETS.contains(path)) {
			chain.doFilter(request, response);
			return;
		}

		boolean webClient = "web".equals(request.getHeader("X-ModelFlow-Client"));
		boolean post = "POST".equals(request.getMethod());
		if (post && (SESSION_PATH + PIN_PATH).equals(path)) {
			if (webClient) {
				chain.doFilter(request, response);
			} else {
				response.setStatus(HttpServletResponse.SC_FORBIDDEN);
			}
			return;
		}

		String authorization = request.getHeader(HttpHeaders.AUTHORIZATION);
		boolean bearerVerified = hasValidToken(authorization);
		boolean pairing = post && SESSION_PATH.equals(path);
		boolean paired = !pairing && authorization == null && sessions.isPaired(request);
		if (!bearerVerified && !paired) {
			response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer realm=\"ModelFlow\"");
			response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
			return;
		}
		if (paired && !read && !webClient) {
			response.setStatus(HttpServletResponse.SC_FORBIDDEN);
			return;
		}
		if (bearerVerified) {
			request.setAttribute(BEARER_VERIFIED, true);
		}
		chain.doFilter(request, response);
	}

	private boolean hasValidToken(String authorization) {
		return token.length > 0 && authorization != null && authorization.regionMatches(true, 0, BEARER, 0, BEARER.length())
				&& MessageDigest.isEqual(token, authorization.substring(BEARER.length()).getBytes(StandardCharsets.UTF_8));
	}
}
