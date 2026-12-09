package com.chatbot.router;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.web.client.RestClient;

import com.chatbot.dto.ModelDecision;

class ModelRouterTest {

	@TempDir
	Path tempDir;

	@Test
	void resolvesBoundedAndConstrainedTasksBeforeConsultingClassifier() {
		var laya = new RecordingLayaClient(null);
		var router = new ModelRouter(laya, 0.45);
		assertEquals(ModelType.LOCAL, router.route("What is my name?", List.of(), ModelType.CLOUD_STRONG));
		assertEquals(ModelType.LOCAL, router.route("Define dependency injection", List.of(), ModelType.CLOUD_STRONG));
		assertEquals(ModelType.CLOUD_FAST, router.route("Summarize this report: " + "observation ".repeat(90)));
		assertEquals(ModelType.CLOUD_STRONG, router.route("Design a distributed rate limiter"));
		assertEquals(ModelType.CLOUD_STRONG, router.route("make a calculator application on my Desktop inside Project One"));
		assertEquals(0, laya.calls.get());
		router.route("how do hummingbirds fly?", List.of(), ModelType.CLOUD_STRONG);
		assertEquals(1, laya.calls.get());
	}

	@Test
	void fastPathsTrivialGreetingsToLocalWithoutCallingLaya() {
		RecordingLayaClient laya = new RecordingLayaClient(
				new ModelDecision("CLOUD", Map.of("LOCAL", 0.1, "CLOUD", 0.9), 0.9, "laya"));
		ModelRouter router = new ModelRouter(laya, 0.45);

		assertEquals(ModelType.LOCAL, router.route("hi"));
		assertEquals(ModelType.LOCAL, router.route("Thanks!"));
		assertEquals(ModelType.LOCAL, router.route("What time is it right now?"));
		assertEquals(ModelType.LOCAL, router.route("ok."));
		assertEquals(0, laya.calls.get());
	}

	@Test
	void fastPathsCodeStackTracesAndComplexIntentsToCloudStrongWithoutCallingLaya() {
		RecordingLayaClient laya = new RecordingLayaClient(
				new ModelDecision("LOCAL", Map.of("LOCAL", 0.9, "CLOUD", 0.1), 0.9, "laya"));
		ModelRouter router = new ModelRouter(laya, 0.45, 0.56);

		assertEquals(ModelType.CLOUD_STRONG, router.route("NullPointerException at com.chatbot.service.ChatService(ChatService.java:110)"));
		assertEquals(ModelType.CLOUD_STRONG, router.route("Please refactor ChatService to retry transient errors"));
		assertEquals(ModelType.CLOUD_STRONG, router.route("a".repeat(550)));
		assertEquals(ModelType.CLOUD_FAST, router.route("search the web for Spring Boot 4 release notes"));
		assertEquals(ModelType.CLOUD_FAST, router.route("whats the weather for today"));
		assertEquals(0, laya.calls.get());
	}

	@Test
	void fastPathsLargeHistoryToCloudStrongWithoutCallingLaya() {
		RecordingLayaClient laya = new RecordingLayaClient(
				new ModelDecision("LOCAL", Map.of("LOCAL", 0.9, "CLOUD", 0.1), 0.9, "laya"));
		ModelRouter router = new ModelRouter(laya, 0.45, 0.56);

		List<Message> largeHistory = List.of(
				new UserMessage("x".repeat(6500)),
				new AssistantMessage("y".repeat(6500)));

		assertEquals(ModelType.CLOUD_STRONG, router.route("what next?", largeHistory, ModelType.LOCAL));
		assertEquals(0, laya.calls.get());
	}

	@Test
	void keepsStickyCloudTierOnShortFollowUpButAllowsGreetingReset() {
		RecordingLayaClient laya = new RecordingLayaClient(
				new ModelDecision("LOCAL", Map.of("LOCAL", 0.8, "CLOUD", 0.2), 0.8, "laya"));
		ModelRouter router = new ModelRouter(laya, 0.45, 0.56);

		assertEquals(ModelType.CLOUD_FAST, router.route("why did that fail?", List.of(), ModelType.CLOUD_FAST));
		assertEquals(ModelType.CLOUD_STRONG, router.route("still failing, why?", List.of(), ModelType.CLOUD_STRONG));
		assertEquals(ModelType.LOCAL, router.route("thanks!", List.of(), ModelType.CLOUD_STRONG));
		assertEquals(0, laya.calls.get());
	}

	@Test
	void delegatesBorderlinePromptsWithRecentHistoryToLayaAndSplitsCloudTiers() {
		RecordingLayaClient fastLaya = new RecordingLayaClient(
				new ModelDecision("CLOUD", Map.of("LOCAL", 0.50, "CLOUD", 0.50), 0.5, "laya"));
		ModelRouter fastRouter = new ModelRouter(fastLaya, 0.45, 0.56);

		List<Message> history = List.of(
				new UserMessage("first"),
				new AssistantMessage("second"),
				new UserMessage("third"),
				new AssistantMessage("fourth"),
				new UserMessage("fifth"));

		ModelType result = fastRouter.route("compare Java records and classes", history, ModelType.LOCAL);

		assertEquals(ModelType.CLOUD_FAST, result);
		assertEquals(1, fastLaya.calls.get());
		assertEquals(4, fastLaya.lastHistory.size());
		assertEquals("assistant", fastLaya.lastHistory.get(0).get("role"));
		assertEquals("second", fastLaya.lastHistory.get(0).get("content"));

		RecordingLayaClient strongLaya = new RecordingLayaClient(
				new ModelDecision("CLOUD", Map.of("LOCAL", 0.35, "CLOUD", 0.65), 0.7, "laya"));
		ModelRouter strongRouter = new ModelRouter(strongLaya, 0.45, 0.56);
		assertEquals(ModelType.CLOUD_STRONG, strongRouter.route("explain trade-offs in this approach"));
	}

