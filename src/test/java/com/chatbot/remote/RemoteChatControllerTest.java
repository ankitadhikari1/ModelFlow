package com.chatbot.remote;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.part.ReasoningPart;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.ollama.api.OllamaChatOptions;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import com.chatbot.cli.ConsoleInput;
import com.chatbot.router.ModelRouter;
import com.chatbot.router.ModelType;
import com.chatbot.service.ApprovalService;
import com.chatbot.service.ChatService;
import com.chatbot.service.MemoryService;
import com.chatbot.service.SessionHistory;
import com.chatbot.tools.ActionConfirmer;
import com.chatbot.tools.DateTimeTools;
import com.chatbot.tools.FileTools;
import com.chatbot.tools.PathGuard;
import com.chatbot.tools.SystemTools;
import com.chatbot.tools.ToolCatalog;
import com.chatbot.tools.WebSearchTools;
import com.chatbot.voice.SpeechToText;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

class RemoteChatControllerTest {

	private static final String TOKEN = "test-token-with-more-than-32-characters";
	private static final ObjectMapper JSON = new ObjectMapper();

	@TempDir
	Path directory;

	@Test
	void slashCommandsUseTheTerminalCatalogAndUpdateTheSharedWorkspace() throws Exception {
		Harness harness = harness(Duration.ofSeconds(10));
		String previous = harness.chat.activeSessionId().toString();
		completed(harness.http, send(harness.http, previous, "Keep this chat"));
		harness.http.perform(get("/api/workspace/commands")).andExpect(status().isUnauthorized());
		harness.http.perform(auth(get("/api/workspace/commands")))
				.andExpect(jsonPath("$[0].name").value("/help"))
				.andExpect(jsonPath("$[7].name").value("/team"))
				.andExpect(jsonPath("$[7].takesArgument").value(true));
		command(harness, previous, "  /FAST ")
				.andExpect(jsonPath("$.action").value("MESSAGE"));
		assertEquals(ModelType.CLOUD_FAST, harness.chat.getForcedModel());
		command(harness, previous, "/auto");
		assertNull(harness.chat.getForcedModel());
		command(harness, previous, "/unknown some words").andExpect(jsonPath("$.action").value("ERROR"));
		command(harness, previous, "/browser-connect refresh").andExpect(jsonPath("$.action").value("ERROR"));
		command(harness, previous, "/local extra").andExpect(jsonPath("$.action").value("ERROR"));
		command(harness, previous, "/usage all").andExpect(jsonPath("$.action").value("USAGE_ALL"));
		command(harness, previous, "/history").andExpect(jsonPath("$.sessions[0].id").value(previous));
		command(harness, previous, "/listen").andExpect(jsonPath("$.action").value("LISTEN"));
		command(harness, previous, "/speak").andExpect(jsonPath("$.action").value("SPEAK"));
		command(harness, previous, "/quit").andExpect(jsonPath("$.action").value("EXIT"));
		String next = body(command(harness, previous, "/new").andExpect(jsonPath("$.action").value("SESSION"))
				.andReturn()).path("sessionId").asText();
		assertFalse(previous.equals(next));
		assertEquals(next, harness.chat.activeSessionId().toString());
		assertTrue(harness.chat.sessionTurns().isEmpty());
		command(harness, next, "/resume " + previous.substring(0, 8))
				.andExpect(jsonPath("$.sessionId").value(previous));
		assertEquals(List.of("Keep this chat"), harness.chat.sessionTurns().stream().map(SessionHistory.Turn::user).toList());
	}

	@Test
	void teamCommandQueuesTheTaskAndRunsTheSamePlannerAsTheTerminal() throws Exception {
		Harness harness = harness(Duration.ofSeconds(10));
		String session = harness.chat.activeSessionId().toString();
		command(harness, session, "/team").andExpect(jsonPath("$.action").value("ERROR"));
		command(harness, session, "/team Review both sections").andExpect(jsonPath("$.action").value("RUN"));
		JsonNode snapshot = awaitRunText(harness.http, "reply", "OK");
		completed(harness.http, snapshot.path("id").asText());
		assertEquals(2, harness.teamWorkers.get());
		assertEquals("Review both sections", harness.chat.sessionTurns().getFirst().user());
	}

