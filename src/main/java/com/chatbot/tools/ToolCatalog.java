package com.chatbot.tools;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/** Shared metadata and original callbacks. Loaded callbacks belong to individual runs. */
@Component
public final class ToolCatalog {

	private static final Logger log = LoggerFactory.getLogger(ToolCatalog.class);
	private static final Set<String> DISCOVERY_NAMES = Set.of("search_available_tools", "get_tool_details", "load_tools");
	private static final Set<String> STOP_WORDS = Set.of("a", "an", "and", "for", "from", "i", "in", "me", "my",
			"need", "of", "on", "or", "the", "to", "use", "using", "with");
	private static final int SEARCH_RESULTS = 4;

	private final Map<String, Entry> byId;
	private final Map<String, Entry> byName;
	private final List<IndexedEntry> index;
	private final Supplier<List<Entry>> mcpEntries;
	private McpInventory mcpInventory = new McpInventory(List.of(), Map.of(), List.of());

	@Autowired
	public ToolCatalog(DateTimeTools dateTime, FileTools files, SystemTools system, WebSearchTools web,
			List<Entry> additionalTools, McpToolSource mcp, NetworkTools network, InteractionTools interaction,
			ReminderTools reminders, GitTools git) {
		this(dateTime, files, system, web, additionalTools, mcp::entries, network, interaction, reminders, git);
	}

	public ToolCatalog(DateTimeTools dateTime, FileTools files, SystemTools system, WebSearchTools web,
			List<Entry> additionalTools) {
		this(dateTime, files, system, web, additionalTools, List::of);
	}

	ToolCatalog(DateTimeTools dateTime, FileTools files, SystemTools system, WebSearchTools web,
			List<Entry> additionalTools, Supplier<List<Entry>> mcpEntries, Object... extraNativeTools) {
		this.mcpEntries = mcpEntries;
		List<Entry> entries = new ArrayList<>(additionalTools);
		var nativeTools = new ArrayList<Object>(List.of(dateTime, files, system, web, new MathTools()));
		nativeTools.addAll(List.of(extraNativeTools));
		InteractionTools interaction = Stream.of(extraNativeTools)
				.filter(InteractionTools.class::isInstance).map(InteractionTools.class::cast).findFirst().orElse(null);
		for (ToolCallback callback : ToolCallbacks.from(nativeTools.toArray())) {
			entries.add(nativeEntry(callback, web, interaction));
		}
		Map<String, Entry> ids = new LinkedHashMap<>();
		Map<String, Entry> names = new LinkedHashMap<>();
		for (Entry entry : entries) {
			if (DISCOVERY_NAMES.contains(entry.name())) {
				throw new IllegalArgumentException("Reserved tool name: " + entry.name());
			}
			if (ids.putIfAbsent(entry.id(), entry) != null || names.putIfAbsent(entry.name(), entry) != null) {
				throw new IllegalArgumentException("Duplicate tool ID or name: " + entry.id() + " (" + entry.name() + ")");
			}
		}
		if (ids.keySet().stream().anyMatch(names::containsKey)) {
			throw new IllegalArgumentException("Tool IDs must be distinct from model-facing names");
		}
		byId = Map.copyOf(ids);
		byName = Map.copyOf(names);
		index = entries.stream().map(IndexedEntry::new).toList();
	}

	public Entry find(String idOrName, boolean includeMcp) {
		if (idOrName == null || idOrName.length() > 128) {
			return null;
		}
		String key = idOrName.strip();
		Entry entry = byId.getOrDefault(key, byName.get(key));
		return entry != null || !includeMcp ? entry : mcpInventory().lookup().get(key);
	}

	public List<Entry> search(String query, Category category, Predicate<Entry> visible, boolean includeMcp) {
		if (query == null || query.length() > 240) {
			return List.of();
		}
		Set<String> tokens = terms(query);
		if (tokens.isEmpty()) {
			return List.of();
		}
		String exact = query.strip();
		Stream<IndexedEntry> candidates = category == Category.MCP ? Stream.empty() : index.stream();
		if (includeMcp && (category == null || category == Category.MCP)) {
			candidates = Stream.concat(candidates, mcpInventory().index().stream());
		}
		return candidates
				.filter(item -> (category == null || item.entry().category() == category) && visible.test(item.entry()))
				.map(item -> new Match(item.entry(), item.score(exact, tokens)))
				.filter(match -> match.score() > 0)
				.sorted(Comparator.comparingInt(Match::score).reversed().thenComparing(match -> match.entry().id()))
				.map(Match::entry)
				.filter(Entry::isAvailable)
				.limit(SEARCH_RESULTS)
				.toList();
	}

