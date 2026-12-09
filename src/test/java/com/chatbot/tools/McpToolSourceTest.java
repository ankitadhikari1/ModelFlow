package com.chatbot.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterAll;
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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.chatbot.router.ModelType;
import com.chatbot.service.ChatService;
import com.chatbot.service.MemoryService;
import com.chatbot.service.SessionHistory;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import reactor.core.publisher.Flux;

@SpringBootTest(properties = {"chatbot.cli.enabled=false", "chatbot.warmup.enabled=false",
		"spring.ai.openai.api-key=test-key", "spring.ai.mcp.client.enabled=true", "spring.ai.mcp.client.request-timeout=2s"})
@Import(McpToolSourceTest.Approvals.class)
class McpToolSourceTest {

	private static final ObjectMapper JSON = new ObjectMapper();
	private static final List<String> CALLS = new CopyOnWriteArrayList<>();
	private static final List<String> APPROVALS = new CopyOnWriteArrayList<>();
	private static HttpServer server;

	@Autowired
	ToolCatalog catalog;

	@TempDir
	Path directory;

	@DynamicPropertySource
	static void connections(DynamicPropertyRegistry properties) throws IOException {
		server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		server.createContext("/docs", McpToolSourceTest::handle);
		server.createContext("/qa", McpToolSourceTest::handle);
		server.createContext("/offline", exchange -> {
			try (exchange) {
				exchange.sendResponseHeaders(503, -1);
			}
		});
		server.start();
		for (String name : List.of("docs", "qa", "offline")) {
			String key = "spring.ai.mcp.client.streamable-http.connections." + name;
			properties.add(key + ".url", () -> "http://127.0.0.1:" + server.getAddress().getPort());
			properties.add(key + ".endpoint", () -> "/" + name);
		}
	}

	@AfterAll
	static void stopServer() {
		if (server != null) {
			server.stop(0);
		}
	}

	@Test
	void discoversMultipleServersAndOnlyInvokesAnApprovedCallback() {
		var matches = catalog.search("lookup reference", ToolCatalog.Category.MCP, entry -> true, true);
		var docs = catalog.find("mcp/docs/lookup", true);
		var qa = catalog.find("mcp/qa/lookup", true);
		assertTrue(matches.containsAll(List.of(docs, qa)), matches.toString());
		assertNotEquals(docs.name(), qa.name());
		assertTrue(catalog.find("mcp/docs/paged_tool", true).definition().inputSchema().contains("term"));
		assertTrue(docs.definition().inputSchema().contains("term"));

		AtomicInteger round = new AtomicInteger();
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
				var mcpNames = ((ToolCallingChatOptions) prompt.getOptions()).getToolCallbacks().stream()
						.map(callback -> callback.getToolDefinition().name()).filter(name -> name.startsWith("mcp_")).toList();
				return switch (round.getAndIncrement()) {
					case 0 -> {
						assertTrue(mcpNames.isEmpty());
						yield calls(toolCall("load", "load_tools", "{\"toolNames\":[\"" + docs.name() + "\",\"" + qa.name() + "\"]}"));
					}
					case 1 -> {
						assertEquals(List.of(docs.name(), qa.name()), mcpNames);
						yield calls(toolCall("denied", docs.name(), "{\"term\":\"denied\"}"),
								toolCall("approved", qa.name(), "{\"term\":\"approved\"}"));
					}
					case 2 -> {
						var results = ((ToolResponseMessage) prompt.getInstructions().getLast()).getResponses();
						assertTrue(results.getFirst().responseData().contains("Cancelled by the user"));
						assertTrue(results.getLast().responseData().contains("Found approved"));
						yield Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage("Lookup complete.")))));
					}
					default -> throw new AssertionError("Unexpected model round");
				};
			}
		});
		var service = new ChatService(client, null, null, null,
				new MemoryService(directory.resolve("memory.md").toString(), false),
				new SessionHistory(directory.resolve("sessions").toString()), catalog);
		service.setForcedModel(ModelType.LOCAL);

		assertEquals("Lookup complete.", service.chat("Look up references", model -> {}, token -> {}, token -> {}).response());
		assertEquals(List.of("/qa:lookup:approved"), CALLS);
		assertEquals(2, APPROVALS.size());
	}

	private static void handle(HttpExchange exchange) throws IOException {
		try (exchange) {
			JsonNode request = JSON.readTree(exchange.getRequestBody());
			if (request == null || !request.has("id")) {
				exchange.sendResponseHeaders(202, -1);
				return;
			}
			JsonNode params = request.path("params");
			String path = exchange.getRequestURI().getPath();
			Object result = switch (request.path("method").asText()) {
				case "initialize" -> Map.of("protocolVersion", params.path("protocolVersion").asText(),
						"capabilities", Map.of("tools", Map.of()), "serverInfo", Map.of("name", "test", "version", "1"));
				case "tools/list" -> {
					if (params.hasNonNull("cursor")) {
						yield Map.of("tools", List.of(tool("paged_tool")));
					}
					yield path.equals("/docs") ? Map.of("tools", List.of(tool("lookup")), "nextCursor", "next")
							: Map.of("tools", List.of(tool("lookup")));
				}
				case "tools/call" -> {
					String term = params.path("arguments").path("term").asText();
					CALLS.add(path + ":" + params.path("name").asText() + ":" + term);
					yield Map.of("content", List.of(Map.of("type", "text", "text", "Found " + term)));
				}
				default -> throw new IllegalArgumentException("Unexpected MCP request: " + request.path("method"));
			};
			byte[] body = JSON.writeValueAsBytes(Map.of("jsonrpc", "2.0", "id", request.get("id"), "result", result));
			exchange.getResponseHeaders().set("Content-Type", "application/json");
			exchange.sendResponseHeaders(200, body.length);
			exchange.getResponseBody().write(body);
		}
	}

	private static Map<String, Object> tool(String name) {
		return Map.of("name", name, "description", "Look up a reference",
				"inputSchema", Map.of("type", "object", "properties", Map.of("term", Map.of("type", "string")),
						"required", List.of("term")));
	}

	private static AssistantMessage.ToolCall toolCall(String id, String name, String arguments) {
		return new AssistantMessage.ToolCall(id, "function", name, arguments);
	}

	private static Flux<ChatResponse> calls(AssistantMessage.ToolCall... calls) {
		return Flux.just(new ChatResponse(List.of(new Generation(AssistantMessage.builder().toolCalls(List.of(calls)).build()))));
	}

	@TestConfiguration(proxyBeanMethods = false)
	static class Approvals {
		@Bean
		@Primary
		ActionConfirmer testMcpApprovals() {
			return new ActionConfirmer(null) {
				@Override
				public boolean confirm(String action) {
					APPROVALS.add(action);
					return action.contains("\"term\":\"approved\"");
				}
			};
		}
	}
}