	@Test
	void deletingFromTheBrowserKeepsOtherChatsAndClearsTheActiveTranscriptAndRuns() throws Exception {
		Harness harness = harness(Duration.ofSeconds(10));
		String session = harness.chat.activeSessionId().toString();
		String run = send(harness.http, session, "Delete this topic");
		completed(harness.http, run);
		String kept = newSession(harness.http);
		command(harness, session, "/delete").andExpect(jsonPath("$.action").value("DELETE"))
				.andExpect(jsonPath("$.sessionId").value(session));
		harness.http.perform(delete("/api/sessions/{id}", session)).andExpect(status().isUnauthorized());
		harness.http.perform(auth(get("/api/sessions/{id}", session))).andExpect(status().isOk());
		harness.http.perform(auth(delete("/api/sessions/{id}", session))).andExpect(status().isNoContent());
		harness.http.perform(auth(get("/api/workspace"))).andExpect(jsonPath("$.turns").isEmpty());
		assertFalse(session.equals(harness.chat.activeSessionId().toString()));
		harness.http.perform(auth(get("/api/sessions"))).andExpect(jsonPath("$.length()").value(1))
				.andExpect(jsonPath("$[0].id").value(kept));
		harness.http.perform(auth(get("/api/sessions/{id}", session))).andExpect(status().isNotFound());
		harness.http.perform(auth(get("/api/runs/{id}", run))).andExpect(status().isNotFound());
	}

	@Test
	void deletingAChatWithARunningRequestReturnsConflict() throws Exception {
		Harness harness = harness(Duration.ofSeconds(10));
		String session = harness.chat.activeSessionId().toString();
		String run = send(harness.http, session, "Slow stream");
		awaitRunText(harness.http, "reply", "Partial reply");
		try {
			harness.http.perform(auth(delete("/api/sessions/{id}", session))).andExpect(status().isConflict());
			harness.http.perform(auth(get("/api/sessions/{id}", session))).andExpect(status().isOk());
		} finally {
			harness.http.perform(auth(post("/api/runs/{id}/cancel", run))).andExpect(status().isNoContent());
		}
	}

	@Test
	void browserPrivacySavesExclusionsForCompletedAndOneOffExchanges() throws Exception {
		Harness harness = harness(Duration.ofSeconds(10));
		String session = harness.chat.activeSessionId().toString();
		command(harness, session, "/privacy").andExpect(jsonPath("$.action").value("ERROR"));
		harness.chat.chat("Completed topic", route -> {}, thought -> {}, text -> {});
		command(harness, session, "/privacy").andExpect(jsonPath("$.action").value("MESSAGE"));
		command(harness, session, "/privacy One-off topic").andExpect(jsonPath("$.action").value("RUN"));
		JsonNode run = awaitRunText(harness.http, "message", "One-off topic");
		completed(harness.http, run.path("id").asText());
		harness.http.perform(auth(get("/api/sessions/{id}", session)))
				.andExpect(jsonPath("$.turns[0].user").value("Completed topic"))
				.andExpect(jsonPath("$.turns[0].privateContext").value(true))
				.andExpect(jsonPath("$.turns[1].user").value("One-off topic"))
				.andExpect(jsonPath("$.turns[1].privateContext").value(true));
	}

	@Test
	void browserPrivateModeAppliesWhenMessagesEnterTheQueue() throws Exception {
		Harness harness = harness(Duration.ofSeconds(10));
		String session = harness.chat.activeSessionId().toString();
		String running = send(harness.http, session, "Slow stream");
		awaitRunText(harness.http, "reply", "Partial reply");
		command(harness, session, "/private").andExpect(jsonPath("$.action").value("MESSAGE"));
		String privateRun = send(harness.http, session, "Queued private topic");
		command(harness, session, "/public").andExpect(jsonPath("$.action").value("MESSAGE"));
		String sharedRun = send(harness.http, session, "Queued shared topic");
		harness.http.perform(auth(post("/api/runs/{id}/cancel", running))).andExpect(status().isNoContent());
		completed(harness.http, privateRun);
		completed(harness.http, sharedRun);
		harness.http.perform(auth(get("/api/sessions/{id}", session)))
				.andExpect(jsonPath("$.turns[0].user").value("Queued private topic"))
				.andExpect(jsonPath("$.turns[0].privateContext").value(true))
				.andExpect(jsonPath("$.turns[1].user").value("Queued shared topic"))
				.andExpect(jsonPath("$.turns[1].privateContext").value(false));
	}

