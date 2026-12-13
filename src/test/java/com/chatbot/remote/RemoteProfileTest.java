package com.chatbot.remote;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.springframework.ai.image.Image;
import org.springframework.ai.image.ImageGeneration;
import org.springframework.ai.image.ImagePrompt;
import org.springframework.ai.image.ImageResponse;
import org.springframework.ai.openai.OpenAiImageModel;
import org.springframework.ai.openai.OpenAiImageOptions;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import com.chatbot.service.ChatService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

@ActiveProfiles("remote")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
		"chatbot.cli.enabled=false",
		"chatbot.warmup.enabled=false",
		"spring.ai.openai.api-key=test-key",
		"chatbot.remote.token=remote-profile-test-token-00000000"
})
class RemoteProfileTest {

	@LocalServerPort
	int port;

	@Autowired
	ChatService chat;

	@MockitoBean
	OpenAiImageModel imageModel;

	@Test
	void imageCommandSavesAndServesAnAuthenticatedPng() throws Exception {
		String base64 = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVQIHWP4z8DwHwAFgAI/ScLbtAAAAABJRU5ErkJggg==";
		byte[] png = Base64.getDecoder().decode(base64);
		var finishImage = new CountDownLatch(1);
		when(imageModel.getOptions()).thenReturn(OpenAiImageOptions.builder().model("test-image-model").build());
		when(imageModel.call(any(ImagePrompt.class))).thenAnswer(request -> {
			assertTrue(finishImage.await(5, TimeUnit.SECONDS));
			return new ImageResponse(List.of(new ImageGeneration(new Image(null, base64))));
		});

		String root = "http://127.0.0.1:" + port;
		String token = "Bearer remote-profile-test-token-00000000";
		var sessionId = chat.createSession();
		URI session = URI.create(root + "/api/sessions/" + sessionId);
		var mapper = new ObjectMapper();
		try (HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()) {
			String body = mapper.writeValueAsString(java.util.Map.of("command", "/image A red pixel", "sessionId", sessionId));
			HttpRequest command = HttpRequest.newBuilder(URI.create(root + "/api/workspace/commands"))
					.header("Authorization", token).header("Content-Type", "application/json")
					.POST(HttpRequest.BodyPublishers.ofString(body)).build();
			var result = client.send(command, HttpResponse.BodyHandlers.ofString());
			assertEquals(200, result.statusCode());
			assertEquals("RUN", mapper.readTree(result.body()).path("action").asText());

			HttpRequest transcript = HttpRequest.newBuilder(session).header("Authorization", token).build();
			JsonNode run = mapper.readTree(client.send(transcript, HttpResponse.BodyHandlers.ofString()).body())
					.path("runs").get(0);
			assertEquals("A red pixel", run.path("message").asText());
			assertEquals("test-image-model", run.path("imageModel").asText());
			assertTrue(List.of("QUEUED", "RUNNING").contains(run.path("status").asText()));

			finishImage.countDown();
			JsonNode turns = mapper.readTree(client.send(transcript, HttpResponse.BodyHandlers.ofString()).body()).path("turns");
			for (int attempt = 0; turns.isEmpty() && attempt < 50; attempt++) {
				Thread.sleep(50);
				turns = mapper.readTree(client.send(transcript, HttpResponse.BodyHandlers.ofString()).body()).path("turns");
			}
			assertEquals(1, turns.size());
			JsonNode turn = turns.get(0);
			assertEquals("A red pixel", turn.path("user").asText());
			assertEquals("test-image-model", turn.path("image").path("model").asText());
			String name = turn.path("image").path("filename").asText();
			Path home = Path.of(System.getProperty("MODELFLOW_HOME",
					Path.of(System.getProperty("user.home"), ".modelflow").toString()));
			Path saved = home.resolve("generated_image").resolve(name);
			try {
				JsonNode persisted = mapper.readTree(home.resolve("history/sessions/" + sessionId + ".json").toFile());
				assertEquals(turn.path("image"), persisted.path("turns").get(0).path("image"));
				assertArrayEquals(png, Files.readAllBytes(saved));
				URI gallery = URI.create(root + "/api/images");
				var listed = client.send(HttpRequest.newBuilder(gallery).header("Authorization", token).build(),
						HttpResponse.BodyHandlers.ofString());
				assertEquals(200, listed.statusCode());
				assertTrue(listed.body().contains(name));

				URI image = URI.create(gallery + "/" + name);
				assertEquals(401, client.send(HttpRequest.newBuilder(image).build(),
						HttpResponse.BodyHandlers.discarding()).statusCode());
				var preview = client.send(HttpRequest.newBuilder(image).header("Authorization", token).build(),
						HttpResponse.BodyHandlers.ofByteArray());
				assertEquals(200, preview.statusCode());
				assertEquals("image/png", preview.headers().firstValue("Content-Type").orElseThrow());
				assertArrayEquals(png, preview.body());

				var download = client.send(HttpRequest.newBuilder(URI.create(image + "?download=true"))
						.header("Authorization", token).build(), HttpResponse.BodyHandlers.ofByteArray());
				assertEquals(200, download.statusCode());
				assertTrue(download.headers().firstValue("Content-Disposition").orElseThrow().startsWith("attachment"));
				assertArrayEquals(png, download.body());
			} finally {
				Files.deleteIfExists(saved);
			}
		} finally {
			finishImage.countDown();
			chat.deleteSession(sessionId);
		}
	}