	@Test
	void fallsBackToPreviousModelWhenLayaFails() {
		RecordingLayaClient failingLaya = new RecordingLayaClient(null) {
			@Override
			public ModelDecision decide(String message, List<Map<String, String>> history) {
				throw new RuntimeException("Laya down");
			}
		};
		ModelRouter router = new ModelRouter(failingLaya, 0.45, 0.56);

		assertEquals(ModelType.LOCAL, router.route("tell me a joke", List.of(), null));
		assertEquals(ModelType.CLOUD_STRONG, router.route("tell me a joke", List.of(), ModelType.CLOUD_STRONG));
	}

	@Test
	void opensCloudCircuitAfterThresholdFailuresAndResetsOnSuccess() {
		RecordingLayaClient laya = new RecordingLayaClient(
				new ModelDecision("CLOUD", Map.of("LOCAL", 0.2, "CLOUD", 0.8), 0.8, "laya"));
		RouterProperties props = new RouterProperties();
		props.setCloudCircuitFailureThreshold(2);
		props.setCloudCircuitCooldownSeconds(60);
		ModelRouter router = new ModelRouter(laya, 0.41, 0.56, props);

		assertFalse(router.isCloudCircuitOpen());
		router.recordCloudFailure();
		assertFalse(router.isCloudCircuitOpen());
		router.recordCloudFailure();
		assertTrue(router.isCloudCircuitOpen());
		assertEquals(ModelType.LOCAL, router.route("refactor ChatService"));
		assertEquals(0, laya.calls.get());

		router.recordCloudSuccess();
		assertFalse(router.isCloudCircuitOpen());
		assertEquals(ModelType.CLOUD_STRONG, router.route("refactor ChatService"));
	}

	@Test
	void writesJsonlTelemetryWhenConfigured() throws Exception {
		Path telemetryPath = tempDir.resolve("routing.jsonl");
		RouterProperties props = new RouterProperties();
		props.setTelemetryFile(telemetryPath.toString());

		RecordingLayaClient laya = new RecordingLayaClient(
				new ModelDecision("CLOUD", Map.of("LOCAL", 0.50, "CLOUD", 0.50), 0.5, "laya"));
		ModelRouter router = new ModelRouter(laya, 0.41, 0.56, props);

		router.route("hi");
		router.route("compare Java records and classes");

		List<String> lines = Files.readAllLines(telemetryPath);
		assertEquals(2, lines.size());
		assertTrue(lines.get(0).contains("\"route\":\"LOCAL\"") && lines.get(0).contains("\"source\":\"pre-rule\""));
		assertTrue(lines.get(1).contains("\"route\":\"CLOUD_FAST\"") && lines.get(1).contains("\"source\":\"laya\""));
	}

	@Test
	void rejectsInvalidClassifierScoresWithoutCachingThem() {
		for (double invalid : new double[]{Double.NaN, Double.POSITIVE_INFINITY, -0.1, 1.1}) {
			var laya = new RecordingLayaClient(new ModelDecision("CLOUD", Map.of("CLOUD", invalid), 0.7, "laya"));
			var router = new ModelRouter(laya, 0.45);
			assertEquals(ModelType.CLOUD_STRONG, router.route("tell me a joke", List.of(), ModelType.CLOUD_STRONG));
			assertEquals(ModelType.LOCAL, router.route("tell me a joke"));
			assertEquals(2, laya.calls.get());
		}
	}

	@Test
	void cachesRepeatedLayaDecisions() {
		RecordingLayaClient laya = new RecordingLayaClient(
				new ModelDecision("CLOUD", Map.of("LOCAL", 0.50, "CLOUD", 0.50), 0.5, "laya"));
		ModelRouter router = new ModelRouter(laya, 0.41, 0.56);

		assertEquals(ModelType.CLOUD_FAST, router.route("compare Java records and classes"));
		assertEquals(ModelType.CLOUD_FAST, router.route("  Compare Java records and classes "));
		assertEquals(1, laya.calls.get());
	}

	private static class RecordingLayaClient extends LayaDecisionClient {

		final AtomicInteger calls = new AtomicInteger();
		List<Map<String, String>> lastHistory = List.of();
		private final ModelDecision decision;

		RecordingLayaClient(ModelDecision decision) {
			super(RestClient.builder(), "http://localhost:8001");
			this.decision = decision;
		}

		@Override
		public ModelDecision decide(String message, List<Map<String, String>> history) {
			calls.incrementAndGet();
			this.lastHistory = history;
			return decision;
		}
	}
}
