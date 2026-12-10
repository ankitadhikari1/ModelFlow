package com.chatbot.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;

import com.chatbot.cli.ConsoleInput;
import com.chatbot.cli.TerminalChat;
import com.chatbot.router.ModelRouter;
import com.chatbot.router.ModelType;
import com.chatbot.router.RouterProperties;
import com.chatbot.tools.DateTimeTools;
import com.chatbot.tools.PathGuard;
import com.chatbot.tools.FileTools;
import com.chatbot.tools.SystemTools;
import com.chatbot.tools.ToolCatalog;
import com.chatbot.tools.WebSearchTools;
import com.fasterxml.jackson.databind.ObjectMapper;

import reactor.core.publisher.Flux;

class SessionHistoryTest {

	@TempDir
	Path directory;

	@Test
	void resumesSavedContextThroughTheTerminalAndStartsAFreshConversation() throws IOException {
		List<List<String>> prompts = new ArrayList<>();
		SessionHistory firstArchive = new SessionHistory(directory.toString());
		ChatService first = chatService(firstArchive, prompts);
		assertNull(first.chat("First topic", model -> {}, text -> {}, text -> {}).historyWarning());
		String id = firstArchive.list().getFirst().id().toString().substring(0, 8);

		SessionHistory reopenedArchive = new SessionHistory(directory.toString());
		ChatService reopened = chatService(reopenedArchive, prompts);
		String commands = "/history\n/resume " + id
				+ "\n/fast\nFollow-up\n/usage\n/new\n/usage\n/local\nFresh topic\n/exit\n";
		String terminalText = runTerminal(reopened, commands);
		assertTrue(terminalText.contains("Resumed session " + id), terminalText);
		assertTrue(terminalText.contains("First topic"), terminalText);
		assertTrue(terminalText.contains("Saved answer"), terminalText);
		assertTrue(terminalText.contains("Request usage  ·  mock-local  ·  100 in / 20 out / 120 tokens"), terminalText);
		assertTrue(terminalText.contains("Request usage  ·  mock-fast  ·  150 in / 30 out / 180 tokens"), terminalText);
		assertTrue(terminalText.contains("Session usage  ·  2 requests"), terminalText);
		assertTrue(terminalText.contains("Total  ·  250 in / 50 out / 300 tokens"), terminalText);
		assertTrue(terminalText.contains("• mock-fast  ·  150 in / 30 out / 180 tokens"), terminalText);
		assertTrue(terminalText.contains("• mock-local  ·  100 in / 20 out / 120 tokens"), terminalText);
		assertTrue(terminalText.contains("No requests in this session yet."), terminalText);
		assertEquals(List.of("First topic", "Saved answer", "Follow-up"), prompts.get(1));
		assertEquals(List.of("Fresh topic"), prompts.get(2));
		assertEquals(2, reopenedArchive.list().size());
		assertEquals(List.of("First topic", "Follow-up"),
				reopenedArchive.load(id).turns().stream().map(SessionHistory.Turn::user).toList());
	}

	@Test
	void overallUsageCountsEachSavedSessionOnceAndReportsGaps() throws IOException {
		SessionHistory archive = new SessionHistory(directory.toString());
		UUID first = UUID.randomUUID();
		archive.save(first, List.of(
				new SessionHistory.Turn("First", "Local answer", ModelType.LOCAL,
						List.of(new ModelUsage(ModelType.LOCAL, "mock-local", 100, 20, 120, true))),
				new SessionHistory.Turn("Earlier request", "Old answer", ModelType.LOCAL)), 0, 0);
		archive.save(UUID.randomUUID(), List.of(
				new SessionHistory.Turn("Second", "Cloud answer", ModelType.CLOUD_FAST,
						List.of(new ModelUsage(ModelType.CLOUD_FAST, "mock-fast", 150, 30, 180, true)))), 0, 0);
		Files.writeString(directory.resolve(UUID.randomUUID() + ".json"), "{broken");

		ChatService chat = chatService(archive, null, null);
		String output = runTerminal(chat, "/usage all\n/resume " + first + "\n/usage ALL\n/new\n/usage all\n/exit\n");

		assertEquals(3, output.lines().filter(line -> line.contains("Overall usage  ·  2 sessions  ·  3 requests")).count());
		assertEquals(3, output.lines().filter(line -> line.contains("Recorded total  ·  250 in / 50 out / 300 tokens")).count());
		assertTrue(output.contains("• mock-local  ·  100 in / 20 out / 120 tokens"), output);
		assertTrue(output.contains("• mock-fast  ·  150 in / 30 out / 180 tokens"), output);
		assertTrue(output.contains("1 request has no recorded usage."), output);
		assertTrue(output.contains("1 saved session could not be read."), output);
	}

