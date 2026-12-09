package com.chatbot.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import org.jline.reader.UserInterruptException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;

import com.chatbot.router.ModelType;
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
import com.fasterxml.jackson.databind.ObjectMapper;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

class InteractiveChatTest {

	@TempDir
	Path directory;

	@Test
	void aStaleApprovalCommandCannotAnswerADifferentRequest() {
		TestConsole console = new TestConsole();
		UUID closed = UUID.randomUUID();
		UUID pending = UUID.randomUUID();
		AtomicInteger decisions = new AtomicInteger();
		console.showSharedApproval(closed, "First action", approved -> true);
		console.showSharedApproval(pending, "Second action", approved -> decisions.incrementAndGet() == 1);
		console.finishSharedApproval(closed, false);

		assertTrue(console.answerApproval("approve " + closed));
		assertTrue(console.answerApproval("approve"));
		assertEquals(0, decisions.get());
		assertTrue(console.answerApproval("approve " + pending));
		assertEquals(1, decisions.get());
	}

	@Test
	void displaysTheBrowserTurnLiveAndKeepsQueuedTerminalMessagesInTheirOriginalChat() throws Exception {
		TestConsole console = new TestConsole();
		Sinks.One<ChatResponse> tail = Sinks.one();
		ChatService chat = chat(console, prompt -> prompt.getUserMessage().getText().equals("From browser")
				? answer("Browser partial\n").concatWith(tail.asMono())
				: answer(prompt.getUserMessage().getText().equals("Fresh prompt") ? "Fresh reply" : "Old terminal reply"));
		try (TerminalRun ignored = run(chat, console)) {
			assertTrue(console.ready.await(5, TimeUnit.SECONDS));
			UUID original = chat.createWorkspaceSession();
			console.awaitNotice("New chat selected from the browser.");
			chat.submitMessage(original, "From browser");
			console.awaitNotice("Message from the browser");
			console.awaitOutput("Browser partial");

			console.send("From terminal");
			long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
			while (chat.sessionRuns(original).size() < 2 && System.nanoTime() < deadline) {
				Thread.sleep(20);
			}
			assertEquals(2, chat.sessionRuns(original).size());
			console.send("Queued in original");
			console.awaitNotice("Queued 1 request.");
			UUID next = chat.createWorkspaceSession();
			assertEquals(next, chat.activeSessionId());
			assertEquals(2, console.resets.get());
			assertTrue(chat.sessionTurns(next).isEmpty());
			tail.tryEmitEmpty();

			console.send("Fresh prompt");
			assertFalse(console.awaitOutput("Fresh reply").contains("Old terminal reply"));
			assertEquals(List.of("From browser", "From terminal", "Queued in original"),
					chat.sessionTurns(original).stream().map(SessionHistory.Turn::user).toList());
			assertEquals(List.of("Fresh prompt"), chat.sessionTurns(next).stream().map(SessionHistory.Turn::user).toList());
		} finally {
			tail.tryEmitEmpty();
		}
	}

	@Test
	void replacingTheTerminalTranscriptDuringAStreamKeepsTheOldReplyInItsSavedChat() throws Exception {
		TestConsole console = new TestConsole();
		Sinks.One<ChatResponse> tail = Sinks.one();
		ChatService chat = chat(console, prompt -> prompt.getUserMessage().getText().equals("Old prompt")
				? answer("Old partial\n").concatWith(tail.asMono()) : answer("New reply"));
		try (TerminalRun ignored = run(chat, console)) {
			UUID old = chat.activeSessionId();
			console.send("Old prompt");
			console.awaitOutput("Old partial");

			UUID next = chat.createWorkspaceSession();
			assertEquals(1, console.resets.get());
			assertTrue(chat.sessionTurns(next).isEmpty());
			tail.tryEmitValue(new ChatResponse(List.of(new Generation(new AssistantMessage("Old tail")))));
			console.send("New prompt");
			assertFalse(console.awaitOutput("New reply").contains("Old tail"));
			assertEquals("Old partial\nOld tail", chat.sessionTurns(old).getFirst().assistant());
			assertTrue(chat.listSessions().stream().anyMatch(session -> session.id().equals(old)));
		} finally {
			tail.tryEmitEmpty();
		}
	}

	@Test
	void plainCorrectionRedirectsBeforeAnAlreadyQueuedTask() throws Exception {
		TestConsole console = new TestConsole();
		BlockingQueue<String> requests = new LinkedBlockingQueue<>();
		CountDownLatch cancelled = new CountDownLatch(1);
		ChatService chat = chat(console, prompt -> {
			String message = prompt.getUserMessage().getText();
			requests.add(message);
			return message.equals("Compare databases") ? Flux.<ChatResponse>never().doOnCancel(cancelled::countDown)
					: answer("Finished");
		});

		try (TerminalRun ignored = run(chat, console)) {
			console.send("Compare databases");
			assertEquals("Compare databases", next(requests));
			console.send("Write the migration notes");
			console.awaitNotice("Queued 1 request.");
			console.send("Actually, focus on SQLite");
			assertTrue(cancelled.await(5, TimeUnit.SECONDS));

			String redirected = "Compare databases\n\nUpdated direction:\nActually, focus on SQLite";
			assertEquals(redirected, next(requests));
			assertEquals("Write the migration notes", next(requests));
			assertEquals(List.of(redirected, "Write the migration notes"),
					chat.sessionTurns().stream().map(SessionHistory.Turn::user).toList());
		}
	}