	@Test
	void offlinePageFilesLoadWithoutSigningIn() throws Exception {
		try (HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()) {
			for (String path : List.of("/sw.js", "/offline.html", "/offline.css", "/offline.js")) {
				HttpResponse<String> response = client.send(
						HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET().build(),
						HttpResponse.BodyHandlers.ofString());
				assertEquals(200, response.statusCode(), path);
			}
			HttpResponse<String> worker = client.send(
					HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/sw.js")).GET().build(),
					HttpResponse.BodyHandlers.ofString());
			assertTrue(worker.headers().firstValue("Content-Type").orElse("").contains("javascript"));
			assertTrue(worker.body().contains("modelflow-offline"));
		}
	}

	@Test
	void remoteProfileStartsAnAuthenticatedLoopbackServer() throws Exception {
		URI approvals = URI.create("http://127.0.0.1:" + port + "/api/approvals");
		try (HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()) {
			HttpRequest anonymous = HttpRequest.newBuilder(approvals).timeout(Duration.ofSeconds(5)).build();
			assertEquals(401, client.send(anonymous, HttpResponse.BodyHandlers.discarding()).statusCode());

			HttpRequest authenticated = HttpRequest.newBuilder(approvals).timeout(Duration.ofSeconds(5))
					.header("Authorization", "Bearer remote-profile-test-token-00000000").build();
			HttpResponse<String> response = client.send(authenticated, HttpResponse.BodyHandlers.ofString());
			assertEquals(200, response.statusCode());
			assertEquals("[]", response.body());
		}
	}

	@Test
	void companionPairsWithAnHttpOnlyCookieAndRequiresAHeaderForWrites() throws Exception {
		String root = "http://127.0.0.1:" + port;
		URI pairing = URI.create(root + "/api/auth/session");
		URI sessions = URI.create(root + "/api/sessions");
		try (HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()) {
			HttpResponse<String> shell = client.send(HttpRequest.newBuilder(URI.create(root)).build(),
					HttpResponse.BodyHandlers.ofString());
			assertEquals(200, shell.statusCode());
			assertTrue(shell.body().contains("Connect to ModelFlow"));
			String parserPath = "/vendor/markdown-it-15.0.3.min.js";
			assertTrue(shell.body().contains("src=\"" + parserPath + "\""));
			HttpResponse<Void> parser = client.send(HttpRequest.newBuilder(URI.create(root + parserPath)).build(),
					HttpResponse.BodyHandlers.discarding());
			assertEquals(200, parser.statusCode());
			assertTrue(parser.headers().firstValue("Content-Type").orElseThrow().contains("javascript"));
			HttpResponse<Void> illustration = client.send(HttpRequest.newBuilder(URI.create(root + "/chat-welcome.webp")).build(),
					HttpResponse.BodyHandlers.discarding());
			assertEquals(200, illustration.statusCode());
			assertEquals("image/webp", illustration.headers().firstValue("Content-Type").orElseThrow());
			HttpRequest pair = HttpRequest.newBuilder(pairing)
					.header("Authorization", "Bearer remote-profile-test-token-00000000")
					.POST(HttpRequest.BodyPublishers.noBody()).build();
			HttpResponse<Void> paired = client.send(pair, HttpResponse.BodyHandlers.discarding());
			assertEquals(204, paired.statusCode());
			String cookie = paired.headers().firstValue("Set-Cookie").orElseThrow();
			assertTrue(cookie.contains("HttpOnly") && cookie.contains("SameSite=Strict"));
			String sessionCookie = cookie.split(";", 2)[0];

			assertEquals(204, client.send(HttpRequest.newBuilder(pairing).header("Cookie", sessionCookie).build(),
					HttpResponse.BodyHandlers.discarding()).statusCode());
			assertEquals(403, client.send(HttpRequest.newBuilder(sessions).header("Cookie", sessionCookie)
					.POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.discarding()).statusCode());
			assertEquals(204, client.send(HttpRequest.newBuilder(pairing).header("Cookie", sessionCookie)
					.header("X-ModelFlow-Client", "web").DELETE().build(), HttpResponse.BodyHandlers.discarding()).statusCode());
			assertEquals(401, client.send(HttpRequest.newBuilder(pairing).header("Cookie", sessionCookie).build(),
					HttpResponse.BodyHandlers.discarding()).statusCode());
		}
	}

	@Test
	void sendsASecondEventWhenTheTerminalStartsAnotherChat() throws Exception {
		URI uri = URI.create("http://127.0.0.1:" + port + "/api/workspace/events");
		try (HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()) {
			assertEquals(401, client.send(HttpRequest.newBuilder(uri).build(), HttpResponse.BodyHandlers.discarding())
					.statusCode());
			HttpRequest request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(5))
					.header("Authorization", "Bearer remote-profile-test-token-00000000")
					.header("Accept", "text/event-stream").build();
			var response = client.sendAsync(request, HttpResponse.BodyHandlers.ofLines()).get(5, TimeUnit.SECONDS);
			assertEquals(200, response.statusCode());
			try (Stream<String> lines = response.body()) {
				var events = lines.filter(line -> line.startsWith("data:")).map(line -> line.substring(5).stripLeading())
						.iterator();
				assertEquals("changed", CompletableFuture.supplyAsync(events::next).get(5, TimeUnit.SECONDS));
				chat.clearHistory();
				assertEquals("changed", CompletableFuture.supplyAsync(events::next).get(5, TimeUnit.SECONDS));
			}
		}
	}
}
