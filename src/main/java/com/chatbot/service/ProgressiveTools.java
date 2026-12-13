package com.chatbot.service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.ToolCallingAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisorChain;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallDecision;
import org.springframework.ai.model.tool.ToolCallDecisions;
import org.springframework.ai.model.tool.ToolCallLimitExceededException;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.model.tool.ToolExecutionResult;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.ai.tool.definition.ToolDefinition;

import com.chatbot.router.ModelRouter;
import com.chatbot.tools.ToolCatalog;
import com.chatbot.tools.ToolCatalog.Category;
import com.chatbot.tools.ToolCatalog.Entry;

/** A fresh advisor and tool selection for each lead or worker model attempt. */
final class ProgressiveTools extends ToolCallingAdvisor {

	static final String GUIDANCE = """
			Call listed tools directly. Load known names with load_tools. Otherwise search_available_tools by capability.
			Exact search matches load automatically. Call loaded tools next round. Inspect schemas with get_tool_details.
			""";
	// deletePath is always available so a delete request never falls back to emptying the file with createFile.
	private static final List<String> DEFAULT_TOOLS = List.of("findFiles", "readTextFile", "createFile", "editFile",
			"appendToFile", "deletePath");
	private static final Pattern REPAIR = Pattern.compile(
			"^(?:please +)?(?:fix|repair|debug|still (?:not fix(?:ed)?|broken|failing))\\b",
			Pattern.CASE_INSENSITIVE);
	private static final Pattern MODEL_NAME = Pattern.compile(
			"(?:(?:use|load|switch[_ -]?to)[_ -]?)?(?:cloud(?:[_ -]?(?:fast|strong))?|(?:fast|strong)[_ -]?cloud|local|ollama|openai)(?:[_ -]?model)?",
			Pattern.CASE_INSENSITIVE);
	private static final int MAX_LOAD_BATCH = 4;
	private static final int MAX_LOADED = 16;
	private static final int MAX_TOOL_CALLS = 48;
	static final int MAX_TOOL_ROUNDS = 24;

	private final ToolCatalog catalog;
	private final Predicate<Entry> visible;
	private final boolean includeMcp;
	private final ChatControl control;
	private final List<ToolCallback> starting;
	private final List<String> initialNames;
	private final Map<String, ToolCallback> loaded = new LinkedHashMap<>();
	private final Map<String, Entry> discovered = new LinkedHashMap<>();

	ProgressiveTools(ToolCatalog catalog, Predicate<Entry> visible, boolean includeMcp, ChatControl control) {
		this(catalog, visible, includeMcp, control, "");
	}

	ProgressiveTools(ToolCatalog catalog, Predicate<Entry> visible, boolean includeMcp, ChatControl control,
			String task) {
		super(new RequestToolCallingManager(control), DEFAULT_TOOL_EXECUTION_ELIGIBILITY_CHECKER, DEFAULT_ORDER, true);
		this.catalog = catalog;
		this.visible = visible;
		this.includeMcp = includeMcp;
		this.control = control;
		var callbacks = new ArrayList<ToolCallback>();
		for (ToolCallback callback : ToolCallbacks.from(this)) {
			callbacks.add(control.guard(callback, false));
		}
		this.initialNames = ModelRouter.isClockQuestion(task) ? List.of("getCurrentDateTime")
				: REPAIR.matcher(task.stripLeading()).find() ? List.of("listFolder", "findFiles", "readTextFile", "editFile")
				: DEFAULT_TOOLS;
		for (String name : initialNames) {
			Entry entry = catalog.find(name, false);
			if (entry != null && visible.test(entry)) {
				callbacks.add(guard(entry));
			}
		}
		this.starting = List.copyOf(callbacks);
	}

	List<ToolCallback> startingCallbacks() {
		return starting;
	}

	@Override
	protected ChatClientRequest doBeforeStream(ChatClientRequest request, StreamAdvisorChain chain) {
		return withCallbacks(request);
	}

	@Override
	protected ChatClientRequest doBeforeCall(ChatClientRequest request, CallAdvisorChain chain) {
		return withCallbacks(request);
	}

	@Override
	protected ChatClientResponse doAfterStream(ChatClientResponse response, StreamAdvisorChain chain) {
		stageNamedNativeTools(response.chatResponse());
		return response;
	}

	@Override
	protected ChatClientResponse doAfterCall(ChatClientResponse response, CallAdvisorChain chain) {
		stageNamedNativeTools(response.chatResponse());
		return response;
	}

	private synchronized void stageNamedNativeTools(ChatResponse response) {
		if (response == null) {
			return;
		}
		AssistantMessage message = response.getResults().stream().map(Generation::getOutput)
				.filter(AssistantMessage::hasToolCalls).findFirst().orElse(null);
		if (message == null) {
			return;
		}
		int remaining = Math.min(MAX_LOAD_BATCH, MAX_LOADED - loaded.size());
		for (AssistantMessage.ToolCall call : message.getToolCalls()) {
			if (remaining == 0) {
				break;
			}
			Entry entry = catalog.find(call.name(), false);
			if (entry != null && visible.test(entry) && entry.isAvailable() && !isLoaded(entry)) {
				stage(entry);
				remaining--;
			}
		}
	}

