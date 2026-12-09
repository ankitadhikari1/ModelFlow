package com.chatbot.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;

import com.chatbot.router.ModelRouter;
import com.chatbot.router.ModelType;
import com.chatbot.tools.DateTimeTools;
import com.chatbot.tools.FileTools;
import com.chatbot.tools.SystemTools;
import com.chatbot.tools.ToolCatalog;
import com.chatbot.tools.WebSearchTools;

import reactor.core.publisher.Flux;

class ChatPrivacyTest {

	@TempDir
	Path directory;

	private SessionHistory archive;
	private MemoryService memory;

	@BeforeEach
	void setUp() {
		archive = new SessionHistory(directory.toString());
		memory = mock(MemoryService.class);
		when(memory.loadMemory()).thenReturn("- Saved memory marker");
	}

	@Test
	void cloudRepairDirectiveSelectsStrongCloudAndSendsOnlyTheTaskToTheToolsModel() throws IOException {
		List<Prompt> prompts = new ArrayList<>();
		ChatClient cloud = client(prompt -> {
			prompts.add(prompt);
			return answer("Repair response");
		});
		var chat = chat(null, cloud);
		chat.resumeSession(mixedSession());
		String original = "still not fix use cloud model";
		assertEquals(ModelType.CLOUD_STRONG, send(chat, original).model());
		var prompt = prompts.getFirst();
		assertEquals("still not fix", prompt.getUserMessage().getText());
		assertTrue(prompt.getSystemMessage().getText().contains("CLOUD_STRONG"));
		assertEquals(List.of("Cloud context", "Cloud reply", "Local context", "Local reply", "still not fix"), conversation(prompt));
		var options = (ToolCallingChatOptions) prompt.getOptions();
		var tools = options.getToolCallbacks().stream().map(tool -> tool.getToolDefinition().name()).toList();
		assertTrue(tools.containsAll(List.of("listFolder", "readTextFile", "editFile", "load_tools")));
		assertFalse(tools.contains("createFile"));
		assertEquals(original, archive.load(chat.activeSessionId().toString()).turns().getLast().user());
	}

	@Test
	void keepsALocalPinAndLeavesMentionsAndNegatedDirectivesAlone() {
		var local = client(prompt -> answer("Local reply"));
		var chat = chat(local, null);
		for (String message : List.of("What happens if I use cloud model?", "fix it but don't use cloud model",
				"Explain how to use cloud model", "Write a guide on how to use cloud model")) {
			assertEquals(ModelType.LOCAL, send(chat, message).model());
		}
		chat.setForcedModel(ModelType.LOCAL);
		assertEquals(ModelType.LOCAL, send(chat, "fix it, use cloud model").model());
	}

	@Test
	void switchingModelsSharesLegacyAndNewTurnsAcrossRestarts() throws IOException {
		UUID id = UUID.randomUUID();
		Files.writeString(directory.resolve(id + ".json"), """
				{"id":"%s","updatedAtMillis":1,"turns":[
				  {"user":"Old local request","assistant":"Old local reply","model":"LOCAL"},
				  {"user":"Old cloud request","assistant":"Old cloud reply","model":"CLOUD_FAST","cloudContextEligible":false}
				]}
				""".formatted(id));

		List<Prompt> localPrompts = new ArrayList<>();
		List<Prompt> cloudPrompts = new ArrayList<>();
		ChatClient local = client(prompt -> {
			localPrompts.add(prompt);
			return answer("New local reply");
		});
		ChatClient cloud = client(prompt -> {
			cloudPrompts.add(prompt);
			return answer("New cloud reply");
		});
		ChatService chat = chat(local, cloud);
		chat.resumeSession(id.toString());

		chat.setForcedModel(ModelType.LOCAL);
		assertEquals(ModelType.LOCAL, send(chat, "New local request").model());
		chat.setForcedModel(ModelType.CLOUD_FAST);
		assertEquals(ModelType.CLOUD_FAST, send(chat, "New cloud request").model());

		ChatService reopened = chat(local, cloud);
		reopened.resumeSession(id.toString());
		reopened.setForcedModel(ModelType.CLOUD_STRONG);
		assertEquals(ModelType.CLOUD_STRONG, send(reopened, "Cloud follow-up").model());

		List<String> legacyHistory = List.of("Old local request", "Old local reply", "Old cloud request", "Old cloud reply");
		assertEquals(with(legacyHistory, "New local request"), conversation(localPrompts.getFirst()));
		assertTrue(localPrompts.getFirst().getSystemMessage().getText().contains("Saved memory marker"));
		List<String> cloudHistory = with(legacyHistory, "New local request", "New local reply", "New cloud request");
		assertEquals(List.of(cloudHistory, with(cloudHistory, "New cloud reply", "Cloud follow-up")),
				cloudPrompts.stream().map(ChatPrivacyTest::conversation).toList());
		for (Prompt prompt : cloudPrompts) {
			assertFalse(prompt.getSystemMessage().getText().contains("Saved memory marker"));
		}
		assertEquals(5, archive.load(id.toString()).turns().size());
	}