	private static String runTerminal(ChatService chat, String commands) {
		ConsoleInput input = new ConsoleInput(new ByteArrayInputStream(commands.getBytes(StandardCharsets.UTF_8)));
		TerminalChat terminal = new TerminalChat(chat, null, input, null, null, null, false);

		ByteArrayOutputStream output = new ByteArrayOutputStream();
		PrintStream original = System.out;
		try (PrintStream captured = new PrintStream(output, true, StandardCharsets.UTF_8)) {
			System.setOut(captured);
			terminal.run();
		} finally {
			System.setOut(original);
		}

		return output.toString(StandardCharsets.UTF_8).replaceAll("\u001B\\[[;\\d]*[mK]", "");
	}

	@Test
	void aStaleWindowCannotOverwriteTurnsFromAnotherWindow() throws IOException {
		SessionHistory archive = new SessionHistory(directory.toString());
		UUID id = UUID.randomUUID();
		SessionHistory.Turn first = new SessionHistory.Turn("First", "Answer", ModelType.LOCAL);
		SessionHistory.Turn second = new SessionHistory.Turn("Second", "Answer", ModelType.CLOUD_FAST);
		SessionHistory.Turn stale = new SessionHistory.Turn("From a stale window", "Answer", ModelType.LOCAL);

		Files.writeString(directory.resolve(id + ".json"), """
				{"id":"%s","updatedAtMillis":1,"turns":[{"user":"First","assistant":"Answer","model":"LOCAL"}]}
				""".formatted(id));
		assertTrue(archive.load(id.toString()).turns().getFirst().usage().isEmpty());
		archive.save(id, List.of(first, second), 0, 1);
		assertThrows(IOException.class, () -> archive.save(id, List.of(first, stale), 0, 1));
		assertEquals(List.of(first, second), archive.load(id.toString()).turns());
	}

	@Test
	void terminalDeletionConfirmsTheTargetAndKeepsStaleWindowsFromRestoringIt() throws IOException {
		SessionHistory archive = new SessionHistory(directory.toString());
		UUID active = UUID.randomUUID();
		UUID older = UUID.randomUUID();
		SessionHistory.Turn turn = new SessionHistory.Turn("Saved topic", "Saved reply", ModelType.LOCAL);
		archive.save(active, List.of(turn), 0, 0);
		archive.save(older, List.of(turn), 0, 0);
		List<List<String>> prompts = new ArrayList<>();
		ChatService chat = chatService(archive, prompts);
		chat.resumeSession(active.toString());
		SessionHistory otherArchive = new SessionHistory(directory.toString());
		ChatService stale = chatService(otherArchive, new ArrayList<>());
		stale.resumeSession(active.toString());

		String olderPrefix = older.toString().substring(0, 8);
		String output = runTerminal(chat, "/delete " + olderPrefix + "\nn\n/delete " + olderPrefix
				+ "\ny\n/delete\ny\nFresh question\n/exit\n");

		assertTrue(output.contains("Chat deletion cancelled."), output);
		assertTrue(output.contains("Chat deleted. Started a new conversation."), output);
		assertEquals(List.of(List.of("Fresh question")), prompts);
		assertEquals(List.of(chat.activeSessionId()), archive.list().stream().map(SessionHistory.Summary::id).toList());
		assertFalse(Files.exists(directory.resolve(active + ".json")));
		assertFalse(Files.exists(directory.resolve(older + ".json")));
		assertThrows(IllegalArgumentException.class, () -> stale.sessionTurns(active));
		assertThrows(IllegalArgumentException.class, () -> otherArchive.save(active, List.of(turn), 0, 1));
		assertEquals(List.of(chat.activeSessionId()), stale.recentSessions().stream().map(SessionHistory.Summary::id).toList());
	}

	@Test
	void malformedKnownCommandsStayInTheTerminal() {
		List<List<String>> prompts = new ArrayList<>();
		ChatService chat = chatService(new SessionHistory(directory.toString()), prompts);
		chat.setForcedModel(ModelType.CLOUD_FAST);

		String output = runTerminal(chat, "/LOCAL please\n/usage nonsense\n/tmp/my file.txt is the path\n/exit\n");

		assertTrue(output.contains("/LOCAL does not take arguments"), output);
		assertTrue(output.contains("Use /usage or /usage all"), output);
		assertEquals(ModelType.CLOUD_FAST, chat.getForcedModel());
		assertEquals(List.of(List.of("/tmp/my file.txt is the path")), prompts);
	}