	@Test
	void ctrlCStopsTheStreamAndLetsTheNextRequestRun() throws Exception {
		TestConsole console = new TestConsole();
		BlockingQueue<String> requests = new LinkedBlockingQueue<>();
		CountDownLatch cancelled = new CountDownLatch(1);
		ChatService chat = chat(console, prompt -> {
			String message = prompt.getUserMessage().getText();
			requests.add(message);
			return message.equals("Slow task")
					? answer("Partial reply ").concatWith(Flux.<ChatResponse>never()).doOnCancel(cancelled::countDown)
					: answer("Finished");
		});

		try (TerminalRun ignored = run(chat, console)) {
			console.send("Slow task");
			assertEquals("Slow task", next(requests));
			console.send("Next: write a summary");
			console.awaitNotice("Queued 1 request.");
			console.send(new UserInterruptException(""));
			assertTrue(cancelled.await(5, TimeUnit.SECONDS));
			console.awaitNotice("Generation stopped.");
			assertEquals("Next: write a summary", next(requests));
			assertEquals(List.of("Next: write a summary"),
					chat.sessionTurns().stream().map(SessionHistory.Turn::user).toList());
		}
	}

	@Test
	void displaysToolArgumentsAndResultsAroundApprovalBeforeShowingCompletion() throws Exception {
		Path file = Files.writeString(directory.resolve("note.txt"), "original");
		String arguments = new ObjectMapper().writeValueAsString(Map.of("path", file.toString(), "content", "updated"));
		TestConsole console = new TestConsole();
		ChatService chat = chat(console, prompt -> prompt.getInstructions().getLast() instanceof ToolResponseMessage
				? answer("Updated the note.")
				: answer("I’ll update the note.").concatWith(toolCall("replace", "replaceFile", arguments)));
		try (TerminalRun ignored = run(chat, console)) {
			console.send("Update the note");
			String beforeApproval = console.awaitOutput("Waiting for approval");
			assertTrue(beforeApproval.contains("Tool call · replaceFile"), beforeApproval);
			assertTrue(beforeApproval.contains(arguments), beforeApproval);
			assertTrue(beforeApproval.contains("I’ll update the note.\n"), beforeApproval);
			assertFalse(beforeApproval.contains("Completed"), beforeApproval);
			console.awaitNotice("Approval needed");
			var pending = chat.sessionRuns(chat.activeSessionId()).getFirst();
			assertEquals("WAITING_FOR_APPROVAL", pending.status().name());
			assertEquals("REQUESTED", pending.tools().getFirst().status().name());

			console.send("approve");
			String afterApproval = console.awaitOutput("✓ Completed");
			assertTrue(afterApproval.contains("Tool result · replaceFile"), afterApproval);
			assertTrue(afterApproval.contains("Updated the note."), afterApproval);
			assertEquals("updated", Files.readString(file));
			assertEquals("COMPLETED", chat.runStatus(pending.id()).status().name());
		}
	}

	@Test
	void aSilentModelRoundAfterAToolFailsAndReleasesTheNextRequest() throws Exception {
		TestConsole console = new TestConsole();
		ChatService chat = chat(console, prompt -> {
			if (prompt.getUserMessage().getText().equals("Next request")) return answer("Next reply");
			if (prompt.getInstructions().getLast() instanceof ToolResponseMessage) return Flux.never();
			return toolCall("search", "search_available_tools", "{\"query\":\"date\"}");
		}, Duration.ofMillis(500));
		try (TerminalRun ignored = run(chat, console)) {
			console.send("Find a date tool");
			String failed = console.awaitOutput("The model timed out");
			assertTrue(failed.contains("Tool call · search_available_tools"), failed);
			assertTrue(failed.contains("Tool result · search_available_tools"), failed);
			assertFalse(failed.contains("✓ Completed"), failed);
			assertEquals("FAILED", chat.sessionRuns(chat.activeSessionId()).getFirst().status().name());

			console.send("Next request");
			assertTrue(console.awaitOutput("✓ Completed").contains("Next reply"));
		}
	}