	@Test
	void privateTurnsStayInTheTranscriptButAreExcludedFromRoutingAndAllModels() throws IOException {
		List<List<String>> prompts = new ArrayList<>();
		ChatClient client = client(prompt -> {
			prompts.add(conversation(prompt));
			return answer("Reply to " + prompt.getUserMessage().getText());
		});
		ModelRouter router = mock(ModelRouter.class);
		when(router.route(anyString(), anyList(), any())).thenReturn(ModelType.LOCAL);
		ChatService chat = chat(client, client, router);
		UUID id = chat.activeSessionId();
		send(chat, "Shared topic");
		chat.setForcedModel(ModelType.CLOUD_FAST);
		chat.chat("One-off topic", model -> {}, text -> {}, text -> {}, null, new ChatControl(null, true));
		chat.setForcedModel(null);
		send(chat, "Local follow-up");
		verify(memory, never()).processMessage("One-off topic");
		verify(router).route(eq("Local follow-up"), argThat(history ->
				history.stream().map(Message::getText).toList().equals(List.of("Shared topic", "Reply to Shared topic"))),
				eq(ModelType.LOCAL));

		ChatService alreadyOpen = chat(client, client);
		alreadyOpen.resumeSession(id.toString());
		chat.excludeLatestTurn(id);
		alreadyOpen.setForcedModel(ModelType.CLOUD_STRONG);
		send(alreadyOpen, "Cloud follow-up");

		assertEquals(List.of(List.of("Shared topic"),
				List.of("Shared topic", "Reply to Shared topic", "One-off topic"),
				List.of("Shared topic", "Reply to Shared topic", "Local follow-up"),
				List.of("Shared topic", "Reply to Shared topic", "Cloud follow-up")), prompts);
		List<SessionHistory.Turn> saved = archive.load(id.toString()).turns();
		assertEquals(List.of("Shared topic", "One-off topic", "Local follow-up", "Cloud follow-up"),
				saved.stream().map(SessionHistory.Turn::user).toList());
		assertEquals(List.of(false, true, true, false), saved.stream().map(SessionHistory.Turn::privateContext).toList());
	}

	@Test
	void cloudTeamUsesSharedHistoryForPlanningAndTheFinalReply() throws IOException {
		String task = "Compare storage options";
		ChatClient cloud = client(prompt -> {
			String request = prompt.getUserMessage().getText();
			assertFalse(prompt.getSystemMessage().getText().contains("Saved memory marker"));
			if (request.equals(task)) {
				assertEquals(List.of("Cloud context", "Cloud reply", "Local context", "Local reply", task), conversation(prompt));
				return answer("[\"Compare setup\", \"Compare backups\"]");
			}
			if (request.equals("Compare setup") || request.equals("Compare backups")) {
				assertEquals(List.of(request), conversation(prompt));
				return answer("Research result for " + request);
			}

			assertTrue(request.contains("Research result for Compare setup"), request);
			assertTrue(request.contains("Research result for Compare backups"), request);
			assertEquals(List.of("Cloud context", "Cloud reply", "Local context", "Local reply", request), conversation(prompt));
			return answer("Cloud team reply");
		});

		ChatService chat = chat(null, cloud);
		chat.resumeSession(mixedSession());
		chat.setForcedModel(ModelType.CLOUD_FAST);
		ChatService.ChatResult result = chat.chatWithSubagents(task, model -> {}, text -> {}, text -> {}, progress -> {});

		assertEquals(ModelType.CLOUD_FAST, result.model());
		assertEquals("Cloud team reply", result.response());
	}