	private McpInventory mcpInventory() {
		List<Entry> entries = mcpEntries.get();
		synchronized (this) {
			if (!entries.equals(mcpInventory.entries())) {
				Map<String, Entry> lookup = new LinkedHashMap<>();
				List<IndexedEntry> searchable = new ArrayList<>();
				for (Entry entry : entries) {
					if (byId.containsKey(entry.id()) || byName.containsKey(entry.name())
							|| DISCOVERY_NAMES.contains(entry.name()) || lookup.containsKey(entry.id())
							|| lookup.containsKey(entry.name())) {
						log.warn("Ignoring MCP tool with a duplicate catalog ID or name: {}", entry.name());
						continue;
					}
					lookup.put(entry.id(), entry);
					lookup.put(entry.name(), entry);
					searchable.add(new IndexedEntry(entry));
				}
				mcpInventory = new McpInventory(entries, Map.copyOf(lookup), List.copyOf(searchable));
			}
			return mcpInventory;
		}
	}

	private static Set<String> terms(String text) {
		return Stream.of(text.replaceAll("([a-z0-9])([A-Z])", "$1 $2")
				.toLowerCase(Locale.ROOT).split("[^\\p{L}\\p{N}]+"))
				.filter(word -> word.length() > 1 && !STOP_WORDS.contains(word))
				.map(word -> word.length() > 4 && word.endsWith("s") ? word.substring(0, word.length() - 1) : word)
				.collect(Collectors.toUnmodifiableSet());
	}

	private static Entry nativeEntry(ToolCallback callback, WebSearchTools web, InteractionTools interaction) {
		return switch (callback.getToolDefinition().name()) {
			case "getCurrentDateTime" -> nativeTool(callback, Category.DATE_TIME, "clock today timezone time now", true);
			case "convertTimeZone" -> nativeTool(callback, Category.DATE_TIME, "convert timezone local offset timestamp", true);
			case "calculate" -> nativeTool(callback, Category.MATH, "math arithmetic expression decimal sum product quotient difference percent power square root", true);
			case "daysBetween" -> nativeTool(callback, Category.DATE_TIME, "duration elapsed difference interval calendar days", true);
			case "calculateDate" -> nativeTool(callback, Category.DATE_TIME, "calendar days offset weekday schedule", true);
			case "findFiles" -> nativeTool(callback, Category.CODE_SEARCH, "search files locate filename glob discover project files", true, Permission.ALLOWED_PATH);
			case "searchCode" -> nativeTool(callback, Category.CODE_SEARCH, "search file content references usage grep rg symbol method class source contents text project", true, Permission.ALLOWED_PATH);
			case "listFolder" -> nativeTool(callback, Category.FILE_OPERATIONS, "list directory tree project structure explore files layout", true, Permission.ALLOWED_PATH);
			case "readTextFile" -> nativeTool(callback, Category.FILE_OPERATIONS, "inspect view contents implementation source code logs", true, Permission.ALLOWED_PATH);
			case "readFileLines" -> nativeTool(callback, Category.FILE_OPERATIONS, "snippet line range inspect view implementation source code", true, Permission.ALLOWED_PATH);
			case "createDirectory" -> nativeTool(callback, Category.FILE_OPERATIONS, "mkdir new folder directory parents", false, Permission.ALLOWED_PATH);
			case "getFileInfo" -> nativeTool(callback, Category.FILE_OPERATIONS, "stat metadata exists size modified verify", true, Permission.ALLOWED_PATH);
			case "moveFile" -> nativeTool(callback, Category.FILE_OPERATIONS, "move rename relocate", false, Permission.ALLOWED_PATH, Permission.APPROVAL);
			case "copyFile" -> nativeTool(callback, Category.FILE_OPERATIONS, "copy duplicate file backup", false, Permission.ALLOWED_PATH);
			case "createFile" -> nativeTool(callback, Category.FILE_OPERATIONS, "write new save generate create overwrite rewrite replace entire whole contents file", false, Permission.ALLOWED_PATH, Permission.APPROVAL_ON_OVERWRITE);
			case "editFile" -> nativeTool(callback, Category.FILE_OPERATIONS, "patch modify change fix replace update code", false, Permission.ALLOWED_PATH);
			case "appendToFile" -> nativeTool(callback, Category.FILE_OPERATIONS, "add append insert text code end bottom existing file", false, Permission.ALLOWED_PATH);
			case "deleteFile" -> nativeTool(callback, Category.FILE_OPERATIONS, "remove trash erase delete", false, Permission.ALLOWED_PATH, Permission.APPROVAL);
			case "deleteFolder" -> nativeTool(callback, Category.FILE_OPERATIONS, "rmdir remove delete empty folder directory", false, Permission.ALLOWED_PATH, Permission.APPROVAL);
			case "getSystemInfo" -> nativeTool(callback, Category.SYSTEM, "home cwd working directory environment os platform", true);
			case "openPath" -> nativeTool(callback, Category.SYSTEM, "open view finder file folder", false, Permission.ALLOWED_PATH);
			case "openUrl" -> nativeTool(callback, Category.WEB, "open website link browser url page show", false);
			case "gitInfo" -> nativeTool(callback, Category.TERMINAL, "git status diff log commit branch history changes version control repository", true, Permission.ALLOWED_PATH);
			case "runApplication" -> nativeTool(callback, Category.SYSTEM, "launch start app application program", false);
			case "runCommand" -> nativeTool(callback, Category.TERMINAL, "execute shell terminal command git status diff test tests build maven gradle", false, Permission.ALLOWED_PATH, Permission.APPROVAL);
			case "startProcess" -> nativeTool(callback, Category.SYSTEM, "process management start background program executable", false, Permission.ALLOWED_PATH, Permission.APPROVAL);
			case "stopProcess" -> nativeTool(callback, Category.SYSTEM, "process management stop terminate PID background program", false, Permission.APPROVAL);
			case "sendRequest" -> nativeTool(callback, Category.WEB, "networking HTTP REST API get post put patch delete request webhook", false, Permission.APPROVAL);
			case "fetchWebPage" -> nativeTool(callback, Category.WEB, "read web page website article url fetch browse documentation content internet", true, Permission.APPROVAL);
			case "downloadFile" -> nativeTool(callback, Category.WEB, "networking download save URL file HTTP internet", false, Permission.ALLOWED_PATH, Permission.APPROVAL);
			case "promptUser" -> nativeTool(callback, Category.OTHER, "ask user question clarify prompt input", false);
			case "confirmWithUser" -> nativeTool(callback, Category.OTHER, "ask user confirmation yes no approve", false, Permission.APPROVAL);
			case "sendNotification" -> nativeTool(callback, Category.SYSTEM, "send local desktop notification alert message", false);
			case "copyToClipboard", "pasteFromClipboard" -> new Entry("native/" + callback.getToolDefinition().name(),
					Category.SYSTEM, "native", "host system clipboard copy paste text", callback,
					interaction::clipboardAvailable, Set.of(Permission.APPROVAL), false);
			case "scheduleTask" -> nativeTool(callback, Category.DATE_TIME, "schedule task reminder future alarm notification", false, Permission.APPROVAL);
			case "webSearch" -> new Entry("native/webSearch", Category.WEB, "native", "internet news research current online",
					callback, web::isConfigured, Set.of(), true);
			default -> throw new IllegalArgumentException("Missing catalog metadata for " + callback.getToolDefinition().name());
		};
	}