	@Test
	void concurrentIdenticalRepliesArePreservedWithoutCountingSharedUsageTwice() throws IOException {
		SessionHistory archive = new SessionHistory(directory.toString());
		UUID original = UUID.randomUUID();
		SessionHistory.Turn first = new SessionHistory.Turn("First", "Initial answer", ModelType.LOCAL,
				List.of(new ModelUsage(ModelType.LOCAL, "mock-local", 10, 5, 15, true)));
		archive.save(original, List.of(first), 0, 0);

		ChatService stale = chatService(archive, new ArrayList<>());
		ChatService otherWindow = chatService(archive, new ArrayList<>());
		stale.resumeSession(original.toString());
		otherWindow.resumeSession(original.toString());
		assertNull(otherWindow.chat("Same request", model -> {}, text -> {}, text -> {}).historyWarning());

		ChatService.ChatResult firstReply = stale.chat("Same request", model -> {}, text -> {}, text -> {});
		UUID fork = archive.list().stream().map(SessionHistory.Summary::id)
				.filter(id -> !id.equals(original)).findFirst().orElseThrow();
		assertTrue(firstReply.historyWarning().contains(fork.toString()), firstReply.historyWarning());

		ChatService reopened = chatService(archive, new ArrayList<>());
		reopened.resumeSession(fork.toString());
		assertNull(reopened.chat("Continue fork", model -> {}, text -> {}, text -> {}).historyWarning());

		List<SessionHistory.Turn> originalTurns = archive.load(original.toString()).turns();
		assertEquals(otherWindow.sessionTurns(), originalTurns);
		assertEquals(originalTurns, archive.load(fork.toString()).turns().subList(0, 2));
		assertEquals(List.of("First", "Same request", "Continue fork"),
				archive.load(fork.toString()).turns().stream().map(SessionHistory.Turn::user).toList());
		assertEquals(4, archive.archivedUsage().requests());
		assertEquals(375, archive.archivedUsage().usage().stream().mapToLong(ModelUsage::totalTokens).sum());
	}

	@Test
	void localPromptKeepsOlderTurnsBeyondThePreviousHistoryBudget() throws IOException {
		SessionHistory archive = new SessionHistory(directory.toString());
		UUID id = UUID.randomUUID();
		SessionHistory.Turn old = new SessionHistory.Turn("Old topic", "あ".repeat(2_000), ModelType.LOCAL);
		SessionHistory.Turn recent = new SessionHistory.Turn("Recent topic", "Recent answer", ModelType.LOCAL);
		archive.save(id, List.of(old, recent), 0, 0);

		List<List<String>> prompts = new ArrayList<>();
		ChatService chat = chatService(archive, prompts);
		chat.resumeSession(id.toString());
		assertNull(chat.chat("Follow-up", model -> {}, text -> {}, text -> {}).historyWarning());

		assertEquals(List.of(old.user(), old.assistant(), recent.user(), recent.assistant(), "Follow-up"), prompts.getFirst());
		assertEquals(List.of(old, recent), archive.load(id.toString()).turns().subList(0, 2));
	}

	@Test
	void terminalPrivacyHandlesOneOffAndCompletedExchanges() throws IOException {
		SessionHistory archive = new SessionHistory(directory.toString());
		List<List<String>> prompts = new ArrayList<>();
		ChatService chat = chatService(archive, prompts);
		String output = runTerminal(chat, "/privacy\nShared topic\n/privacy One-off topic\n/fast\nFollow-up\n/privacy\nCheck\n/exit\n");

		assertTrue(output.contains("No completed exchange yet"), output);
		assertTrue(output.contains("Latest exchange excluded from future session context."), output);
		assertEquals(List.of(List.of("Shared topic"), List.of("Shared topic", "Saved answer", "One-off topic"),
				List.of("Shared topic", "Saved answer", "Follow-up"), List.of("Shared topic", "Saved answer", "Check")), prompts);
		assertEquals(List.of(false, true, true, false),
				archive.load(chat.activeSessionId().toString()).turns().stream().map(SessionHistory.Turn::privateContext).toList());
	}

