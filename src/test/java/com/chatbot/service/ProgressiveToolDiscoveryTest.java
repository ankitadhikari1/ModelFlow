package com.chatbot.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;

import com.chatbot.router.ModelType;
import com.chatbot.tools.DateTimeTools;
import com.chatbot.tools.FileTools;
import com.chatbot.tools.PathGuard;
import com.chatbot.tools.SystemTools;
import com.chatbot.tools.ToolCatalog;
import com.chatbot.tools.WebSearchTools;
import com.fasterxml.jackson.databind.ObjectMapper;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

class ProgressiveToolDiscoveryTest {

	private static final Set<String> STARTING = Set.of("search_available_tools", "get_tool_details", "load_tools",
			"findFiles", "readTextFile", "createFile", "editFile", "appendToFile", "replaceFile");
	private static final ObjectMapper JSON = new ObjectMapper();

	@TempDir
	Path directory;

	@Test
	void mistakenModelToolLookupReportsActiveTierThenARealEditRuns() throws Exception {
		Path file = Files.writeString(directory.resolve("calculator.js"), "return a - b;");
		String edit = JSON.writeValueAsString(Map.of("path", file.toString(), "oldText", "a - b", "newText", "a + b"));
		AtomicInteger rounds = new AtomicInteger();
		var chat = service(prompt -> switch (rounds.getAndIncrement()) {
			case 0 -> calls(call("lookup", "load_tools", "{\"toolNames\":[\"cloud_model\"]}"));
			case 1 -> {
				assertTrue(results(prompt).getFirst().responseData().contains("already selected LOCAL"));
				yield calls(call("edit", "editFile", edit));
			}
			default -> answer("Corrected addition.");
		});
		chat.chat("Fix the calculator", model -> {}, token -> {}, token -> {});
		assertEquals("return a + b;", Files.readString(file));
		assertEquals(3, rounds.get());
	}

	@Test
	void createsThreeNewProjectFilesInOneToolRoundWithoutShellApproval() throws Exception {
		Path project = directory.resolve("Project One");
		String[] names = {"index.html", "style.css", "script.js"};
		String[] bodies = {"<title>Calculator</title>", "body { margin: 0; }", "const sum = (a,b) => a+b;"};
		ToolCall[] writes = new ToolCall[names.length];
		for (int i = 0; i < names.length; i++) {
			String args = JSON.writeValueAsString(Map.of("path", project.resolve(names[i]).toString(), "content", bodies[i]));
			writes[i] = call("file" + i, i == 0 ? "replaceFile" : "createFile", args);
		}
		var service = service(prompt -> prompt.getInstructions().getLast() instanceof ToolResponseMessage
				? answer("Created three files.") : calls(writes));
		var result = service.chat("Build the project", model -> {}, token -> {}, token -> {});
		assertEquals(3, result.fileChanges().size());
		for (int i = 0; i < names.length; i++) assertEquals(bodies[i], Files.readString(project.resolve(names[i])));
	}

	@Test
	void loadsAndExecutesDecimalArithmeticThroughTheCatalog() {
		AtomicInteger rounds = new AtomicInteger();
		var service = service(prompt -> switch (rounds.getAndIncrement()) {
			case 0 -> calls(call("load", "load_tools", "{\"toolNames\":[\"calculate\"]}"));
			case 1 -> calls(call("sum", "calculate", "{\"left\":\"0.1\",\"operation\":\"add\",\"right\":\"0.2\"}"));
			default -> {
				assertTrue(results(prompt).getLast().responseData().contains("0.3"));
				yield answer("0.3");
			}
		});
		assertEquals("0.3", service.chat("Add decimals", model -> {}, token -> {}, token -> {}).response());
	}