	private synchronized ChatClientRequest withCallbacks(ChatClientRequest request) {
		control.checkCancelled();
		var callbacks = new ArrayList<>(starting);
		loaded.forEach((id, callback) -> {
			if (discovered.get(id).isAvailable()) {
				callbacks.add(callback);
			}
		});
		Prompt prompt = request.prompt();
		var options = (ToolCallingChatOptions) prompt.getOptions();
		return request.mutate().prompt(new Prompt(prompt.getInstructions(), options.mutate().toolCallbacks(callbacks).build()))
				.build();
	}

	@Tool(name = "search_available_tools", description = "Find up to four tools for a specific capability.")
	public synchronized String search(
			@ToolParam(description = "What you need the tool to do") String query,
			@ToolParam(description = "Optional category, such as CODE_SEARCH, TERMINAL, or MCP", required = false) String category) {
		Category filter = null;
		if (category != null && !category.isBlank()) {
			try {
				filter = Category.valueOf(category.strip().toUpperCase(Locale.ROOT));
			} catch (IllegalArgumentException exception) {
				return "Unknown category. Omit it or use a category from a previous search.";
			}
		}
		List<Entry> matches = catalog.search(query, filter, visible, includeMcp);
		if (matches.isEmpty()) {
			return "No available matches. Try a short, specific capability or use the exact tool name.";
		}
		Entry best = matches.getFirst();
		if ((best.name().equalsIgnoreCase(query.strip()) || best.id().equalsIgnoreCase(query.strip()))
				&& !isLoaded(best) && loaded.size() < MAX_LOADED) {
			stage(best);
			return "Loaded for the next round: " + best.name();
		}
		return matches.stream().map(entry -> {
			discovered.putIfAbsent(entry.id(), entry);
			String description = entry.definition().description();
			int sentence = description.indexOf(". ");
			if (sentence >= 0) {
				description = description.substring(0, sentence + 1);
			}
			if (description.length() > 140) {
				description = description.substring(0, 137) + "...";
			}
			return entry.name() + " [" + entry.category() + (isLoaded(entry) ? ", loaded" : "")
					+ "] " + description;
		}).collect(Collectors.joining("\n"));
	}

	@Tool(name = "get_tool_details", description = "Get the description, permissions and input schema for one tool.")
	public synchronized String details(@ToolParam(description = "Exact tool name or catalog ID") String toolName) {
		Entry entry = find(toolName);
		if (entry == null) {
			return "Unknown tool. Use search_available_tools to find a name.";
		}
		if (!entry.isAvailable()) {
			return "Tool unavailable: " + entry.name();
		}
		discovered.putIfAbsent(entry.id(), entry);
		return "%s [%s, %s]%n%s%nPermissions: %s%nSafe for automatic execution: %s%nInput schema: %s"
				.formatted(entry.name(), entry.category(), entry.source(), entry.definition().description(),
						entry.permissions().stream().sorted().toList(), entry.safeForAutomaticExecution(),
						entry.definition().inputSchema());
	}

	@Tool(name = "load_tools", description = "Load up to four tools by exact name or ID for the next model round.")
	public synchronized String load(@ToolParam(description = "Exact tool names or catalog IDs") List<String> toolNames) {
		if (toolNames == null || toolNames.isEmpty() || toolNames.size() > MAX_LOAD_BATCH) {
			return "Give one to four exact tool names or IDs.";
		}
		List<String> results = new ArrayList<>();
		for (String name : toolNames.stream().distinct().toList()) {
			Entry entry = find(name);
			if (entry == null && name != null && name.length() <= 80 && MODEL_NAME.matcher(name.strip()).matches()) {
				results.add("ModelFlow has already selected " + control.selectedModel()
						+ ". Continue the user's task with the available tools.");
			} else if (entry == null || !entry.isAvailable()) {
				results.add("Unknown or unavailable: " + (name == null || name.length() > 128 ? "(invalid name)" : name));
			} else if (isLoaded(entry)) {
				results.add("Already loaded: " + entry.name());
			} else if (!loaded.containsKey(entry.id()) && loaded.size() >= MAX_LOADED) {
				results.add("Loaded-tool limit reached: " + entry.name());
			} else {
				stage(entry);
				results.add("Loaded for the next round: " + entry.name());
			}
		}
		return String.join("\n", results);
	}

	private void stage(Entry entry) {
		discovered.put(entry.id(), entry);
		loaded.put(entry.id(), guard(entry));
	}

	private boolean isLoaded(Entry entry) {
		return initialNames.contains(entry.name()) || (loaded.containsKey(entry.id()) && discovered.get(entry.id()).isAvailable());
	}

	private ToolCallback guard(Entry entry) {
		return control.guard(entry.callback(), !entry.safeForAutomaticExecution(), entry::refusal);
	}