	@Test
	void browserVoiceAcceptsAuthenticatedAudioForTheSameTranscriptionService() throws Exception {
		Harness harness = harness(Duration.ofSeconds(10));
		byte[] audio = {1, 2, 3};
		when(harness.speech.transcribe(any(Resource.class))).thenAnswer(invocation -> {
			Resource input = invocation.getArgument(0);
			assertEquals("recording.webm", input.getFilename());
			assertEquals(audio.length, input.contentLength());
			return "A spoken message";
		});
		harness.http.perform(post("/api/workspace/voice").contentType("audio/webm").content(audio))
				.andExpect(status().isUnauthorized());
		harness.http.perform(auth(post("/api/workspace/voice")).contentType("audio/webm;codecs=opus").content(audio))
				.andExpect(status().isOk()).andExpect(jsonPath("$.text").value("A spoken message"));
		harness.http.perform(auth(post("/api/workspace/voice")).contentType("audio/mp4"))
				.andExpect(status().isBadRequest());
	}

	@Test
	void rejectsUnauthenticatedRequestsAndKeepsSessionsSeparate() throws Exception {
		Harness harness = harness(Duration.ofSeconds(10));
		harness.http.perform(get("/api/sessions")).andExpect(status().isUnauthorized());
		harness.http.perform(get("/api/usage")).andExpect(status().isUnauthorized());
		harness.http.perform(post("/api/sessions").header(HttpHeaders.AUTHORIZATION, "Bearer wrong"))
				.andExpect(status().isUnauthorized());
		String first = newSession(harness.http);
		String second = newSession(harness.http);
		assertEquals(2, new SessionHistory(directory.resolve("sessions").toString()).list().size());

		completed(harness.http, send(harness.http, first, "First topic"));
		completed(harness.http, send(harness.http, second, "Second topic"));
		harness.chat.resumeSession(first);
		harness.chat.chat("From terminal", model -> {}, text -> {}, text -> {});
		harness.http.perform(auth(get("/api/sessions/{id}", first)))
				.andExpect(jsonPath("$.turns[0].user").value("First topic"))
				.andExpect(jsonPath("$.turns[1].user").value("From terminal"));
		harness.http.perform(auth(get("/api/sessions/{id}", second)))
				.andExpect(jsonPath("$.turns.length()").value(1))
				.andExpect(jsonPath("$.turns[0].user").value("Second topic"));
	}

	@Test
	void streamsThinkingAndTheSelectedModelBeforeTheAnswerAndKeepsThinkingOutOfHistory() throws Exception {
		Harness harness = harness(Duration.ofSeconds(10));
		String session = harness.chat.activeSessionId().toString();
		harness.chat.setForcedModel(ModelType.LOCAL);
		harness.http.perform(auth(get("/api/workspace")))
				.andExpect(jsonPath("$.model").value("LOCAL"))
				.andExpect(jsonPath("$.models.LOCAL").value("configured-local"))
				.andExpect(jsonPath("$.models.CLOUD_FAST").value("configured-fast"))
				.andExpect(jsonPath("$.models.CLOUD_STRONG").value("configured-strong"))
				.andExpect(jsonPath("$.localThinking").value(false));
		String run = body(harness.http.perform(auth(post("/api/sessions/{id}/messages", session))
				.contentType(MediaType.APPLICATION_JSON).content("{\"message\":\"Thinking stream\",\"localThinking\":true}"))
				.andExpect(status().isAccepted()).andReturn()).path("id").asText();
		try {
			JsonNode running = awaitRunText(harness.http, "thinking", "Thinking from the model");
			assertEquals("RUNNING", running.path("status").asText());
			assertEquals("LOCAL", running.path("model").asText());
			assertTrue(running.path("reply").isNull());
		} finally {
			harness.finishThinking.complete(null);
		}
		completed(harness.http, run);
		harness.http.perform(auth(get("/api/workspace")))
				.andExpect(jsonPath("$.turns[0].assistant").value("The final answer"))
				.andExpect(jsonPath("$.turns[0].thinking").doesNotExist())
				.andExpect(jsonPath("$.turns[0].usage[0].model").value("provider-local"))
				.andExpect(jsonPath("$.runs[0].thinking").value("Thinking from the model"));
		harness.http.perform(auth(get("/api/usage").param("session", session)))
				.andExpect(jsonPath("$.requests").value(1))
				.andExpect(jsonPath("$.totals.inputTokens").value(12))
				.andExpect(jsonPath("$.totals.outputTokens").value(8))
				.andExpect(jsonPath("$.totals.totalTokens").value(20))
				.andExpect(jsonPath("$.models[0].model").value("provider-local"))
				.andExpect(jsonPath("$.models[0].tier").value("LOCAL"));
	}

