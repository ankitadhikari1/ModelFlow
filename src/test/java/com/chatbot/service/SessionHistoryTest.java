package com.chatbot.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
import java.util.UUID;
import java.util.function.Function;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;

import com.chatbot.cli.ConsoleInput;
import com.chatbot.cli.TerminalChat;
import com.chatbot.router.ModelRouter;
import com.chatbot.router.ModelType;
import com.chatbot.router.RouterProperties;
import com.chatbot.tools.DateTimeTools;
import com.chatbot.tools.FileTools;
import com.chatbot.tools.SystemTools;
import com.chatbot.tools.WebSearchTools;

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
		ConsoleInput input = new ConsoleInput(new ByteArrayInputStream(commands.getBytes(StandardCharsets.UTF_8)));
		TerminalChat terminal = new TerminalChat(reopened, null, input, null, null, null, false);

		ByteArrayOutputStream output = new ByteArrayOutputStream();
		PrintStream original = System.out;
		try (PrintStream captured = new PrintStream(output, true, StandardCharsets.UTF_8)) {
			System.setOut(captured);
			terminal.run();
		} finally {
			System.setOut(original);
		}

		String terminalText = output.toString(StandardCharsets.UTF_8).replaceAll("\u001B\\[[;\\d]*[mK]", "");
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
		archive.save(id, List.of(first, second));
		assertThrows(IOException.class, () -> archive.save(id, List.of(first, stale)));
		assertEquals(List.of(first, second), archive.load(id.toString()).turns());
	}

	@Test
	void fallbackKeepsReportedUsageUnderTheModelThatProducedIt() throws IOException {
		SessionHistory archive = new SessionHistory(directory.toString());
		ChatClient local = client(prompt -> Flux.just(
				new ChatResponse(List.of(new Generation(new AssistantMessage("Local answer")))),
				usageChunk("mock-local", 60, 12)));
		ChatClient cloud = client(prompt -> Flux.concat(Flux.just(usageChunk("mock-fast", 25, 3)),
				Flux.error(new IllegalStateException("Simulated provider failure"))));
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
		MemoryService memory = new MemoryService(null, null, directory.resolve("memory.md").toString(), 0.5, false);
		ModelRouter router = new ModelRouter(null, 0.41, 0.56, new RouterProperties());
		return new ChatService(local, cloud, null, router, memory, archive, new DateTimeTools(),
				new FileTools(null, null, ""), new SystemTools(null, null), new WebSearchTools(""));
	}

	private static ChatResponse usageChunk(String model, int input, int output) {
		return new ChatResponse(List.of(), ChatResponseMetadata.builder().model(model)
				.usage(new DefaultUsage(input, output)).build());
	}

	private static ChatClient client(Function<Prompt, Flux<ChatResponse>> stream) {
		return ChatClient.create(new ChatModel() {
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
