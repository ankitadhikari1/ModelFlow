package com.chatbot.remote;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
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
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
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
import com.chatbot.tools.WebSearchTools;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import reactor.core.publisher.Flux;

class RemoteChatControllerTest {

	private static final String TOKEN = "test-token-with-more-than-32-characters";
	private static final ObjectMapper JSON = new ObjectMapper();

	@TempDir
	Path directory;

	@Test
	void rejectsUnauthenticatedRequestsAndKeepsSessionsSeparate() throws Exception {
		Harness harness = harness(Duration.ofSeconds(10));
		harness.http.perform(get("/api/sessions")).andExpect(status().isUnauthorized());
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
	void shortcutCanStartWithAMessageAndGetTheSameChatForADictatedFollowUp() throws Exception {
		Harness harness = harness(Duration.ofSeconds(10));
		harness.http.perform(auth(get("/api/sessions/latest")))
				.andExpect(status().isOk()).andExpect(jsonPath("$.title").value(""));
		JsonNode started = body(harness.http.perform(auth(post("/api/sessions/with-message"))
				.contentType(MediaType.APPLICATION_JSON).content("{\"message\":\"Started from Watch\"}"))
				.andExpect(status().isAccepted()).andExpect(jsonPath("$.receipt").isNotEmpty()).andReturn());
		completed(harness.http, started.path("id").asText());
		JsonNode latest = body(harness.http.perform(auth(get("/api/sessions/latest")))
				.andExpect(jsonPath("$.title").value("Started from Watch")).andReturn());
		String session = latest.path("id").asText();
		completed(harness.http, send(harness.http, session, "Watch follow-up"));
		harness.http.perform(auth(get("/api/sessions/{id}", session)))
				.andExpect(jsonPath("$.turns[1].user").value("Watch follow-up"));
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
	void sharesPartialRepliesAndStopsTheSameRunFromTheBrowser() throws Exception {
		Harness harness = harness(Duration.ofSeconds(10));
		UUID id = harness.chat.activeSessionId();
		var terminal = CompletableFuture.runAsync(() ->
				harness.chat.chat("Slow stream", model -> {}, text -> {}, text -> {}));
		JsonNode running = awaitPartial(harness.http);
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
		assertTrue(pending.path("action").asText().contains(harness.file.toString()));
		harness.http.perform(auth(get("/api/runs/{id}", pending.path("runId").asText())))
				.andExpect(jsonPath("$.status").value("WAITING_FOR_APPROVAL"));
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
		harness.http.perform(auth(get("/api/sessions/{id}", session)))
				.andExpect(jsonPath("$.turns[1].user").value("Second message"));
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
		ChatClient local = ChatClient.create(new ChatModel() {
			@Override
			public ToolCallingChatOptions getOptions() {
				return ToolCallingChatOptions.builder().build();
			}

			@Override
			public ChatResponse call(Prompt prompt) {
				throw new UnsupportedOperationException("Expected a streaming call");
			}

			@Override
			public Flux<ChatResponse> stream(Prompt prompt) {
				String reply = "OK";
				String message = prompt.getInstructions().getLast().getText();
				if (message.equals("Slow stream")) {
					return Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage("Partial reply")))))
							.concatWith(Flux.never());
				}
				if (message.startsWith("Overwrite")) {
					toolCalls.incrementAndGet();
					var options = (ToolCallingChatOptions) prompt.getOptions();
					reply = options.getToolCallbacks().stream()
							.filter(tool -> tool.getToolDefinition().name().equals("createFile"))
							.findFirst().orElseThrow().call(arguments);
				}
				return Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage(reply)))));
			}
		});
		ModelRouter router = mock(ModelRouter.class);
		when(router.route(anyString(), anyList(), any())).thenReturn(ModelType.LOCAL);
		ChatService chat = new ChatService(local, null, null, router,
				new MemoryService(null, null, directory.resolve("memory.md").toString(), 0.5, false),
				new SessionHistory(directory.resolve("sessions").toString()), new DateTimeTools(),
				new FileTools(guard, confirmer, ""), new SystemTools(guard, confirmer), new WebSearchTools(""));
		MockMvc http = MockMvcBuilders.standaloneSetup(new RemoteChatController(chat, approvals))
				.addFilters(new RemoteAccessFilter(TOKEN, new CompanionSessions())).build();
		return new Harness(http, chat, console, file, toolCalls);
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

	private static JsonNode awaitPartial(MockMvc http) throws Exception {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
		do {
			JsonNode run = body(http.perform(auth(get("/api/workspace"))).andReturn()).path("runs").path(0);
			if (run.path("reply").asText().equals("Partial reply")) {
				return run;
			}
			Thread.sleep(20);
		} while (System.nanoTime() < deadline);
		return fail("No partial reply became visible");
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

	private record Harness(MockMvc http, ChatService chat, TestConsole console, Path file, AtomicInteger toolCalls) {
	}
}
