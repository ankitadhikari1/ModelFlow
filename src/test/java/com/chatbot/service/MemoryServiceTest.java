package com.chatbot.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.web.client.RestClient;

import com.chatbot.dto.ModelDecision;
import com.chatbot.router.LayaDecisionClient;

class MemoryServiceTest {

	@TempDir
	Path tempDir;

	@Test
	void savesRewrittenFactWhenLayaApproves() throws Exception {
		ChatClient localClient = stubLocalClient("Name is Ankit");
		StubLayaClient layaClient = new StubLayaClient(
				new ModelDecision("SAVE", Map.of("SAVE", 0.85, "SKIP", 0.15), 0.85, "laya"));

		Path memoryFile = tempDir.resolve("memory/memory.md");
		MemoryService service = new MemoryService(localClient, layaClient, memoryFile.toString(), 0.5, true);

		service.processMessage("Hey, my name is Ankit by the way.");

		assertEquals(1, layaClient.memoryCalls.get());
		assertEquals("Hey, my name is Ankit by the way.", layaClient.lastMessage);
		assertTrue(Files.exists(memoryFile));
		assertEquals("- Name is Ankit\n", Files.readString(memoryFile));
		assertEquals("- Name is Ankit", service.loadMemory());
	}

	@Test
	void checksTheOriginalMessageEvenWhenTheRewriteSoundsPermanent() {
		ChatClient localClient = stubLocalClient("Prefers short answers");
		StubLayaClient layaClient = new StubLayaClient(
				new ModelDecision("SKIP", Map.of("SAVE", 0.2, "SKIP", 0.8), 0.8, "laya"));

		Path memoryFile = tempDir.resolve("memory/memory.md");
		MemoryService service = new MemoryService(localClient, layaClient, memoryFile.toString(), 0.5, true);

		String message = "I prefer short answers for this one.";
		service.processMessage(message);

		assertEquals(1, layaClient.memoryCalls.get());
		assertEquals(message, layaClient.lastMessage);
		assertFalse(Files.exists(memoryFile));
		assertEquals("", service.loadMemory());
	}

	@ParameterizedTest
	@ValueSource(strings = {"NONE", "NOTE: NONE.", "", "No durable facts to save.", "NOTE: Prefers tabs\nUses Java",
			"NOTE: A response with more than twelve words is too long to be a memory note"})
	void skipsRejectedOrMalformedNotesEvenForExplicitRequests(String reply) {
		StubLayaClient layaClient = new StubLayaClient(null);
		Path memoryFile = tempDir.resolve("memory.md");
		MemoryService service = new MemoryService(stubLocalClient(() -> reply), layaClient, memoryFile.toString(), 0.5, true);

		service.processMessage("Remember that I prefer tabs.");
		service.processMessage("I prefer tabs.");

		assertEquals(0, layaClient.memoryCalls.get());
		assertFalse(Files.exists(memoryFile));
	}

	@Test
	void skipsBothSavePathsWhenExtractionFails() {
		ChatClient localClient = stubLocalClient(() -> {
			throw new IllegalStateException("Local model unavailable");
		});
		StubLayaClient layaClient = new StubLayaClient(
				new ModelDecision("SAVE", Map.of("SAVE", 0.95), 0.95, "laya"));
		Path memoryFile = tempDir.resolve("memory.md");
		MemoryService service = new MemoryService(localClient, layaClient, memoryFile.toString(), 0.5, true);

		service.processMessage("Remember that I prefer tabs.");
		service.processMessage("I prefer tabs.");

		assertEquals(0, layaClient.memoryCalls.get());
		assertFalse(Files.exists(memoryFile));
	}

	@Test
	void requiresASaveScoreAtOrAboveTheThreshold() {
		Path memoryFile = tempDir.resolve("memory.md");
		List<ModelDecision> decisions = List.of(
				new ModelDecision("SAVE", Map.of(), 0.99, "laya"),
				new ModelDecision("SAVE", Map.of("SAVE", 0.56), 0.56, "laya"),
				new ModelDecision("SKIP", Map.of("SAVE", 0.9), 0.9, "laya"));

		for (ModelDecision decision : decisions) {
			MemoryService service = new MemoryService(stubLocalClient("Prefers tabs"),
					new StubLayaClient(decision), memoryFile.toString(), 0.7, true);

			service.processMessage("I prefer tabs.");

			assertFalse(Files.exists(memoryFile));
		}
	}

	@ParameterizedTest
	@ValueSource(strings = {"Remember me?", "Remember", "Save this file as notes.txt"})
	void ordinaryRequestsDoNotBypassLaya(String message) {
		assertFalse(MemoryService.isExplicitRemember(message));
	}

	@Test
	void explicitRememberSavesCompactRewriteWithoutAskingLaya() throws Exception {
		ChatClient localClient = stubLocalClient("Prefers tabs over spaces");
		StubLayaClient layaClient = new StubLayaClient(
				new ModelDecision("SKIP", Map.of("SAVE", 0.0, "SKIP", 1.0), 1.0, "laya"));

		Path memoryFile = tempDir.resolve("memory/memory.md");
		MemoryService service = new MemoryService(localClient, layaClient, memoryFile.toString(), 0.5, true);

		service.processMessage("Please remember that I always prefer tabs over spaces in Java.");

		assertEquals(0, layaClient.memoryCalls.get());
		assertEquals("- Prefers tabs over spaces\n", Files.readString(memoryFile));
	}

	@Test
	void deduplicatesExistingMemoryEntries() throws Exception {
		ChatClient localClient = stubLocalClient("Uses MacBook Air");
		StubLayaClient layaClient = new StubLayaClient(
				new ModelDecision("SAVE", Map.of("SAVE", 0.9, "SKIP", 0.1), 0.9, "laya"));

		Path memoryFile = tempDir.resolve("memory/memory.md");
		MemoryService service = new MemoryService(localClient, layaClient, memoryFile.toString(), 0.5, true);
		AtomicInteger notifications = new AtomicInteger();
		service.setOnSaved(note -> notifications.incrementAndGet());

		service.processMessage("I use a MacBook Air");
		service.processMessage("I use a MacBook Air");

		assertEquals(1, notifications.get());
		assertEquals("- Uses MacBook Air\n", Files.readString(memoryFile));
	}

	private static ChatClient stubLocalClient(String reply) {
		return stubLocalClient(() -> "NOTE: " + reply);
	}

	private static ChatClient stubLocalClient(Supplier<String> reply) {
		ChatModel model = new ChatModel() {
			@Override
			public ChatResponse call(Prompt prompt) {
				return new ChatResponse(List.of(new Generation(new AssistantMessage(reply.get()))));
			}
		};
		return ChatClient.create(model);
	}

	private static final class StubLayaClient extends LayaDecisionClient {

		private final ModelDecision decision;
		private final AtomicInteger memoryCalls = new AtomicInteger();
		private String lastMessage;

		StubLayaClient(ModelDecision decision) {
			super(RestClient.builder(), "http://localhost:8001");
			this.decision = decision;
		}

		@Override
		public ModelDecision decideMemory(String message) {
			memoryCalls.incrementAndGet();
			lastMessage = message;
			return decision;
		}
	}
}