	private static Entry nativeTool(ToolCallback callback, Category category, String keywords, boolean automatic,
			Permission... permissions) {
		return new Entry("native/" + callback.getToolDefinition().name(), category, "native", keywords, callback,
				() -> true, Set.of(permissions), automatic);
	}

	public enum Category {
		DATE_TIME, MATH, CODE_SEARCH, FILE_OPERATIONS, SYSTEM, TERMINAL, WEB, MCP, OTHER
	}

	public enum Permission {
		ALLOWED_PATH, APPROVAL, APPROVAL_ON_OVERWRITE, PROVIDER_POLICY
	}

	/** A namespaced ID (for example mcp/server/tool) is independent of the provider's tool name. */
	public record Entry(String id, Category category, String source, String keywords, ToolCallback callback,
			BooleanSupplier availability, Set<Permission> permissions, boolean safeForAutomaticExecution,
			Function<String, String> permissionCheck) {

		public Entry(String id, Category category, String source, String keywords, ToolCallback callback,
				BooleanSupplier availability, Set<Permission> permissions, boolean safeForAutomaticExecution) {
			this(id, category, source, keywords, callback, availability, permissions, safeForAutomaticExecution,
					input -> null);
		}

		public Entry {
			Objects.requireNonNull(id);
			Objects.requireNonNull(category);
			Objects.requireNonNull(source);
			Objects.requireNonNull(keywords);
			Objects.requireNonNull(callback);
			Objects.requireNonNull(availability);
			Objects.requireNonNull(permissionCheck);
			permissions = Set.copyOf(permissions);
		}

		public ToolDefinition definition() {
			return callback.getToolDefinition();
		}

		public String name() {
			return definition().name();
		}

		public boolean isAvailable() {
			try {
				return availability.getAsBoolean();
			} catch (RuntimeException exception) {
				log.debug("Availability check failed for tool {}", id);
				return false;
			}
		}

		/** Returns a refusal message, or null if the original callback may proceed. */
		public String refusal(String input) {
			if (!isAvailable()) {
				return "Tool unavailable: " + name();
			}
			String refusal = permissionCheck.apply(input);
			return refusal == null && !isAvailable() ? "Tool unavailable: " + name() : refusal;
		}
	}

	private record IndexedEntry(Entry entry, Set<String> names, Set<String> keywords, Set<String> description) {

		IndexedEntry(Entry entry) {
			this(entry, terms(entry.name()), terms(entry.keywords()), terms(entry.definition().description()));
		}

		int score(String query, Set<String> tokens) {
			if (entry.name().equalsIgnoreCase(query) || entry.id().equalsIgnoreCase(query)) {
				return 1_000;
			}
			return tokens.stream().mapToInt(term -> names.contains(term) ? 8
					: keywords.contains(term) ? 5 : description.contains(term) ? 2 : 0).sum();
		}
	}

	private record Match(Entry entry, int score) {
	}

	private record McpInventory(List<Entry> entries, Map<String, Entry> lookup, List<IndexedEntry> index) {
	}
}
