package com.chatbot.remote.push;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.interfaces.ECPrivateKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;

import com.fasterxml.jackson.databind.ObjectMapper;

final class ApnsCredentials {

	private static final Base64.Encoder BASE64_URL = Base64.getUrlEncoder().withoutPadding();
	private static final Duration REFRESH_AFTER = Duration.ofMinutes(45);
	private final ObjectMapper json = new ObjectMapper();
	private final String teamId;
	private final String keyId;
	private final PrivateKey key;
	private Instant issuedAt = Instant.EPOCH;
	private String cached;

	ApnsCredentials(String teamId, String keyId, Path file) throws IOException, GeneralSecurityException {
		if (!teamId.matches("[A-Z0-9]{10}") || !keyId.matches("[A-Z0-9]{10}")) {
			throw new IllegalArgumentException("Set the Apple APNs team ID and key ID");
		}
		String pem = Files.readString(file).strip();
		String start = "-----BEGIN PRIVATE KEY-----";
		String end = "-----END PRIVATE KEY-----";
		if (!pem.startsWith(start) || !pem.endsWith(end)) {
			throw new IllegalArgumentException("Use the APNs .p8 private key from Apple");
		}
		String encoded = pem.substring(start.length(), pem.length() - end.length()).replaceAll("\\s+", "");
		PrivateKey loaded = KeyFactory.getInstance("EC")
				.generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(encoded)));
		if (!(loaded instanceof ECPrivateKey ecKey) || ecKey.getParams().getCurve().getField().getFieldSize() != 256) {
			throw new IllegalArgumentException("The APNs key must be an EC P-256 key");
		}
		this.teamId = teamId;
		this.keyId = keyId;
		this.key = loaded;
	}

	synchronized String token(Instant now) throws IOException, GeneralSecurityException {
		if (cached != null && !now.isBefore(issuedAt) && now.isBefore(issuedAt.plus(REFRESH_AFTER))) {
			return cached;
		}
		String header = BASE64_URL.encodeToString(json.writeValueAsBytes(Map.of("alg", "ES256", "kid", keyId)));
		String claims = BASE64_URL.encodeToString(json.writeValueAsBytes(Map.of("iss", teamId, "iat", now.getEpochSecond())));
		String input = header + "." + claims;
		Signature signature = Signature.getInstance("SHA256withECDSAinP1363Format");
		signature.initSign(key);
		signature.update(input.getBytes(StandardCharsets.US_ASCII));
		cached = input + "." + BASE64_URL.encodeToString(signature.sign());
		issuedAt = now;
		return cached;
	}
}