	@Test
	void usageHandlesEmptyChatsAndReportsMissingCountsAcrossSavedChats() throws Exception {
		Harness harness = harness(Duration.ofSeconds(10));
		String empty = harness.chat.activeSessionId().toString();
		harness.http.perform(auth(get("/api/usage").param("session", empty)))
				.andExpect(status().isOk()).andExpect(jsonPath("$.requests").value(0));
		harness.http.perform(auth(get("/api/usage").param("session", UUID.randomUUID().toString())))
				.andExpect(status().isNotFound());

		String saved = newSession(harness.http);
		completed(harness.http, send(harness.http, saved, "No usage reported by the provider"));
		UUID legacy = UUID.randomUUID();
		Path archive = directory.resolve("sessions");
		Files.writeString(archive.resolve(legacy + ".json"), JSON.writeValueAsString(Map.of(
				"id", legacy, "updatedAtMillis", 0,
				"turns", List.of(Map.of("user", "Old question", "assistant", "Old answer", "model", "LOCAL")))));
		Files.writeString(archive.resolve(UUID.randomUUID() + ".json"), "{");
		harness.http.perform(auth(get("/api/usage")))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.sessions").value(2))
				.andExpect(jsonPath("$.requests").value(2))
				.andExpect(jsonPath("$.requestsWithoutUsage").value(1))
				.andExpect(jsonPath("$.unreadableSessions").value(1))
				.andExpect(jsonPath("$.totals.streams").value(1))
				.andExpect(jsonPath("$.totals.streamsWithoutCounts").value(1));
	}

	@Test
	void synchronizesSelectionAndMessagesInBothDirections() throws Exception {
		Harness harness = harness(Duration.ofSeconds(10));
		String id = body(harness.http.perform(auth(post("/api/workspace/session")))
				.andExpect(status().isCreated()).andReturn()).path("id").asText();
		assertEquals(id, harness.chat.activeSessionId().toString());
		harness.chat.chat("From terminal", model -> {}, text -> {}, text -> {});
		harness.http.perform(auth(get("/api/workspace")))
				.andExpect(jsonPath("$.id").value(id))
				.andExpect(jsonPath("$.turns[0].user").value("From terminal"));
		harness.http.perform(auth(get("/api/workspace").param("knownSession", id).param("knownTurns", "1")))
				.andExpect(jsonPath("$.turns").doesNotExist());

		harness.chat.clearHistory();
		harness.http.perform(auth(get("/api/workspace")))
				.andExpect(jsonPath("$.id").value(harness.chat.activeSessionId().toString()))
				.andExpect(jsonPath("$.turns").isEmpty());
		harness.http.perform(auth(put("/api/workspace/session/{id}", id))).andExpect(status().isNoContent());
		completed(harness.http, send(harness.http, id, "From browser"));
		assertEquals(List.of("From terminal", "From browser"),
				harness.chat.sessionTurns().stream().map(SessionHistory.Turn::user).toList());
	}

	@Test
	void selectsASharedRoutingModelAndStopsABrowserStream() throws Exception {
		Harness harness = harness(Duration.ofSeconds(10));
		String session = harness.chat.activeSessionId().toString();
		harness.http.perform(put("/api/workspace/model").contentType(MediaType.APPLICATION_JSON)
				.content("{\"model\":\"LOCAL\"}")).andExpect(status().isUnauthorized());
		harness.http.perform(auth(put("/api/workspace/model")).contentType(MediaType.APPLICATION_JSON)
				.content("{\"model\":\"CLOUD_STRONG\"}")).andExpect(status().isNoContent());
		assertEquals(ModelType.CLOUD_STRONG, harness.chat.getForcedModel());
		harness.http.perform(auth(get("/api/workspace"))).andExpect(jsonPath("$.model").value("CLOUD_STRONG"));
		harness.http.perform(auth(put("/api/workspace/model")).contentType(MediaType.APPLICATION_JSON)
				.content("{\"model\":\"LOCAL\"}")).andExpect(status().isNoContent());

		String run = send(harness.http, session, "Slow stream");
		JsonNode running = awaitRunText(harness.http, "reply", "Partial reply");
		assertEquals("LOCAL", running.path("model").asText());
		assertEquals(run, running.path("id").asText());

		harness.http.perform(auth(put("/api/workspace/model")).contentType(MediaType.APPLICATION_JSON)
				.content("{\"model\":null}")).andExpect(status().isNoContent());
		assertNull(harness.chat.getForcedModel());
		harness.http.perform(auth(post("/api/runs/{id}/cancel", run))).andExpect(status().isNoContent());
		JsonNode stopped = awaitRunText(harness.http, "status", "CANCELLED");
		assertEquals(run, stopped.path("id").asText());
		assertEquals("Partial reply", stopped.path("reply").asText());
		assertTrue(harness.chat.sessionTurns().isEmpty());
	}

