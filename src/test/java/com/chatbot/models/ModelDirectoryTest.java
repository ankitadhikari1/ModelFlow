package com.chatbot.models;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/** Runs the directory against a local fake of the OpenAI, Anthropic and Ollama endpoints. */
class ModelDirectoryTest {

	private HttpServer server;
	private String base;
	private final Map<String, String> headers = new ConcurrentHashMap<>();

	@BeforeEach
	void start() throws IOException {
		server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		server.createContext("/v1/models", exchange -> {
			headers.put("authorization", String.valueOf(exchange.getRequestHeaders().getFirst("Authorization")));
			headers.put("x-api-key", String.valueOf(exchange.getRequestHeaders().getFirst("x-api-key")));
			headers.put("anthropic-version", String.valueOf(exchange.getRequestHeaders().getFirst("anthropic-version")));
			if ("bad".equals(exchange.getRequestHeaders().getFirst("x-api-key"))) {
				reply(exchange, 401, "{\"error\":{\"message\":\"invalid x-api-key\"}}");
			} else if (exchange.getRequestHeaders().getFirst("x-api-key") != null) {
				reply(exchange, 200, """
						{"data":[
						  {"type":"model","id":"claude-haiku-5-5","display_name":"Claude Haiku 5.5","created_at":"2026-05-01T00:00:00Z"},
						  {"type":"model","id":"claude-opus-5-5","display_name":"Claude Opus 5.5","created_at":"2026-09-01T00:00:00Z"}
						],"has_more":false}""");
			} else {
				reply(exchange, 200, """
						{"data":[
						  {"id":"gpt-4.1","created":100},
						  {"id":"gpt-4.1-2025-04-14","created":100},
						  {"id":"gpt-5.2","created":300},
						  {"id":"o4-mini","created":200},
						  {"id":"text-embedding-3-large","created":400},
						  {"id":"gpt-4o-realtime-preview","created":400},
						  {"id":"gpt-image-1","created":400},
						  {"id":"whisper-1","created":400},
						  {"id":"tts-1","created":400}
						]}""");
			}
		});
		server.createContext("/api/tags", exchange -> reply(exchange, 200, """
				{"models":[{"name":"qwen3.5:4b","size":3400000000,"modified_at":"2026-10-01T10:00:00Z"},
				           {"name":"llama3.2:latest","size":2000000000,"modified_at":"2026-11-01T10:00:00Z"},
				           {"name":"nomic-embed-text:latest","size":300000000,"modified_at":"2026-12-01T10:00:00Z"}]}"""));
		server.createContext("/api/show", exchange -> {
			String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
			reply(exchange, 200, body.contains("gemma") ? "{\"capabilities\":[\"completion\"]}"
					: "{\"capabilities\":[\"completion\",\"tools\"]}");
		});
		server.createContext("/api/pull", exchange -> {
			String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
			if (body.contains("nope")) {
				reply(exchange, 200, "{\"status\":\"pulling manifest\"}\n{\"error\":\"pull model manifest: file does not exist\"}\n");
				return;
			}
			reply(exchange, 200, """
					{"status":"pulling manifest"}
					{"status":"pulling abc","total":1000,"completed":0}
					{"status":"pulling abc","total":1000,"completed":500}
					{"status":"pulling abc","total":1000,"completed":1000}
					{"status":"verifying sha256 digest"}
					{"status":"success"}
					""");
		});
		server.start();
		base = "http://127.0.0.1:" + server.getAddress().getPort();
	}

	@AfterEach
	void stop() {
		server.stop(0);
	}

	private ModelDirectory directory(String openAiKey, String anthropicKey) {
		return new ModelDirectory(base, base, base + "/", openAiKey, anthropicKey);
	}

	@Test
	void listsOpenAiChatModelsNewestFirstWithoutSnapshotsOrNonChatModels() throws Exception {
		var models = directory("sk-test", null).list(Provider.OPENAI, false);
		assertEquals(List.of("gpt-5.2", "o4-mini", "gpt-4.1"), models.stream().map(m -> m.choice().model()).toList());
		assertEquals("Bearer sk-test", headers.get("authorization"));
		var all = directory("sk-test", null).list(Provider.OPENAI, true);
		assertTrue(all.stream().anyMatch(m -> m.choice().model().equals("gpt-4.1-2025-04-14")));
	}

	@Test
	void listsAnthropicModelsWithVersionHeader() throws Exception {
		var models = directory(null, "sk-ant").list(Provider.ANTHROPIC, false);
		assertEquals(List.of("claude-opus-5-5", "claude-haiku-5-5"), models.stream().map(m -> m.choice().model()).toList());
		assertEquals("Claude Opus 5.5", models.get(0).detail());
		assertEquals("sk-ant", headers.get("x-api-key"));
		assertEquals("2023-06-01", headers.get("anthropic-version"));
	}

	@Test
	void explainsRejectedAndMissingKeys() {
		IOException rejected = assertThrows(IOException.class, () -> directory(null, "bad").list(Provider.ANTHROPIC, false));
		assertTrue(rejected.getMessage().contains("rejected the API key"), rejected.getMessage());
		IOException missing = assertThrows(IOException.class,
				() -> directory(Provider.MISSING_KEY, null).list(Provider.OPENAI, false));
		assertTrue(missing.getMessage().contains("modelflow config set OPENAI_API_KEY"), missing.getMessage());
	}

	@Test
	void listsInstalledLocalModelsAndChecksToolSupport() throws Exception {
		ModelDirectory directory = directory(null, null);
		var models = directory.installedLocal();
		assertEquals(List.of("llama3.2:latest", "qwen3.5:4b"), models.stream().map(m -> m.choice().model()).toList());
		assertEquals("3.4 GB", models.get(1).detail());
		assertTrue(directory.installed("llama3.2"));
		assertFalse(directory.installed("mistral"));
		assertTrue(directory.supportsTools("qwen3.5:4b"));
		assertFalse(directory.supportsTools("gemma3:4b"));
		assertTrue(directory.localRunning());
	}

	@Test
	void pullsLocalModelsWithProgressAndExplainsUnknownNames() throws Exception {
		List<String> progress = new ArrayList<>();
		directory(null, null).pull("llama3.2:3b", progress::add);
		assertTrue(progress.contains("Downloading 1 MB… 50%"), progress.toString());
		assertTrue(progress.contains("Downloading 1 MB… 100%"), progress.toString());
		assertTrue(progress.contains("Success"), progress.toString());
		IOException unknown = assertThrows(IOException.class, () -> directory(null, null).pull("nope", line -> {}));
		assertTrue(unknown.getMessage().contains("ollama.com/library"), unknown.getMessage());
	}

	@Test
	void reportsOllamaNotRunning() {
		ModelDirectory offline = new ModelDirectory(base, base, "http://127.0.0.1:1", null, null);
		assertFalse(offline.localRunning());
		IOException error = assertThrows(IOException.class, offline::installedLocal);
		assertTrue(error.getMessage().contains("Ollama is not running"), error.getMessage());
	}

	private static void reply(HttpExchange exchange, int status, String body) throws IOException {
		byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
		exchange.getResponseHeaders().add("Content-Type", "application/json");
		exchange.sendResponseHeaders(status, bytes.length);
		try (OutputStream out = exchange.getResponseBody()) {
			out.write(bytes);
		}
	}
}