	private Entry find(String name) {
		Entry entry = catalog.find(name, includeMcp);
		return entry != null && visible.test(entry) ? entry : null;
	}

	/** Spring keeps executed calls and their results in the prompt for the current turn. */
	private record RequestToolCallingManager(ChatControl control) implements ToolCallingManager {

		private static final ToolCallingManager delegate = ToolCallingManager.builder()
				.resolutionFallbackEnabled(false)
				.maxTotalToolCalls(MAX_TOOL_CALLS)
				.build();

		@Override
		public List<ToolDefinition> resolveToolDefinitions(ToolCallingChatOptions options) {
			return delegate.resolveToolDefinitions(options);
		}

		@Override
		public ToolExecutionResult executeToolCalls(Prompt prompt, ChatResponse response) {
			AssistantMessage message = response.getResults().stream().map(Generation::getOutput)
					.filter(AssistantMessage::hasToolCalls).findFirst().orElseThrow();
			return control.executeToolBatch(() -> executeObserved(prompt, response, message));
		}

		private ToolExecutionResult executeObserved(Prompt prompt, ChatResponse response, AssistantMessage message) {
			var priorRounds = prompt.getInstructions().stream().filter(ToolResponseMessage.class::isInstance)
					.map(ToolResponseMessage.class::cast).toList();
			var calls = message.getToolCalls();
			ChatRun run = control.run();
			List<ToolActivity> requests = calls.stream().limit(MAX_TOOL_CALLS)
					.map(call -> run.requestTool(call.name(), call.arguments())).toList();
			try {
				if (priorRounds.size() >= MAX_TOOL_ROUNDS) {
					throw new ToolCallLimitExceededException(null, MAX_TOOL_ROUNDS, ToolExecutionResult.builder().build());
				}
				int priorCalls = priorRounds.stream().mapToInt(round -> round.getResponses().size()).sum();
				if (calls.size() > MAX_TOOL_CALLS - priorCalls) {
					throw new ToolCallLimitExceededException(null, MAX_TOOL_CALLS, ToolExecutionResult.builder().build());
				}
				ToolExecutionResult result = executeAdvertised(prompt, response, message);
				finishRequests(run, requests, result, ToolActivity.Status.FAILED, "No tool result was returned.");
				return result;
			} catch (ToolCallLimitExceededException exception) {
				finishRequests(run, requests, exception.getPartialToolExecutionResult(),
						ToolActivity.Status.FAILED, exception.getMessage());
				throw exception;
			} catch (RuntimeException | Error exception) {
				boolean stopped = control.isCancelled();
				finishRequests(run, requests, null, stopped ? ToolActivity.Status.STOPPED : ToolActivity.Status.FAILED,
						stopped ? "Request stopped." : "Tool execution was interrupted by an error.");
				throw exception;
			}
		}

		private static void finishRequests(ChatRun run, List<ToolActivity> requests, ToolExecutionResult result,
				ToolActivity.Status missingStatus, String detail) {
			List<ToolResponseMessage.ToolResponse> responses = result != null && !result.conversationHistory().isEmpty()
					&& result.conversationHistory().getLast() instanceof ToolResponseMessage message
							? message.getResponses() : List.of();
			for (int index = 0; index < requests.size(); index++) {
				if (index < responses.size()) {
					String data = responses.get(index).responseData();
					run.finishTool(requests.get(index), ToolActivity.resultStatus(data), data);
				} else {
					run.finishTool(requests.get(index), missingStatus, detail);
				}
			}
		}

		private ToolExecutionResult executeAdvertised(Prompt prompt, ChatResponse response, AssistantMessage message) {
			var options = (ToolCallingChatOptions) prompt.getOptions();
			Map<String, ToolCallback> advertised = options.getToolCallbacks().stream()
					.collect(Collectors.toMap(callback -> callback.getToolDefinition().name(), callback -> callback));
			var calls = message.getToolCalls();
			if (calls.stream().allMatch(call -> advertised.containsKey(call.name()))) {
				return delegate.executeToolCalls(prompt, response);
			}
			// A model may request a tool in the same batch that loads it. Only the callbacks
			// advertised for this round can execute, even if the load call runs first.
			List<String> keys = ToolCallDecisions.toolCallKeys(message);
			List<ToolCallDecision> decisions = new ArrayList<>();
			for (int i = 0; i < calls.size(); i++) {
				ToolCallback callback = advertised.get(calls.get(i).name());
				if (callback == null) {
					decisions.add(ToolCallDecision.deny(keys.get(i),
							"Tool unavailable in this round. Check the next round's tool list, or search and load it."));
				} else if (callback.getToolMetadata().requiresConfirmation()) {
					decisions.add(ToolCallDecision.deny(keys.get(i), "This tool requires confirmation. Request it separately."));
				} else {
					decisions.add(ToolCallDecision.allow(keys.get(i)));
				}
			}
			return delegate.executeToolCalls(prompt, response, new ToolCallDecisions(decisions));
		}
	}
}
