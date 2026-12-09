package com.chatbot.remote.push;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.security.spec.ECGenParameterSpec;
import java.time.Duration;
import java.util.Base64;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@ActiveProfiles("remote")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
		"chatbot.cli.enabled=false",
		"chatbot.warmup.enabled=false",
		"spring.ai.openai.api-key=test-key",
		"chatbot.remote.token=test-token-for-device-registration",
		"chatbot.remote.apns.enabled=true",
		"chatbot.remote.apns.team-id=TEAM123456",
		"chatbot.remote.apns.key-id=KEY1234567",
		"chatbot.remote.apns.topic=com.example.modelflow.tests"
})
class PushDeviceRegistrationTest {

	@TempDir
	static Path directory;

	@LocalServerPort
	int port;

	@Autowired
	PushDevices devices;

	@DynamicPropertySource
	static void apnsFiles(DynamicPropertyRegistry registry) throws Exception {
		var generator = KeyPairGenerator.getInstance("EC");
		generator.initialize(new ECGenParameterSpec("secp256r1"));
		var key = generator.generateKeyPair().getPrivate().getEncoded();
		Path keyFile = Files.writeString(directory.resolve("TestKey.p8"), "-----BEGIN PRIVATE KEY-----\n"
				+ Base64.getEncoder().encodeToString(key) + "\n-----END PRIVATE KEY-----\n");
		registry.add("chatbot.remote.apns.key-file", keyFile::toString);
		registry.add("chatbot.remote.apns.devices-file", () -> directory.resolve("devices.json").toString());
	}

	@Test
	void protectsRegistrationAndPersistsChangesWithoutDuplicatingDeviceTokens() throws Exception {
		UUID old = UUID.randomUUID();
		UUID current = UUID.randomUUID();
		String body = "{\"token\":\"" + "ab".repeat(32) + "\",\"encryptionKey\":\""
				+ Base64.getEncoder().encodeToString(new byte[32]) + "\"}";
		try (HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()) {
			assertEquals(401, status(client, request(old).PUT(HttpRequest.BodyPublishers.ofString(body)).build()));
			assertEquals(400, status(client, authorize(request(old)).PUT(HttpRequest.BodyPublishers.ofString("{}")).build()));
			assertEquals(204, status(client, authorize(request(old)).PUT(HttpRequest.BodyPublishers.ofString(body)).build()));
			PushDevices.Device earlier = devices.list().getFirst();
			assertEquals(204, status(client, authorize(request(current)).PUT(HttpRequest.BodyPublishers.ofString(body)).build()));
			assertEquals(1, devices.list().size());
			assertNotEquals(earlier, devices.list().getFirst());
			devices.removeIfCurrent(earlier);
			assertEquals(current, new PushDevices(directory.resolve("devices.json").toString()).list().getFirst().id());
			assertEquals(204, status(client, authorize(request(current)).DELETE().build()));
			assertTrue(devices.list().isEmpty());
		}
	}

	private HttpRequest.Builder request(UUID id) {
		return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/push/devices/" + id))
				.timeout(Duration.ofSeconds(5)).header("Content-Type", "application/json");
	}

	private static HttpRequest.Builder authorize(HttpRequest.Builder builder) {
		return builder.header("Authorization", "Bearer test-token-for-device-registration");
	}

	private static int status(HttpClient client, HttpRequest request) throws Exception {
		return client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
	}
}