	@Test
	void terminalPrivateModeKeepsSharedContextAcrossModelSwitchesAndRestarts() throws IOException {
		SessionHistory archive = new SessionHistory(directory.toString());
		List<List<String>> prompts = new ArrayList<>();
		ChatClient client = client(prompt -> {
			prompts.add(prompt.getInstructions().stream().skip(1).map(Message::getText).toList());
			return Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage("Saved answer")))));
		});
		ChatService chat = chatService(archive, client, client, client);
		String first = runTerminal(chat, "/local\nLocal topic\n/fast\nFast follow-up\n/private\n/cloud\nPrivate topic\n/exit\n");
		UUID id = chat.activeSessionId();
		ChatService reopened = chatService(new SessionHistory(directory.toString()), client, client, client);
		String second = runTerminal(reopened, "/resume " + id + "\n/local\nPrivate after resume\n/public\n"
				+ "Shared again\n/cloud\nStrong follow-up\n/new\nFresh topic\n/exit\n");

		assertTrue(first.contains("Private mode is on"), first);
		assertTrue(second.contains("Private mode is off"), second);
		List<String> shared = List.of("Local topic", "Saved answer", "Fast follow-up", "Saved answer");
		assertEquals(List.of(List.of("Local topic"), List.of("Local topic", "Saved answer", "Fast follow-up")),
				prompts.subList(0, 2));
		for (List<String> prompt : prompts.subList(2, 6)) {
			assertEquals(shared, prompt.subList(0, shared.size()));
		}
		assertEquals(List.of(List.of("Private topic"), List.of("Private after resume"), List.of("Shared again"),
				List.of("Shared again", "Saved answer", "Strong follow-up")),
				prompts.subList(2, 6).stream().map(prompt -> prompt.subList(shared.size(), prompt.size())).toList());
		assertEquals(List.of("Fresh topic"), prompts.get(6));
		List<SessionHistory.Turn> saved = archive.load(id.toString()).turns();
		assertEquals(List.of(false, false, true, true, false, false), saved.stream().map(SessionHistory.Turn::privateContext).toList());
		assertEquals(List.of(ModelType.LOCAL, ModelType.CLOUD_FAST, ModelType.CLOUD_STRONG, ModelType.LOCAL,
				ModelType.LOCAL, ModelType.CLOUD_STRONG), saved.stream().map(SessionHistory.Turn::model).toList());
	}

	@Test
	void providerFailureAfterChangingAFileDoesNotReplayTheRequest() throws Exception {
		SessionHistory archive = new SessionHistory(directory.toString());
		Path file = directory.resolve("created-once.txt");
		String arguments = new ObjectMapper().writeValueAsString(Map.of("path", file.toString(), "content", "changed"));
		ChatClient local = client(prompt -> {
			throw new AssertionError("The fallback must not replay the file action");
		});
		ChatClient cloud = client(prompt -> {
			if (!toolNames(prompt).contains("createFile")) {
				return toolCall("load", "load_tools", "{\"toolNames\":[\"createFile\"]}");
			}
			if (prompt.getInstructions().getLast() instanceof ToolResponseMessage result
					&& result.getResponses().getFirst().name().equals("createFile")) {
				return Flux.error(new IllegalStateException("Simulated provider failure after creating a file"));
			}
			return toolCall("call-1", "createFile", arguments);
		});

		ChatService chat = chatService(archive, local, cloud);
		chat.setForcedModel(ModelType.CLOUD_FAST);
		List<ModelType> routes = new ArrayList<>();
		List<FileChange> shownChanges = new ArrayList<>();
		ChatControl control = new ChatControl();
		control.onFileChange(change -> {
			shownChanges.add(change);
			return true;
		});
		assertThrows(IllegalStateException.class,
				() -> chat.chat("Create a file", routes::add, text -> {}, text -> {}, null, control));
		assertEquals(List.of(ModelType.CLOUD_FAST), routes);
		assertEquals("changed", Files.readString(file));
		assertEquals(1, shownChanges.size());
		assertEquals(List.of("+changed", "\\ No newline at end of file"), shownChanges.getFirst().hunks().getFirst().lines());
		String details = runTerminal(chat, "/diff\n/exit\n");
		assertTrue(details.contains("Created  " + file.toRealPath() + "  +1  −0"), details);
		assertTrue(details.contains("@@ -0,0 +1,1 @@"), details);
		assertTrue(details.contains("1  +changed"), details);
	}

	@Test
	void plainTerminalKeepsThePatchBehindTheDiffCommand() throws Exception {
		SessionHistory archive = new SessionHistory(directory.toString());
		Path file = directory.resolve("created.txt");
		String arguments = new ObjectMapper().writeValueAsString(Map.of("path", file.toString(), "content", "new line"));
		ChatClient local = client(prompt -> {
			if (!toolNames(prompt).contains("createFile")) {
				return toolCall("load", "load_tools", "{\"toolNames\":[\"createFile\"]}");
			}
			if (prompt.getInstructions().getLast() instanceof ToolResponseMessage result
					&& result.getResponses().getFirst().name().equals("createFile")) {
				return Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage("Finished writing.")))));
			}
			return toolCall("create", "createFile", arguments);
		});
		ChatService chat = chatService(archive, local, null);
		chat.setForcedModel(ModelType.LOCAL);

		String output = runTerminal(chat, "Write a file\n/exit\n");
		assertTrue(output.contains("Created  " + file.toRealPath() + "  +1  −0"), output);
		assertFalse(output.contains("1  +new line"), output);
		assertTrue(output.contains("Finished writing."), output);
	}

	@Test
	void fallbackKeepsReportedUsageUnderTheModelThatProducedIt() throws IOException {
		SessionHistory archive = new SessionHistory(directory.toString());
		ChatClient local = client(prompt -> Flux.just(
				new ChatResponse(List.of(new Generation(new AssistantMessage("Local answer")))),
				usageChunk("mock-local", 60, 12)));
		ChatClient cloud = client(prompt -> {
			if (!toolNames(prompt).contains("getSystemInfo")) {
				return toolCall("load", "load_tools", "{\"toolNames\":[\"getSystemInfo\"]}");
			}
			if (prompt.getInstructions().getLast() instanceof ToolResponseMessage result
					&& result.getResponses().getFirst().name().equals("load_tools")) {
				return toolCall("system", "getSystemInfo", "{}");
			}
			return Flux.concat(Flux.just(usageChunk("mock-fast", 25, 3)),
					Flux.error(new IllegalStateException("Simulated provider failure")));
		});
		ChatService chat = chatService(archive, local, cloud);
		chat.setForcedModel(ModelType.CLOUD_FAST);

		ChatService.ChatResult result = chat.chat("Try the cloud", model -> {}, text -> {}, text -> {});
		assertEquals(ModelType.LOCAL, result.model());
		assertEquals("Local answer", result.response());
		assertEquals(List.of(new ModelUsage(ModelType.CLOUD_FAST, "mock-fast", 25, 3, 28, false),
				new ModelUsage(ModelType.LOCAL, "mock-local", 60, 12, 72, true)), result.usage());

		String id = archive.list().getFirst().id().toString();
		assertEquals(result.usage(), archive.load(id).turns().getFirst().usage());
	}

	private ChatService chatService(SessionHistory archive, List<List<String>> prompts) {
		ChatClient client = client(prompt -> {
			prompts.add(prompt.getInstructions().stream().skip(1).map(Message::getText).toList());
			String response = switch (prompts.size()) {
				case 1 -> "Saved answer";
				case 2 -> "Follow-up answer";
				default -> "Fresh answer";
			};
			boolean fast = prompts.size() == 2;
			ChatResponse usageChunk = fast ? usageChunk("mock-fast", 150, 30) : usageChunk("mock-local", 100, 20);
			return Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage(response)))),
					usageChunk, usageChunk, new ChatResponse(List.of()));
		});
		ChatService chat = chatService(archive, client, client);
		chat.setForcedModel(ModelType.LOCAL);
		return chat;
	}

	private ChatService chatService(SessionHistory archive, ChatClient local, ChatClient cloud) {
		return chatService(archive, local, cloud, null);
	}

	private ChatService chatService(SessionHistory archive, ChatClient local, ChatClient cloud, ChatClient strong) {
		MemoryService memory = new MemoryService(directory.resolve("memory.md").toString(), false);
		ModelRouter router = new ModelRouter(null, 0.41, 0.56, new RouterProperties());
		PathGuard guard = new PathGuard(directory.toString());
		return new ChatService(local, cloud, strong, router, memory, archive, new ToolCatalog(new DateTimeTools(),
				new FileTools(guard, null, ""), new SystemTools(guard, null), new WebSearchTools(""), List.of()));
	}

	private static List<String> toolNames(Prompt prompt) {
		ToolCallingChatOptions options = (ToolCallingChatOptions) prompt.getOptions();
		return options.getToolCallbacks().stream().map(tool -> tool.getToolDefinition().name()).toList();
	}

	private static Flux<ChatResponse> toolCall(String id, String name, String arguments) {
		var action = AssistantMessage.builder()
				.toolCalls(List.of(new AssistantMessage.ToolCall(id, "function", name, arguments))).build();
		return Flux.just(new ChatResponse(List.of(new Generation(action))));
	}

	private static ChatResponse usageChunk(String model, int input, int output) {
		return new ChatResponse(List.of(), ChatResponseMetadata.builder().model(model)
				.usage(new DefaultUsage(input, output)).build());
	}

	private static ChatClient client(Function<Prompt, Flux<ChatResponse>> stream) {
		return ChatClient.create(new ChatModel() {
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
				return stream.apply(prompt);
			}
		});
	}
}