	@Test
	void sharesPartialRepliesAndStopsTheSameRunFromTheBrowser() throws Exception {
		Harness harness = harness(Duration.ofSeconds(10));
		UUID id = harness.chat.activeSessionId();
		var terminal = CompletableFuture.runAsync(() ->
				harness.chat.chat("Slow stream", model -> {}, text -> {}, text -> {}));
		JsonNode running = awaitRunText(harness.http, "reply", "Partial reply");
		String run = running.path("id").asText();
		assertEquals(id.toString(), running.path("sessionId").asText());
		harness.http.perform(auth(post("/api/runs/{id}/cancel", run))).andExpect(status().isNoContent());
		assertTrue(terminal.handle((result, error) -> error != null).get(5, TimeUnit.SECONDS));
		harness.http.perform(auth(get("/api/workspace")))
				.andExpect(jsonPath("$.runs[0].status").value("CANCELLED"))
				.andExpect(jsonPath("$.runs[0].reply").value("Partial reply"))
				.andExpect(jsonPath("$.turns").isEmpty());
	}

	@Test
	void resolvesTerminalAndRemoteApprovalsOnceWhileOtherMessagesQueue() throws Exception {
		Harness harness = harness(Duration.ofSeconds(10));
		String session = newSession(harness.http);
		harness.chat.resumeSession(session);
		var terminal = CompletableFuture.supplyAsync(() ->
				harness.chat.chat("Overwrite the file", model -> {}, text -> {}, text -> {}));
		JsonNode pending = awaitApproval(harness.http);
		Predicate<Boolean> consoleAnswer = harness.console.answer.get(5, TimeUnit.SECONDS);
		assertEquals(session, pending.path("sessionId").asText());
		// The app shows the resolved path; Windows runners give temp folders as 8.3 short names (RUNNER~1).
		assertTrue(pending.path("action").asText().contains(harness.file.toRealPath().toString()));
		harness.http.perform(auth(get("/api/runs/{id}", pending.path("runId").asText())))
				.andExpect(jsonPath("$.status").value("WAITING_FOR_APPROVAL"))
				.andExpect(jsonPath("$.fileChanges").isEmpty());
		harness.http.perform(auth(get("/api/sessions/{id}", session)))
				.andExpect(jsonPath("$.runs[0].status").value("WAITING_FOR_APPROVAL"))
				.andExpect(jsonPath("$.runs[0].message").value("Overwrite the file"));
		harness.http.perform(auth(get("/api/workspace")))
				.andExpect(jsonPath("$.approvals[0].id").value(pending.path("id").asText()));
		String second = send(harness.http, session, "Second message");
		harness.http.perform(auth(get("/api/runs/{id}", second))).andExpect(jsonPath("$.status").value("QUEUED"));
		assertEquals("original", Files.readString(harness.file));
		decide(harness.http, pending.path("id").asText(), "reject").andExpect(status().isNoContent());
		assertFalse(consoleAnswer.test(true));
		terminal.get(5, TimeUnit.SECONDS);
		completed(harness.http, second);
		assertEquals("original", Files.readString(harness.file));

		String run = send(harness.http, session, "Overwrite the file again");
		String approval = awaitApproval(harness.http).path("id").asText();
		decide(harness.http, approval, "approve").andExpect(status().isNoContent());
		int duplicate = decide(harness.http, approval, "approve").andReturn().getResponse().getStatus();
		assertTrue(duplicate == 409 || duplicate == 404);
		completed(harness.http, run);
		assertEquals("replacement", Files.readString(harness.file));
		assertEquals(2, harness.toolCalls.get());
		harness.http.perform(auth(get("/api/runs/{id}", run)))
				.andExpect(jsonPath("$.fileChanges[0].path").value(harness.file.toRealPath().toString()))
				.andExpect(jsonPath("$.fileChanges[0].added").value(1))
				.andExpect(jsonPath("$.fileChanges[0].removed").value(1));
		harness.chat.resumeSession(session);
		harness.http.perform(auth(get("/api/sessions/{id}", session)))
				.andExpect(jsonPath("$.turns[0].fileChanges").isEmpty())
				.andExpect(jsonPath("$.turns[1].user").value("Second message"))
				.andExpect(jsonPath("$.turns[2].fileChanges[0].hunks[0].oldStart").value(1))
				.andExpect(jsonPath("$.turns[2].fileChanges[0].hunks[0].newStart").value(1))
				.andExpect(jsonPath("$.turns[2].fileChanges[0].hunks[0].lines[0]").value("-original"))
				.andExpect(jsonPath("$.turns[2].fileChanges[0].hunks[0].lines[2]").value("+replacement"));
	}

