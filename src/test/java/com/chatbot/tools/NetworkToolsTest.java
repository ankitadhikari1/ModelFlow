package com.chatbot.tools;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.chatbot.cli.ConsoleInput;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

class NetworkToolsTest {

	@TempDir
	Path root;

	@Test
	void approvedRequestsSendBodiesAndDownloadsNeverOverwriteOrFollowRedirects() throws Exception {
		HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		server.createContext("/echo", exchange -> respond(exchange, 200,
				exchange.getRequestMethod() + " " + exchange.getRequestHeaders().getFirst("X-Test") + " "
						+ new String(exchange.getRequestBody().readAllBytes(), UTF_8)));
		server.createContext("/file", exchange -> respond(exchange, 200, "downloaded"));
		server.createContext("/large", exchange -> respond(exchange, 200, "x".repeat(150_000)));
		server.createContext("/redirect", exchange -> {
			exchange.getResponseHeaders().set("Location", "/file");
			respond(exchange, 302, "");
		});
		server.start();
		try {
			String url = "http://127.0.0.1:" + server.getAddress().getPort();
			var guard = new PathGuard(root.toString());
			var tools = new NetworkTools(guard, new ActionConfirmer(new ConsoleInput()) {
				@Override
				public boolean confirm(String action) {
					return true;
				}
			});
			assertEquals("HTTP 200\nPATCH yes payload", tools.sendRequest("PATCH", url + "/echo",
					Map.of("X-Test", "yes"), "payload"));
			assertTrue(tools.sendRequest("GET", url + "/large", null, null).contains("exceeds"));
			Path target = root.resolve("new.txt");
			assertTrue(tools.downloadFile(url + "/redirect", target.toString()).contains("302"));
			assertFalse(Files.exists(target));
			try (var entries = Files.list(root)) {
				assertEquals(0, entries.count());
			}
			assertTrue(tools.downloadFile(url + "/file", target.toString()).startsWith("Downloaded"));
			assertEquals("downloaded", Files.readString(target));
			assertTrue(tools.downloadFile(url + "/file", target.toString()).contains("already exists"));
			assertTrue(tools.downloadFile(url + "/file", root.resolve("../outside.txt").toString()).contains("outside"));
		} finally {
			server.stop(0);
		}
	}

	private static void respond(HttpExchange exchange, int status, String text) throws IOException {
		try (exchange) {
			byte[] response = text.getBytes(UTF_8);
			exchange.sendResponseHeaders(status, response.length);
			exchange.getResponseBody().write(response);
		}
	}
}
