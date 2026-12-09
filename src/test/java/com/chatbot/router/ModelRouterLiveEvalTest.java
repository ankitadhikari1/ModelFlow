package com.chatbot.router;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

/**
 * Combined end-to-end routing evaluation against a live local Laya service
 * (pre-router + Laya + stickiness). Skips automatically when Laya is not running.
 */
@Tag("integration")
class ModelRouterLiveEvalTest {

	private record Case(String prompt, ModelType expected) {}

	private static final List<Case> CASES = List.of(
			new Case("hi", ModelType.LOCAL),
			new Case("thanks!", ModelType.LOCAL),
			new Case("what time is it right now?", ModelType.LOCAL),
			new Case("define dependency injection in one paragraph", ModelType.LOCAL),
			new Case("search the web for the latest Spring Boot 4 release notes", ModelType.CLOUD_FAST),
			new Case("write a Python script that parses a CSV and groups rows by date", ModelType.CLOUD_FAST),
			new Case("compare Java records vs Lombok @Value with pros and cons", ModelType.CLOUD_FAST),
			new Case("debug why my Spring Boot WebFlux stream hangs when Ollama times out", ModelType.CLOUD_STRONG),
			new Case("design a distributed rate limiter for a multi-region API gateway", ModelType.CLOUD_STRONG),
			new Case("refactor ChatService to support streaming tool calls and retry on 429s", ModelType.CLOUD_STRONG));

	@Test
	void evaluatesCombinedPreRouterAndLiveLayaAccuracy() {
		assumeTrue(isLayaUp(), "Laya service not running on http://localhost:8001");

		LayaDecisionClient client = new LayaDecisionClient(RestClient.builder(), "http://localhost:8001");
		ModelRouter router = new ModelRouter(client, 0.41, 0.56, new RouterProperties());

		int exact = 0;
		for (Case c : CASES) {
			ModelType actual = router.route(c.prompt());
			if (actual == c.expected()) {
				exact++;
			}
		}

		double accuracy = (double) exact / CASES.size();
		assertTrue(accuracy >= 0.80, "Expected >= 80% combined accuracy, got " + exact + "/" + CASES.size());
	}

	private static boolean isLayaUp() {
		try {
			HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build();
			HttpRequest req = HttpRequest.newBuilder(URI.create("http://localhost:8001/health"))
					.timeout(Duration.ofSeconds(1))
					.GET()
					.build();
			return http.send(req, HttpResponse.BodyHandlers.ofString()).statusCode() == 200;
		} catch (Exception e) {
			return false;
		}
	}
}