	@Test
	void failedWriteFollowedByAPromiseDoesNotCompleteTheRun() throws Exception {
		Path parent = Files.writeString(directory.resolve("occupied"), "original");
		String input = JSON.writeValueAsString(Map.of("path", parent.resolve("index.html").toString(), "content", "page"));
		ChatService service = service(prompt -> prompt.getInstructions().getLast() instanceof ToolResponseMessage
				? answer("Let me create the file instead.") : calls(call("write", "createFile", input)));
		assertThrows(IllegalStateException.class,
				() -> service.chat("Create a page", model -> {}, token -> {}, token -> {}));
		var run = service.sessionRuns(service.activeSessionId()).getFirst();
		assertEquals(ChatRun.Status.FAILED, run.status());
		assertEquals(ToolActivity.Status.FAILED, run.tools().getFirst().status());
		assertEquals("original", Files.readString(parent));
	}

	@Test
	void exactSearchStagesDateToolWithoutAnExtraLoadRound() {
		AtomicInteger rounds = new AtomicInteger();
		ChatService service = service(prompt -> switch (rounds.getAndIncrement()) {
			case 0 -> {
				assertFalse(names(prompt).contains("daysBetween"));
				yield calls(call("search", "search_available_tools", "{\"query\":\"daysBetween\"}"));
			}
			case 1 -> {
				assertTrue(names(prompt).contains("daysBetween"));
				yield calls(call("days", "daysBetween", "{\"startDate\":\"2024-03-01\",\"endDate\":\"2024-02-28\"}"));
			}
			default -> {
				assertTrue(results(prompt).getLast().responseData().contains("-2"));
				yield answer("Two days earlier.");
			}
		});
		assertEquals("Two days earlier.", service.chat("Count days", model -> {}, token -> {}, token -> {}).response());
		assertEquals(3, rounds.get());
	}

	@Test
	void loadsToolsInLaterRoundsAndResetsTheNextTurn() throws Exception {
		Path file = Files.writeString(directory.resolve("Auth.java"), "class Auth {\n  String token = issue();\n}\n");
		Path hidden = Files.createDirectory(directory.resolve(".private"));
		Files.writeString(hidden.resolve("Hidden.java"), "String token = hidden();");
		Files.writeString(directory.resolve("ignored.txt"), "String token = ignored();");
		String search = JSON.writeValueAsString(Map.of("query", "String token", "folder", directory.toString(),
				"fileGlob", "*.java"));
		String read = JSON.writeValueAsString(Map.of("path", file.toString(), "startLine", 2, "endLine", 2));
		AtomicInteger rounds = new AtomicInteger();
		ChatService service = service(prompt -> switch (rounds.getAndIncrement()) {
			case 0 -> {
				assertEquals(STARTING, names(prompt));
				yield calls(call("discover", "search_available_tools",
						"{\"query\":\"find Java method references across the project\",\"category\":\"CODE_SEARCH\"}"));
			}
			case 1 -> {
				assertEquals(STARTING, names(prompt));
				assertTrue(results(prompt).getFirst().responseData().contains("searchCode"));
				yield calls(call("load-search", "load_tools", "{\"toolNames\":[\"searchCode\"]}"),
						call("too-early", "searchCode", search));
			}
			case 2 -> {
				assertEquals(withTools("searchCode"), names(prompt));
				var early = results(prompt).getLast();
				assertEquals("too-early", early.id());
				assertTrue(early.responseData().contains("unavailable in this round"));
				yield calls(call("find-token", "searchCode", search));
			}
			case 3 -> {
				var found = results(prompt).getFirst();
				assertEquals("find-token", found.id());
				assertTrue(found.responseData().contains("Auth.java:2:"));
				assertFalse(found.responseData().contains("Hidden.java"));
				assertFalse(found.responseData().contains("ignored.txt"));
				yield calls(call("load-read", "load_tools", "{\"toolNames\":[\"readFileLines\"]}"));
			}
			case 4 -> {
				assertTrue(names(prompt).containsAll(Set.of("searchCode", "readFileLines")));
				assertEquals(STARTING.size() + 2, names(prompt).size());
				yield calls(call("read-lines", "readFileLines", read));
			}
			case 5 -> {
				var lines = results(prompt).getFirst();
				assertEquals("read-lines", lines.id());
				assertTrue(lines.responseData().contains("2:   String token = issue();"));
				yield answer("Auth calls issue().");
			}
			case 6 -> {
				assertEquals(STARTING, names(prompt));
				assertTrue(prompt.getInstructions().stream().noneMatch(ToolResponseMessage.class::isInstance));
				yield answer("Fresh tool selection.");
			}
			default -> throw new AssertionError("Unexpected model round");
		});

		assertEquals("Auth calls issue().", service.chat("Find the token", model -> {}, token -> {}, token -> {}).response());
		assertEquals("Fresh tool selection.", service.chat("Follow-up", model -> {}, token -> {}, token -> {}).response());
		assertEquals(7, rounds.get());
	}

