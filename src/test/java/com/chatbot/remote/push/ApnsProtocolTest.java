package com.chatbot.remote.push;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.chatbot.service.ApprovalService;
import com.chatbot.service.ApprovalService.Approval;
import com.chatbot.service.ApprovalService.ApprovalRequested;
import com.fasterxml.jackson.databind.ObjectMapper;

class ApnsProtocolTest {

	private static final ObjectMapper JSON = new ObjectMapper();
	private static final byte[] AES_KEY = new byte[32];
	private static final String ENCODED_AES_KEY = Base64.getEncoder().encodeToString(AES_KEY);

	@TempDir
	Path directory;

	@Test
	void keepsActionDetailsEncryptedAndAuthenticatesTheApprovalId() throws Exception {
		UUID id = UUID.randomUUID();
		Approval approval = new Approval(id, UUID.randomUUID(), UUID.randomUUID(), "Overwrite /tmp/private.txt?",
				Instant.parse("2026-12-10T00:00:00Z"));
		byte[] payload = ApprovalNotification.payload(approval, ENCODED_AES_KEY);
		assertFalse(new String(payload, StandardCharsets.UTF_8).contains("private.txt"));
		var body = JSON.readTree(payload);
		assertEquals(id.toString(), body.path("approvalId").asText());
		assertEquals(1, body.path("aps").path("mutable-content").asInt());
		assertEquals(ApprovalNotification.REVIEW_CATEGORY, body.path("aps").path("category").asText());
		byte[] combined = Base64.getDecoder().decode(body.path("sealedAction").asText());
		assertEquals(approval.action(), decrypt(combined, id));
		assertThrows(AEADBadTagException.class, () -> decrypt(combined, UUID.randomUUID()));
		assertNotEquals(body.path("sealedAction").asText(),
				JSON.readTree(ApprovalNotification.payload(approval, ENCODED_AES_KEY)).path("sealedAction").asText());
	}

	@Test
	void usesReviewOnlyForActionsThatNeedMoreSpaceOrContainFormattingControls() throws Exception {
		for (String action : new String[] {"Run command " + "a".repeat(200), "Run command\nWith another line",
				"Delete \u202ehidden.txt"}) {
			Approval approval = new Approval(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), action, Instant.now());
			var body = JSON.readTree(ApprovalNotification.payload(approval, ENCODED_AES_KEY));
			assertFalse(body.has("sealedAction"));
			assertFalse(body.path("aps").has("mutable-content"));
			assertEquals(ApprovalNotification.REVIEW_CATEGORY, body.path("aps").path("category").asText());
		}
	}

	@Test
	void sendsPendingApprovalWithAlertHeadersAndOriginalDeadline() throws Exception {
		UUID id = UUID.randomUUID();
		Instant expiry = Instant.now().plusSeconds(120);
		Approval approval = new Approval(id, UUID.randomUUID(), UUID.randomUUID(), "Overwrite /tmp/disposable.txt?", expiry);
		ApprovalService service = mock(ApprovalService.class);
		when(service.isPending(id)).thenReturn(true);
		PushDevices devices = new PushDevices(directory.resolve("devices.json").toString());
		String deviceToken = "cd".repeat(32);
		devices.register(UUID.randomUUID(), deviceToken, ENCODED_AES_KEY);

		HttpClient client = mock(HttpClient.class);
		var sent = new CompletableFuture<HttpRequest>();
		HttpResponse<?> response = mock(HttpResponse.class);
		when(response.statusCode()).thenReturn(200);
		when(client.sendAsync(any(HttpRequest.class), any())).thenAnswer(call -> {
			sent.complete(call.getArgument(0));
			return CompletableFuture.completedFuture(response);
		});
		var generator = KeyPairGenerator.getInstance("EC");
		generator.initialize(new ECGenParameterSpec("secp256r1"));
		ApnsCredentials credentials = new ApnsCredentials("TEAM123456", "KEY1234567",
				writeKey(generator.generateKeyPair().getPrivate().getEncoded()));
		var notifier = new ApnsApprovalNotifier(service, devices, credentials, "com.example.modelflow", "sandbox", client);
		notifier.approvalRequested(new ApprovalRequested(approval));

		HttpRequest request = sent.get(5, TimeUnit.SECONDS);
		assertEquals("https://api.sandbox.push.apple.com/3/device/" + deviceToken, request.uri().toString());
		assertEquals("POST", request.method());
		assertEquals("alert", request.headers().firstValue("apns-push-type").orElseThrow());
		assertEquals("com.example.modelflow", request.headers().firstValue("apns-topic").orElseThrow());
		assertEquals(expiry.getEpochSecond(), request.headers().firstValueAsLong("apns-expiration").orElseThrow());
		assertEquals(id.toString(), request.headers().firstValue("apns-collapse-id").orElseThrow());
		assertTrue(request.headers().firstValue("authorization").orElseThrow().startsWith("bearer "));
	}

	@Test
	void signsAndRefreshesApnsProviderTokens() throws Exception {
		var generator = KeyPairGenerator.getInstance("EC");
		generator.initialize(new ECGenParameterSpec("secp256r1"));
		var pair = generator.generateKeyPair();
		Path key = writeKey(pair.getPrivate().getEncoded());
		var credentials = new ApnsCredentials("TEAM123456", "KEY1234567", key);
		Instant now = Instant.parse("2026-12-09T12:00:00Z");
		String jwt = credentials.token(now);
		String[] parts = jwt.split("\\.");
		var decoder = Base64.getUrlDecoder();
		assertEquals("KEY1234567", JSON.readTree(decoder.decode(parts[0])).path("kid").asText());
		assertEquals("TEAM123456", JSON.readTree(decoder.decode(parts[1])).path("iss").asText());
		assertEquals(now.getEpochSecond(), JSON.readTree(decoder.decode(parts[1])).path("iat").asLong());
		Signature verifier = Signature.getInstance("SHA256withECDSAinP1363Format");
		verifier.initVerify(pair.getPublic());
		verifier.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
		assertTrue(verifier.verify(decoder.decode(parts[2])));
		assertEquals(jwt, credentials.token(now.plusSeconds(60)));
		assertNotEquals(jwt, credentials.token(now.plusSeconds(2700)));
	}

	private Path writeKey(byte[] pkcs8) throws Exception {
		return Files.writeString(directory.resolve("AuthKey.p8"), "-----BEGIN PRIVATE KEY-----\n"
				+ Base64.getEncoder().encodeToString(pkcs8) + "\n-----END PRIVATE KEY-----\n");
	}

	private static String decrypt(byte[] combined, UUID id) throws Exception {
		Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
		cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(AES_KEY, "AES"),
				new GCMParameterSpec(128, Arrays.copyOf(combined, 12)));
		cipher.updateAAD(id.toString().getBytes(StandardCharsets.UTF_8));
		return new String(cipher.doFinal(combined, 12, combined.length - 12), StandardCharsets.UTF_8);
	}
}