	@Test
	void steeringDuringApprovalCancelsTheActionAndUsesOnlyTheNewInstruction() throws Exception {
		Path file = Files.writeString(directory.resolve("note.txt"), "keep this");
		String arguments = new ObjectMapper().writeValueAsString(Map.of("path", file.toString()));
		TestConsole console = new TestConsole();
		BlockingQueue<String> requests = new LinkedBlockingQueue<>();
		ChatService chat = chat(console, prompt -> {
			String message = prompt.getUserMessage().getText();
			if (prompt.getInstructions().getLast() instanceof ToolResponseMessage result) {
				if (result.getResponses().getFirst().name().equals("load_tools")) {
					return toolCall("delete", "deleteFile", arguments);
				}
				return answer("Approval finished");
			}
			requests.add(message);
			if (message.equals("Delete the note")) {
				return toolCall("load", "load_tools", "{\"toolNames\":[\"deleteFile\"]}");
			}
			return answer("Finished");
		});

		try (TerminalRun ignored = run(chat, console)) {
			console.send("Delete the note");
			assertEquals("Delete the note", next(requests));
			console.awaitNotice("Approval needed");
			console.send("Write a summary");
			console.awaitNotice("Queued 1 request.");
			assertEquals("keep this", Files.readString(file));

			console.send("Actually, explain what the note contains");
			assertEquals("Actually, explain what the note contains", next(requests));
			assertEquals("Write a summary", next(requests));
			assertEquals(2, chat.sessionTurns().size());
			assertEquals("keep this", Files.readString(file));
		}
	}

	private static Flux<ChatResponse> toolCall(String id, String name, String arguments) {
		var action = AssistantMessage.builder()
				.toolCalls(List.of(new AssistantMessage.ToolCall(id, "function", name, arguments))).build();
		return Flux.just(new ChatResponse(List.of(new Generation(action))));
	}

	private ChatService chat(TestConsole console, Function<Prompt, Flux<ChatResponse>> replies) throws Exception {
		return chat(console, replies, Duration.ofMinutes(2));
	}

	private ChatService chat(TestConsole console, Function<Prompt, Flux<ChatResponse>> replies, Duration timeout)
			throws Exception {
		ChatClient local = ChatClient.create(new ChatModel() {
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
				return Flux.defer(() -> replies.apply(prompt));
			}
		});
		PathGuard guard = new PathGuard(directory.toString());
		Path trash = Files.createDirectory(directory.resolve("trash"));
		ActionConfirmer confirmer = new ActionConfirmer(console);
		MemoryService memory = new MemoryService(directory.resolve("memory.md").toString(), false);
		SessionHistory archive = new SessionHistory(directory.resolve("sessions").toString());
		ChatService chat = new ChatService(local, null, null, null, memory, archive, new ToolCatalog(new DateTimeTools(),
				new FileTools(guard, confirmer, trash.toString()), new SystemTools(guard, confirmer), new WebSearchTools(""),
				List.of()), timeout);
		chat.setForcedModel(ModelType.LOCAL);
		return chat;
	}

	private static Flux<ChatResponse> answer(String text) {
		return Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage(text)))));
	}

	private static String next(BlockingQueue<String> requests) throws InterruptedException {
		String result = requests.poll(5, TimeUnit.SECONDS);
		assertNotNull(result, "Timed out waiting for terminal activity");
		return result;
	}

	private static TerminalRun run(ChatService chat, TestConsole console) {
		TerminalChat terminal = new TerminalChat(chat, console, null, null, null, false);
		return new TerminalRun(console, Thread.startVirtualThread(terminal::run));
	}

	private record TerminalRun(TestConsole console, Thread thread) implements AutoCloseable {
		@Override
		public void close() throws InterruptedException {
			console.send("/exit");
			assertTrue(thread.join(Duration.ofSeconds(5)), "Terminal did not stop");
		}
	}

	private static final class TestConsole extends ConsoleInput {
		private final BlockingQueue<Object> input = new LinkedBlockingQueue<>();
		private final BlockingQueue<String> notices = new LinkedBlockingQueue<>();
		private final BlockingQueue<String> output = new LinkedBlockingQueue<>();
		private final CountDownLatch ready = new CountDownLatch(1);
		private final AtomicInteger resets = new AtomicInteger();

		TestConsole() {
			super(InputStream.nullInputStream());
		}

		void send(Object line) {
			input.add(line);
		}

		void awaitNotice(String text) throws InterruptedException {
			while (!next(notices).contains(text)) {
				// Other status messages can arrive before the requested one.
			}
		}

		String awaitOutput(String text) throws InterruptedException {
			StringBuilder buffer = new StringBuilder();
			while (buffer.indexOf(text) < 0) {
				buffer.append(next(output));
			}
			return buffer.toString();
		}

		@Override
		boolean openInteractive() {
			return true;
		}

		@Override
		public boolean hasLineEditor() {
			return true;
		}

		@Override
		void print(String text) {
			output.add(text);
		}

		@Override
		boolean printAbove(String text) {
			notices.add(text);
			return true;
		}

		@Override
		synchronized void resetTranscript() {
			output.clear();
			resets.incrementAndGet();
		}

		@Override
		String readChatLine(String prompt) {
			ready.countDown();
			try {
				Object line = input.take();
				if (line instanceof UserInterruptException exception) {
					throw exception;
				}
				return (String) line;
			} catch (InterruptedException exception) {
				Thread.currentThread().interrupt();
				return null;
			}
		}
	}
}