	@Test
	void expiresAnUnansweredApprovalWithoutRunningTheAction() throws Exception {
		Harness harness = harness(Duration.ofMillis(250));
		String run = send(harness.http, newSession(harness.http), "Overwrite the file");
		completed(harness.http, run);
		assertEquals("original", Files.readString(harness.file));
		assertEquals(1, harness.toolCalls.get());
		harness.http.perform(auth(get("/api/approvals"))).andExpect(jsonPath("$.length()").value(0));
	}

	private Harness harness(Duration timeout) throws Exception {
		Path file = Files.writeString(directory.resolve("fixture.txt"), "original");
		String arguments = JSON.writeValueAsString(Map.of("path", file.toString(), "content", "replacement"));
		TestConsole console = new TestConsole();
		ApprovalService approvals = new ApprovalService(timeout);
		ActionConfirmer confirmer = new ActionConfirmer(console, Optional.of(approvals));
		PathGuard guard = new PathGuard(directory.toString());
		AtomicInteger toolCalls = new AtomicInteger();
		AtomicInteger teamWorkers = new AtomicInteger();
		CompletableFuture<Void> finishThinking = new CompletableFuture<>();
		ChatClient local = ChatClient.create(new ChatModel() {
			@Override
			public ToolCallingChatOptions getOptions() {
				return OllamaChatOptions.builder().disableThinking().build();
			}

			@Override
			public ChatResponse call(Prompt prompt) {
				throw new UnsupportedOperationException("Expected a streaming call");
			}

			@Override
			public Flux<ChatResponse> stream(Prompt prompt) {
				String reply = "OK";
				String message = prompt.getUserMessage().getText();
				if (message.equals("Review both sections")) {
					reply = "[\"Review the first section\",\"Review the second section\"]";
				} else if (message.matches("Review the (first|second) section")) {
					teamWorkers.incrementAndGet();
				}
				if (message.equals("Thinking stream")) {
					assertEquals(true, ((OllamaChatOptions) prompt.getOptions()).getThinkOption().toJsonValue());
					AssistantMessage thinking = AssistantMessage.builder()
							.reasoning(ReasoningPart.of("Thinking from the model")).build();
					ChatResponse answer = new ChatResponse(List.of(new Generation(new AssistantMessage("The final answer"))),
							ChatResponseMetadata.builder().model("provider-local").usage(new DefaultUsage(12, 8)).build());
					return Flux.just(new ChatResponse(List.of(new Generation(thinking))))
							.concatWith(Mono.fromFuture(finishThinking).thenReturn(answer));
				}
				if (message.equals("Slow stream")) {
					return Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage("Partial reply")))))
							.concatWith(Flux.never());
				}
				if (message.startsWith("Overwrite")) {
					if (!(prompt.getInstructions().getLast() instanceof ToolResponseMessage result)) {
						toolCalls.incrementAndGet();
						return toolCall("replace", "createFile", arguments);
					}
					reply = result.getResponses().getFirst().responseData();
				}
				return Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage(reply)))));
			}
		});
		ModelRouter router = mock(ModelRouter.class);
		when(router.route(anyString(), anyList(), any())).thenReturn(ModelType.LOCAL);
		ChatService chat = new ChatService(local, null, null, router,
				new MemoryService(directory.resolve("memory.md").toString(), false),
				new SessionHistory(directory.resolve("sessions").toString()), new ToolCatalog(new DateTimeTools(),
						new FileTools(guard, confirmer, ""), new SystemTools(guard, confirmer), new WebSearchTools(""), List.of()));
		SpeechToText speech = mock(SpeechToText.class);
		MockMvc http = MockMvcBuilders.standaloneSetup(
				new RemoteChatController(chat, approvals, "configured-local", "configured-fast", "configured-strong", false),
				new RemoteVoiceController(speech))
				.addFilters(new RemoteAccessFilter(TOKEN, new CompanionSessions())).build();
		return new Harness(http, chat, console, file, toolCalls, finishThinking, teamWorkers, speech);
	}

	private static Flux<ChatResponse> toolCall(String id, String name, String arguments) {
		var action = AssistantMessage.builder()
				.toolCalls(List.of(new AssistantMessage.ToolCall(id, "function", name, arguments))).build();
		return Flux.just(new ChatResponse(List.of(new Generation(action))));
	}

	private static ResultActions command(Harness harness, String session, String command) throws Exception {
		return harness.http.perform(auth(post("/api/workspace/commands")).contentType(MediaType.APPLICATION_JSON)
				.content(JSON.writeValueAsString(Map.of("command", command, "sessionId", session))))
				.andExpect(status().isOk());
	}

	private static String newSession(MockMvc http) throws Exception {
		return body(http.perform(auth(post("/api/sessions"))).andExpect(status().isCreated()).andReturn())
				.path("id").asText();
	}

	private static String send(MockMvc http, String session, String message) throws Exception {
		return body(http.perform(auth(post("/api/sessions/{id}/messages", session)).contentType(MediaType.APPLICATION_JSON)
				.content(JSON.writeValueAsString(Map.of("message", message)))).andExpect(status().isAccepted()).andReturn())
				.path("id").asText();
	}

	private static ResultActions decide(MockMvc http, String id, String decision)
			throws Exception {
		return http.perform(auth(post("/api/approvals/{id}/decision", id)).contentType(MediaType.APPLICATION_JSON)
				.content(JSON.writeValueAsString(Map.of("decision", decision))));
	}

	private static JsonNode awaitApproval(MockMvc http) throws Exception {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
		do {
			JsonNode approvals = body(http.perform(auth(get("/api/approvals"))).andReturn());
			if (!approvals.isEmpty()) {
				return approvals.get(0);
			}
			Thread.sleep(20);
		} while (System.nanoTime() < deadline);
		return fail("No approval became visible");
	}

	private static JsonNode awaitRunText(MockMvc http, String field, String text) throws Exception {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
		do {
			JsonNode run = body(http.perform(auth(get("/api/workspace"))).andReturn()).path("runs").path(0);
			if (run.path(field).asText().equals(text)) {
				return run;
			}
			assertFalse(run.path("status").asText().equals("FAILED"), run::toString);
			Thread.sleep(20);
		} while (System.nanoTime() < deadline);
		return fail("No matching " + field + " text became visible");
	}

	private static void completed(MockMvc http, String id) throws Exception {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
		do {
			String state = body(http.perform(auth(get("/api/runs/{id}", id))).andReturn()).path("status").asText();
			if (state.equals("COMPLETED")) {
				return;
			}
			assertFalse(state.equals("FAILED") || state.equals("CANCELLED"), state);
			Thread.sleep(20);
		} while (System.nanoTime() < deadline);
		fail("Run did not complete");
	}

	private static JsonNode body(MvcResult result) throws Exception {
		return JSON.readTree(result.getResponse().getContentAsByteArray());
	}

	private static MockHttpServletRequestBuilder auth(MockHttpServletRequestBuilder request) {
		return request.header(HttpHeaders.AUTHORIZATION, "Bearer " + TOKEN);
	}

	private static final class TestConsole extends ConsoleInput {
		private final CompletableFuture<Predicate<Boolean>> answer = new CompletableFuture<>();

		@Override
		public boolean hasLineEditor() {
			return true;
		}

		@Override
		public synchronized void showSharedApproval(UUID id, String action, Predicate<Boolean> decision) {
			answer.complete(decision);
		}
	}

	private record Harness(MockMvc http, ChatService chat, TestConsole console, Path file, AtomicInteger toolCalls,
			CompletableFuture<Void> finishThinking, AtomicInteger teamWorkers, SpeechToText speech) {
	}
}