	@Test
	void appendsToAnExistingFileOnTheFirstRoundAndRecordsThePatch() throws Exception {
		Path file = Files.writeString(directory.resolve("hello.cpp"), "// original\n");
		String input = JSON.writeValueAsString(Map.of("path", file.toString(), "content", "// added\n"));
		ChatService service = service(prompt -> {
			if (prompt.getInstructions().getLast() instanceof ToolResponseMessage) {
				assertTrue(results(prompt).getFirst().responseData().contains("Appended to"));
				return answer("Appended code.");
			}
			assertTrue(names(prompt).contains("appendToFile"));
			return calls(call("append", "appendToFile", input));
		});

		var result = service.chat("Add code to hello.cpp", model -> {}, token -> {}, token -> {});
		assertEquals("// original\n// added\n", Files.readString(file));
		assertEquals(1, result.fileChanges().getFirst().added());
		assertEquals(0, result.fileChanges().getFirst().removed());
	}

	@Test
	void anEarlyCallLoadsTheNativeToolAndInvalidArgumentsCanBeCorrected() {
		AtomicInteger rounds = new AtomicInteger();
		ChatService service = service(prompt -> switch (rounds.getAndIncrement()) {
			case 0 -> {
				assertEquals(STARTING, names(prompt));
				yield calls(call("early", "calculateDate", "{\"startDate\":\"2026-12-10\",\"days\":1}"));
			}
			case 1 -> {
				assertEquals(withTools("calculateDate"), names(prompt));
				assertTrue(results(prompt).getFirst().responseData().contains("unavailable in this round"));
				yield calls(call("missing", "calculateDate", "{\"startDate\":\"2026-12-10\"}"));
			}
			case 2 -> {
				assertTrue(results(prompt).getFirst().responseData().contains("give the number of days"));
				yield calls(call("invalid", "calculateDate", "{\"startDate\":\"2026-12-10\",\"days\":{}}"));
			}
			case 3 -> {
				assertTrue(results(prompt).getFirst().responseData().contains("Invalid arguments for calculateDate"));
				yield calls(call("retry", "calculateDate", "{\"startDate\":\"2026-12-10\",\"days\":1}"));
			}
			case 4 -> {
				assertTrue(results(prompt).getFirst().responseData().contains("2026-12-11"));
				yield answer("December 11.");
			}
			default -> throw new AssertionError("Unexpected model round");
		});

		assertEquals("December 11.", service.chat("Add one day", model -> {}, token -> {}, token -> {}).response());
		var tools = service.sessionRuns(service.activeSessionId()).getFirst().tools();
		assertEquals(4, tools.size());
		assertTrue(tools.getFirst().result().contains("unavailable in this round"));
		assertTrue(tools.get(2).result().contains("Invalid arguments for calculateDate"));
		assertTrue(tools.getLast().result().contains("2026-12-11"));
	}