	@Test
	void automaticLocalTeamFallbackExcludesLocalFindings() throws IOException {
		String task = "Summarize current options";
		List<ModelType> routes = new ArrayList<>();
		ChatClient local = client(prompt -> {
			String request = prompt.getUserMessage().getText();
			if (request.equals(task)) {
				assertEquals(List.of("Cloud context", "Cloud reply", "Local context", "Local reply", task),
						conversation(prompt));
				return answer("[\"Read private context\", \"Summarize private context\"]");
			}
			if (request.equals("Read private context") || request.equals("Summarize private context")) {
				return answer("Private finding");
			}
			assertTrue(request.contains("Private finding"), request);
			return Flux.error(new IllegalStateException("Simulated local failure"));
		});
		ChatClient cloud = client(prompt -> {
			assertFalse(prompt.getSystemMessage().getText().contains("Saved memory marker"));
			assertEquals(List.of("Cloud context", "Cloud reply", "Local context", "Local reply", task), conversation(prompt));
			return answer("Cloud fallback reply");
		});

		ChatService chat = chat(local, cloud);
		chat.resumeSession(mixedSession());
		ChatService.ChatResult result = chat.chatWithSubagents(task, routes::add, text -> {}, text -> {}, progress -> {});

		assertEquals(List.of(ModelType.LOCAL, ModelType.CLOUD_FAST), routes);
		assertEquals("Cloud fallback reply", result.response());
	}

	private String mixedSession() throws IOException {
		UUID id = UUID.randomUUID();
		archive.save(id, List.of(new SessionHistory.Turn("Cloud context", "Cloud reply", ModelType.CLOUD_FAST),
				new SessionHistory.Turn("Local context", "Local reply", ModelType.LOCAL),
				new SessionHistory.Turn("Private topic", "Private reply", ModelType.LOCAL).withPrivateContext()), 0, 0);
		return id.toString();
	}

	private ChatService chat(ChatClient local, ChatClient cloud) {
		ModelRouter router = mock(ModelRouter.class);
		when(router.route(anyString(), anyList(), any())).thenReturn(ModelType.LOCAL);
		return chat(local, cloud, router);
	}

	private ChatService chat(ChatClient local, ChatClient cloud, ModelRouter router) {
		return new ChatService(local, cloud, cloud, router, memory, archive, new ToolCatalog(new DateTimeTools(),
				new FileTools(null, null, ""), new SystemTools(null, null), new WebSearchTools(""), List.of()));
	}

	private static List<String> with(List<String> history, String... messages) {
		List<String> extended = new ArrayList<>(history);
		extended.addAll(List.of(messages));
		return extended;
	}

	private static ChatService.ChatResult send(ChatService chat, String request) {
		return chat.chat(request, model -> {}, text -> {}, text -> {});
	}

	private static List<String> conversation(Prompt prompt) {
		return prompt.getInstructions().stream().skip(1).map(Message::getText).toList();
	}

	private static ChatClient client(Function<Prompt, Flux<ChatResponse>> stream) {
		return ChatClient.create(new ChatModel() {
			@Override
			public ToolCallingChatOptions getOptions() {
				return ToolCallingChatOptions.builder().build();
			}

			@Override
			public ChatResponse call(Prompt prompt) {
				throw new UnsupportedOperationException("Expected streaming");
			}

			@Override
			public Flux<ChatResponse> stream(Prompt prompt) {
				return stream.apply(prompt);
			}
		});
	}

	private static Flux<ChatResponse> answer(String text) {
		return Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage(text)))));
	}
}
