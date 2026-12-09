package com.chatbot.tools;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.spec.McpSchema;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.mcp.SyncMcpToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import com.chatbot.tools.ToolCatalog.Category;
import com.chatbot.tools.ToolCatalog.Entry;
import com.chatbot.tools.ToolCatalog.Permission;

/** Inventories the starter's configured synchronous MCP connections independently. */
@Component
final class McpToolSource {

	private static final Logger log = LoggerFactory.getLogger(McpToolSource.class);
	private static final long REFRESH_NANOS = Duration.ofSeconds(30).toNanos();
	private static final int MAX_PAGES = 32;
	private static final int MAX_APPROVAL_ARGUMENT_CHARS = 16_000;
	private static final ObjectMapper JSON = new ObjectMapper()
			.enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);

	private final List<Server> servers;
	private final ActionConfirmer confirmer;
	private final ExecutorService discovery = Executors.newVirtualThreadPerTaskExecutor();

	McpToolSource(@Qualifier("mcpSyncClients") ObjectProvider<List<McpSyncClient>> clients, ActionConfirmer confirmer) {
		this.confirmer = confirmer;
		this.servers = clients.getIfAvailable(List::of).stream().map(Server::new).toList();
	}

	List<Entry> entries() {
		List<CompletableFuture<List<Entry>>> pending = servers.stream().map(Server::entries).toList();
		List<Entry> result = new ArrayList<>();
		try {
			for (var listing : pending) {
				result.addAll(listing.get());
			}
		} catch (InterruptedException exception) {
			Thread.currentThread().interrupt();
			throw new CancellationException("MCP discovery interrupted");
		} catch (ExecutionException exception) {
			throw new IllegalStateException("MCP catalog refresh failed", exception.getCause());
		}
		return List.copyOf(result);
	}

	@PreDestroy
	void stopDiscovery() {
		discovery.shutdownNow();
	}

	private String approve(String connection, String toolName, String arguments) {
		if (arguments == null || arguments.length() > MAX_APPROVAL_ARGUMENT_CHARS) {
			return "MCP arguments must be a JSON object of at most 16000 characters.";
		}
		try {
			var json = JSON.readTree(arguments);
			if (json == null || !json.isObject()) {
				return "MCP arguments must be a JSON object.";
			}
			String action = "Run MCP tool " + JSON.writeValueAsString(toolName) + " on "
					+ JSON.writeValueAsString(connection) + " with arguments " + json;
			return confirmer.confirm(action) ? null : "Cancelled by the user. The MCP tool was not run.";
		} catch (JsonProcessingException exception) {
			return "Invalid MCP tool arguments.";
		}
	}

	private final class Server {
		private final McpSyncClient client;
		private final String connection;
		private volatile List<Entry> current = List.of();
		private CompletableFuture<List<Entry>> pending;
		private long refreshAfter = System.nanoTime();

		Server(McpSyncClient client) {
			this.client = client;
			var info = client.getClientInfo();
			this.connection = info.title() == null ? info.name() : info.title();
		}

		synchronized CompletableFuture<List<Entry>> entries() {
			if (pending != null && !pending.isDone()) {
				return pending;
			}
			if (System.nanoTime() - refreshAfter < 0) {
				return CompletableFuture.completedFuture(current);
			}
			pending = CompletableFuture.supplyAsync(this::refresh, discovery);
			return pending;
		}

		private List<Entry> refresh() {
			List<Entry> entries;
			try {
				if (!client.isInitialized()) {
					client.initialize();
				}
				var capabilities = client.getServerCapabilities();
				entries = capabilities != null && capabilities.tools() != null ? listTools() : List.of();
			} catch (RuntimeException exception) {
				log.warn("MCP tool listing unavailable for connection {} ({})", connection,
						exception.getClass().getSimpleName());
				entries = List.of();
			}
			synchronized (this) {
				current = entries;
				refreshAfter = System.nanoTime() + REFRESH_NANOS;
			}
			return entries;
		}

		private List<Entry> listTools() {
			List<Entry> entries = new ArrayList<>();
			Set<String> cursors = new HashSet<>();
			Set<String> seenTools = new HashSet<>();
			String cursor = null;
			for (int page = 0; page < MAX_PAGES; page++) {
				var listing = client.listTools(cursor);
				for (McpSchema.Tool tool : listing.tools()) {
					if (seenTools.add(tool.name())) {
						addTool(entries, tool);
					}
				}
				cursor = listing.nextCursor();
				if (cursor == null || cursor.isEmpty()) {
					return List.copyOf(entries);
				}
				if (!cursors.add(cursor)) {
					break;
				}
			}
			log.warn("MCP tool listing reached the pagination limit for connection {}", connection);
			return List.copyOf(entries);
		}

		private void addTool(List<Entry> entries, McpSchema.Tool tool) {
			String source = "mcp/" + connection;
			try {
				String name = modelName(connection, tool.name());
				var callback = SyncMcpToolCallback.builder().mcpClient(client).tool(tool).prefixedToolName(name).build();
				ToolDefinition definition = callback.getToolDefinition();
				entries.add(new Entry(source + "/" + tool.name(), Category.MCP, source,
						"mcp " + connection + " " + tool.name(), callback,
						() -> current.stream().anyMatch(entry -> entry.name().equals(name)
								&& entry.definition().inputSchema().equals(definition.inputSchema())),
						Set.of(Permission.APPROVAL, Permission.PROVIDER_POLICY), false,
						input -> approve(connection, tool.name(), input)));
			} catch (IllegalArgumentException exception) {
				log.warn("Ignoring an invalid MCP tool definition from connection {}", connection);
			}
		}
	}

	private static String modelName(String connection, String tool) {
		try {
			var digest = MessageDigest.getInstance("SHA-256");
			byte[] hash = digest.digest((connection + "\0" + tool).getBytes(StandardCharsets.UTF_8));
			return "mcp_" + namePart(connection, 14) + "_" + namePart(tool, 24)
					+ "_" + HexFormat.of().formatHex(hash, 0, 6);
		} catch (NoSuchAlgorithmException exception) {
			throw new IllegalStateException(exception);
		}
	}

	private static String namePart(String part, int max) {
		String safe = part.replaceAll("[^a-zA-Z0-9_]", "_");
		return safe.substring(0, Math.min(safe.length(), max));
	}
}