	@Test
	void stopsEvenWhenEveryToolCallNamesAnUnloadedTool() {
		AtomicInteger rounds = new AtomicInteger();
		ChatService service = service(prompt -> {
			assertEquals(STARTING, names(prompt));
			return calls(call("call-" + rounds.incrementAndGet(), "unknownTool", "{}"));
		});
		var error = assertThrows(IllegalStateException.class,
				() -> service.chat("Repeat an invalid call", model -> {}, token -> {}, token -> {}));
		assertTrue(error.getMessage().contains("limit"), error.getMessage());
		var run = service.sessionRuns(service.activeSessionId()).getFirst();
		assertEquals(ChatRun.Status.FAILED, run.status());
		assertEquals(ToolActivity.Status.FAILED, run.tools().getLast().status());
		assertEquals(ProgressiveTools.MAX_TOOL_ROUNDS + 1, rounds.get());
	}

	@Test
	void overlappingRemoteRunsKeepTheirToolSelectionsSeparate() throws Exception {
		CountDownLatch bothLoaded = new CountDownLatch(2);
		ChatService service = service(prompt -> {
			String requested = prompt.getUserMessage().getText();
			if (!(prompt.getInstructions().getLast() instanceof ToolResponseMessage)) {
				assertEquals(STARTING, names(prompt));
				return calls(call("load", "load_tools", "{\"toolNames\":[\"" + requested + "\"]}"));
			}
			return Mono.fromCallable(() -> {
				bothLoaded.countDown();
				assertTrue(bothLoaded.await(5, TimeUnit.SECONDS), "The runs should overlap after loading their tools");
				assertEquals(withTools(requested), names(prompt));
				return new ChatResponse(List.of(new Generation(new AssistantMessage(requested))));
			}).flux();
		});

		UUID first = service.submitMessage(service.createSession(), "readFileLines");
		UUID second = service.submitMessage(service.createSession(), "calculateDate");
		assertEquals("readFileLines", finished(service, first).reply());
		assertEquals("calculateDate", finished(service, second).reply());
	}

	private static Set<String> withTools(String name) {
		var tools = new java.util.HashSet<>(STARTING);
		tools.add(name);
		return tools;
	}

	private static ChatRun.Snapshot finished(ChatService service, UUID run) throws InterruptedException {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
		ChatRun.Snapshot snapshot = service.runStatus(run);
		while (!snapshot.status().isFinished() && System.nanoTime() < deadline) {
			Thread.sleep(10);
			snapshot = service.runStatus(run);
		}
		assertEquals(ChatRun.Status.COMPLETED, snapshot.status(), snapshot.detail());
		return snapshot;
	}

	private ChatService service(Function<Prompt, Flux<ChatResponse>> reply) {
		ChatClient client = ChatClient.create(new ChatModel() {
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
				return reply.apply(prompt);
			}
		});
		PathGuard guard = new PathGuard(directory.toString());
		var catalog = new ToolCatalog(new DateTimeTools(), new FileTools(guard, null, ""), new SystemTools(guard, null),
				new WebSearchTools(""), List.of());
		var service = new ChatService(client, null, null, null,
				new MemoryService(directory.resolve("memory.md").toString(), false),
				new SessionHistory(directory.resolve("sessions").toString()), catalog);
		service.setForcedModel(ModelType.LOCAL);
		return service;
	}

	private static Set<String> names(Prompt prompt) {
		var options = (ToolCallingChatOptions) prompt.getOptions();
		return options.getToolCallbacks().stream().map(tool -> tool.getToolDefinition().name()).collect(Collectors.toSet());
	}

	private static List<ToolResponseMessage.ToolResponse> results(Prompt prompt) {
		return ((ToolResponseMessage) prompt.getInstructions().getLast()).getResponses();
	}

	private static ToolCall call(String id, String name, String arguments) {
		return new ToolCall(id, "function", name, arguments);
	}

	private static Flux<ChatResponse> calls(ToolCall... calls) {
		return Flux.just(new ChatResponse(List.of(new Generation(AssistantMessage.builder().toolCalls(List.of(calls)).build()))));
	}

	private static Flux<ChatResponse> answer(String text) {
		return Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage(text)))));
	}
}
