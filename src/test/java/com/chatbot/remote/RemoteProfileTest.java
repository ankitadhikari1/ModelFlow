package com.chatbot.remote;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;

import com.chatbot.service.ChatService;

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
