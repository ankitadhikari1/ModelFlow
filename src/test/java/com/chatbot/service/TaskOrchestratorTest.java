package com.chatbot.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;

import com.chatbot.cli.ConsoleInput;
import com.chatbot.cli.TerminalChat;
import com.chatbot.router.ModelType;
import com.chatbot.tools.DateTimeTools;
import com.chatbot.tools.FileTools;
import com.chatbot.tools.SystemTools;
import com.chatbot.tools.ToolCatalog;
import com.chatbot.tools.WebSearchTools;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

class TaskOrchestratorTest {

	@TempDir
	Path directory;

	@Test
	void teamCommandRunsWorkersConcurrentlyAndSavesOnlyTheFinalAnswer() throws Exception {
		String task = "Compare storage choices";
		CountDownLatch started = new CountDownLatch(2);
		SessionHistory archive = new SessionHistory(directory.resolve("sessions").toString());
		ChatService chat = chatService(archive, prompt -> {
			String request = prompt.getUserMessage().getText();
			if (request.equals(task)) {
				return answer("[\"Compare setup\", \"Compare backups\"]");
			}
			if (request.equals("Compare setup") || request.equals("Compare backups")) {
				return Mono.fromCallable(() -> {
					started.countDown();
					if (!started.await(5, TimeUnit.SECONDS)) {
						throw new IllegalStateException("Workers did not overlap");
					}
					if (request.equals("Compare backups")) {
						throw new IllegalStateException("Simulated provider failure");
					}
					return response("SQLite needs no server.");
				}).flux();
			}

			assertTrue(request.contains("SQLite needs no server."));
			assertTrue(request.contains("\"assignment\":\"Compare backups\",\"result\":null"));
			assertTrue(request.endsWith(task));
			return answer("Combined answer");
		});

		String commands = "/team " + task + "\n/exit\n";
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

		String terminalText = output.toString(StandardCharsets.UTF_8).replaceAll("\u001B\\[[;\\d]*[mK]", "");
		assertTrue(terminalText.contains("Running 2 subagents in parallel"), terminalText);
		assertTrue(terminalText.contains("1 of 2 subagents completed"), terminalText);
		assertTrue(terminalText.contains("Combined answer"), terminalText);
		assertFalse(terminalText.contains("SQLite needs no server."), terminalText);
		String id = archive.list().getFirst().id().toString();
		SessionHistory.Turn turn = archive.load(id).turns().getFirst();
		assertEquals(task, turn.user());
		assertEquals("Combined answer", turn.assistant());
		assertEquals(ModelType.LOCAL, turn.model());
		assertEquals(4, turn.usage().size());
		assertEquals(1, turn.usage().stream().filter(stream -> !stream.completed()).count());
		assertEquals(45, turn.usage().stream().mapToLong(ModelUsage::totalTokens).sum());
		assertTrue(terminalText.contains("30 in / 15 out / 45 tokens (partial)"), terminalText);
	}

	@Test
	void invalidPlanFallsBackToTheOriginalRequest() {
		List<String> progress = new ArrayList<>();
		SessionHistory archive = new SessionHistory(directory.resolve("sessions").toString());
		ChatService chat = chatService(archive, prompt -> {
			assertEquals("Give me an overview", prompt.getUserMessage().getText());
			return answer(prompt.getSystemMessage().getText().contains("Divide the user's latest request")
					? "invalid plan"
					: "Direct answer");
		});

		ChatService.ChatResult result = chat.chatWithSubagents("Give me an overview", model -> {}, token -> {},
				token -> {}, progress::add);

		assertEquals("Direct answer", result.response());
		assertEquals(List.of("Planning subtasks…", "Planning failed. Answering directly."), progress);
	}

	private ChatService chatService(SessionHistory archive, Function<Prompt, Flux<ChatResponse>> stream) {
		ChatClient client = ChatClient.create(new ChatModel() {
			@Override
			public ChatResponse call(Prompt prompt) {
				throw new UnsupportedOperationException("Expected streaming");
			}

			@Override
			public Flux<ChatResponse> stream(Prompt prompt) {
				return stream.apply(prompt);
			}
		});
		MemoryService memory = new MemoryService(directory.resolve("memory.md").toString(), false);
		ChatService chat = new ChatService(client, null, null, null, memory, archive, new ToolCatalog(new DateTimeTools(),
				new FileTools(null, null, ""), new SystemTools(null, null), new WebSearchTools(""), List.of()));
		chat.setForcedModel(ModelType.LOCAL);
		return chat;
	}

	private static Flux<ChatResponse> answer(String text) {
		return Flux.just(response(text));
	}

	private static ChatResponse response(String text) {
		return new ChatResponse(List.of(new Generation(new AssistantMessage(text))),
				ChatResponseMetadata.builder().model("mock-local").usage(new DefaultUsage(10, 5)).build());
	}
}
