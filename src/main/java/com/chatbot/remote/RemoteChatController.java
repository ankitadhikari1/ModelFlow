package com.chatbot.remote;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.chatbot.cli.SlashCommand;
import com.chatbot.router.ModelType;
import com.chatbot.service.ApprovalService;
import com.chatbot.service.ApprovalService.Approval;
import com.chatbot.service.ChatRun;
import com.chatbot.service.ChatService;
import com.chatbot.service.SessionHistory;
import com.chatbot.service.UsageSummary;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

@RestController
@Profile("remote")
@RequestMapping("/api")
public class RemoteChatController {

	private final ChatService chat;
	private final ApprovalService approvals;
	private final java.util.function.Supplier<Map<ModelType, String>> models;
	private final boolean localThinking;
	private final Sinks.One<Boolean> workspaceShutdown = Sinks.one();

	@org.springframework.beans.factory.annotation.Autowired
	public RemoteChatController(ChatService chat, ApprovalService approvals, com.chatbot.models.ModelSelection selection,
			@Value("${agent.local.thinking:false}") boolean localThinking) {
		this(chat, approvals, () -> {
			var names = new java.util.EnumMap<ModelType, String>(ModelType.class);
			selection.all().forEach((slot, choice) -> names.put(slot, choice.model()));
			return Map.copyOf(names);
		}, localThinking);
	}

	RemoteChatController(ChatService chat, ApprovalService approvals, String localModel, String fastModel,
			String strongModel, boolean localThinking) {
		this(chat, approvals, () -> Map.of(ModelType.LOCAL, localModel, ModelType.CLOUD_FAST, fastModel,
				ModelType.CLOUD_STRONG, strongModel), localThinking);
	}

	private RemoteChatController(ChatService chat, ApprovalService approvals,
			java.util.function.Supplier<Map<ModelType, String>> models, boolean localThinking) {
		this.chat = chat;
		this.approvals = approvals;
		this.models = models;
		this.localThinking = localThinking;
	}

	@GetMapping("/workspace")
	public Workspace workspace(@RequestParam(required = false) UUID knownSession,
			@RequestParam(defaultValue = "-1") int knownTurns) {
		ChatService.Workspace snapshot = chat.workspace(knownSession, knownTurns);
		return new Workspace(snapshot.id(), snapshot.turns(), snapshot.runs().stream().map(this::withApprovalStatus).toList(),
				snapshot.model(), approvals.pending(), models.get(), localThinking);
	}

	@PutMapping("/workspace/model")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void selectModel(@RequestBody RoutingSelection selection) {
		chat.setForcedModel(selection.model());
	}

	@GetMapping("/usage")
	public UsageSummary usage(@RequestParam(required = false) UUID session) throws IOException {
		if (session == null) {
			return chat.overallUsage();
		}
		try {
			return chat.sessionUsage(session);
		} catch (IllegalArgumentException exception) {
			throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Session not found");
		}
	}

	@GetMapping("/workspace/commands")
	public List<SlashCommand> commands() {
		return SlashCommand.ALL.stream().filter(command -> !command.terminalOnly()).toList();
	}

	@PostMapping("/workspace/commands")
	public CommandResult command(@RequestBody CommandRequest request) throws IOException {
		String text = validatedMessage(request.command());
		SlashCommand.Invocation command = SlashCommand.parse(text);
		if (!command.known()) {
			return CommandResult.error("Unknown command " + command.enteredName() + ". Type /help to see available commands.");
		}
		String error = command.argumentError();
		if (error != null) {
			return CommandResult.error(error);
		}
		return switch (command.name()) {
			case SlashCommand.BROWSER_CONNECT, "/model", "/models", "/phone" -> CommandResult.error("Run this command in the host terminal.");
			case "/local", "/fast", "/cloud", "/auto" -> {
				chat.setForcedModel(command.routingOverride());
				yield new CommandResult(CommandAction.MESSAGE, command.routingMessage(), null, null);
			}
			case "/new", "/clear" -> CommandResult.session(chat.createWorkspaceSession());
			case "/resume" -> resume(command.argument());
			case "/delete" -> confirmDeletion(request.sessionId(), command.argument());
			case "/history" -> new CommandResult(CommandAction.HISTORY, null, null, chat.listSessions());
			case "/image" -> startImage(request.sessionId(), command.argument());
			case "/team" -> startTeam(request.sessionId(), command.argument(), request.localThinking());
			case "/private", "/public" -> privacyMode(request.sessionId(), "/private".equals(command.name()));
			case "/privacy" -> privacy(request.sessionId(), command.argument(), request.localThinking());
			case "/diff" -> new CommandResult(CommandAction.DIFF);
			case "/usage" -> {
				if (command.argument().isEmpty()) {
					yield new CommandResult(CommandAction.USAGE);
				}
				yield command.argument().equalsIgnoreCase("all") ? new CommandResult(CommandAction.USAGE_ALL)
						: CommandResult.error("Use /usage or /usage all.");
			}
			case "/help" -> new CommandResult(CommandAction.HELP);
			case "/listen" -> new CommandResult(CommandAction.LISTEN);
			case "/speak" -> new CommandResult(CommandAction.SPEAK);
			case "/exit", "/quit" -> new CommandResult(CommandAction.EXIT);
			default -> throw new IllegalStateException("Missing action for " + command.name());
		};
	}

	private CommandResult startImage(UUID sessionId, String prompt) throws IOException {
		if (sessionId == null) {
			return CommandResult.error("Open a chat before using /image.");
		}
		try {
			chat.submitImage(sessionId, prompt);
			return new CommandResult(CommandAction.RUN);
		} catch (IllegalArgumentException | IllegalStateException failure) {
			return CommandResult.error(failure.getMessage());
		}
	}

	private CommandResult privacyMode(UUID sessionId, boolean enabled) throws IOException {
		if (sessionId == null) {
			return CommandResult.error("Open a chat before changing private mode.");
		}
		try {
			chat.setPrivateMode(sessionId, enabled);
			return new CommandResult(CommandAction.MESSAGE, SlashCommand.privacyModeMessage(enabled), null, null);
		} catch (IllegalArgumentException exception) {
			return CommandResult.error(exception.getMessage());
		}
	}

	private CommandResult privacy(UUID sessionId, String argument, Boolean thinking) throws IOException {
		if (sessionId == null) {
			return CommandResult.error("Open a chat before using /privacy.");
		}
		try {
			if (argument.isBlank()) {
				chat.excludeLatestTurn(sessionId);
				return new CommandResult(CommandAction.MESSAGE, "Latest exchange excluded from future session context.", null, null);
			}
			chat.submitPrivateMessage(sessionId, argument, thinking);
			return new CommandResult(CommandAction.RUN);
		} catch (IllegalArgumentException | IllegalStateException exception) {
			return CommandResult.error(exception.getMessage());
		}
	}

	private CommandResult resume(String argument) throws IOException {
		if (argument.isBlank()) {
			return CommandResult.error("Use /resume <session ID>.");
		}
		try {
			return CommandResult.session(chat.resumeWorkspaceSession(argument));
		} catch (IllegalArgumentException failure) {
			return CommandResult.error(failure.getMessage());
		}
	}

	private CommandResult confirmDeletion(UUID current, String argument) throws IOException {
		try {
			UUID id = argument.isBlank() ? current : chat.resolveSessionId(argument);
			return id == null ? CommandResult.error("Open a chat before using /delete.")
					: new CommandResult(CommandAction.DELETE, null, id, null);
		} catch (IllegalArgumentException exception) {
			return CommandResult.error(exception.getMessage());
		}
	}

	private CommandResult startTeam(UUID sessionId, String task, Boolean thinking) throws IOException {
		if (task.isBlank()) {
			return CommandResult.error("Use /team <task>.");
		}
		if (sessionId == null) {
			return CommandResult.error("Open a chat before using /team.");
		}
		try {
			chat.submitMessage(sessionId, task, thinking, true);
			return new CommandResult(CommandAction.RUN);
		} catch (IllegalArgumentException failure) {
			return CommandResult.error("That chat is no longer available. Open a chat and try again.");
		}
	}

	@GetMapping(value = "/workspace/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
	public Flux<String> workspaceEvents() {
		Flux<String> changes = Flux.interval(Duration.ZERO, Duration.ofMillis(100)).onBackpressureLatest()
				.map(tick -> new WorkspaceRevision(chat.workspaceRevision(), approvals.revision())).distinctUntilChanged()
				.map(revision -> "changed");
		return changes.mergeWith(Flux.interval(Duration.ofSeconds(15)).map(tick -> "heartbeat"))
				.take(Duration.ofMinutes(5))
				.takeUntilOther(workspaceShutdown.asMono());
	}

	@EventListener(ContextClosedEvent.class)
	void closeWorkspaceStreams() {
		workspaceShutdown.tryEmitValue(true);
	}

	@PostMapping("/workspace/session")
	@ResponseStatus(HttpStatus.CREATED)
	public SessionReference createWorkspaceSession() throws IOException {
		return new SessionReference(chat.createWorkspaceSession());
	}

	@PutMapping("/workspace/session/{id}")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void selectWorkspaceSession(@PathVariable UUID id) throws IOException {
		try {
			chat.selectWorkspaceSession(id);
		} catch (IllegalArgumentException exception) {
			throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Session not found");
		}
	}

	@PostMapping("/sessions")
	@ResponseStatus(HttpStatus.CREATED)
	public SessionReference createSession() throws IOException {
		return new SessionReference(chat.createSession());
	}

	@GetMapping("/sessions")
	public List<SessionHistory.Summary> sessions() throws IOException {
		return chat.recentSessions();
	}

	@GetMapping("/sessions/{id}")
	public Transcript transcript(@PathVariable UUID id) throws IOException {
		try {
			List<ChatRun.Snapshot> runs = chat.sessionRuns(id).stream().map(this::withApprovalStatus).toList();
			return new Transcript(id, chat.sessionTurns(id), runs);
		} catch (IllegalArgumentException exception) {
			throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Session not found");
		}
	}

	@DeleteMapping("/sessions/{id}")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void deleteSession(@PathVariable UUID id) throws IOException {
		try {
			chat.deleteSession(id);
		} catch (IllegalArgumentException exception) {
			throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Session not found", exception);
		} catch (IllegalStateException exception) {
			throw new ResponseStatusException(HttpStatus.CONFLICT, exception.getMessage(), exception);
		}
	}

	@PostMapping("/sessions/{id}/messages")
	@ResponseStatus(HttpStatus.ACCEPTED)
	public RunReference message(@PathVariable UUID id, @RequestBody Message message) throws IOException {
		String text = validatedMessage(message.message());
		try {
			return new RunReference(chat.submitMessage(id, text, message.localThinking()));
		} catch (IllegalArgumentException exception) {
			throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Session not found");
		}
	}

	private String validatedMessage(String text) {
		if (text == null || text.isBlank() || text.length() > 64_000) {
			throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Send a message of 1 to 64000 characters");
		}
		return text.strip();
	}

	@GetMapping("/runs/{id}")
	public ChatRun.Snapshot run(@PathVariable UUID id) {
		ChatRun.Snapshot snapshot = chat.runStatus(id);
		if (snapshot == null) {
			throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Run not found");
		}
		return withApprovalStatus(snapshot);
	}

	@PostMapping("/runs/{id}/cancel")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void cancel(@PathVariable UUID id) {
		if (!chat.cancelRun(id)) {
			throw new ResponseStatusException(HttpStatus.CONFLICT, "Run is already stopped or finished");
		}
	}

	private ChatRun.Snapshot withApprovalStatus(ChatRun.Snapshot snapshot) {
		return snapshot.status() == ChatRun.Status.RUNNING && approvals.waiting(snapshot.id())
				? snapshot.waitingForApproval() : snapshot;
	}

	@GetMapping("/approvals")
	public List<Approval> pendingApprovals() {
		return approvals.pending();
	}

	@PostMapping("/approvals/{id}/decision")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void decide(@PathVariable UUID id, @RequestBody Decision request) {
		boolean approve = "approve".equals(request.decision());
		if (!approve && !"reject".equals(request.decision())) {
			throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Use approve or reject");
		}
		switch (approvals.decide(id, approve)) {
			case ACCEPTED -> { }
			case CLOSED -> throw new ResponseStatusException(HttpStatus.CONFLICT, "Approval is closed");
			case NOT_FOUND -> throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Approval is no longer pending");
		}
	}

	public record SessionReference(UUID id) {
	}

	public record Transcript(UUID id, List<SessionHistory.Turn> turns, List<ChatRun.Snapshot> runs) {
	}

	public record Workspace(UUID id, List<SessionHistory.Turn> turns, List<ChatRun.Snapshot> runs,
			ModelType model, List<Approval> approvals, Map<ModelType, String> models, boolean localThinking) {
	}

	private record WorkspaceRevision(long chat, long approvals) {
	}

	public record Message(String message, Boolean localThinking) {
	}

	public record CommandRequest(String command, UUID sessionId, Boolean localThinking) {
	}

	public record RoutingSelection(ModelType model) {
	}

	public enum CommandAction {
		MESSAGE, ERROR, SESSION, DELETE, HISTORY, RUN, DIFF, USAGE, USAGE_ALL, HELP, LISTEN, SPEAK, EXIT
	}

	public record CommandResult(CommandAction action, String message, UUID sessionId, List<SessionHistory.Summary> sessions) {

		CommandResult(CommandAction action) {
			this(action, null, null, null);
		}

		static CommandResult error(String message) {
			return new CommandResult(CommandAction.ERROR, message, null, null);
		}

		static CommandResult session(UUID id) {
			return new CommandResult(CommandAction.SESSION, null, id, null);
		}
	}

	public record RunReference(UUID id, String receipt) {
		RunReference(UUID id) {
			this(id, "Message queued in ModelFlow.");
		}
	}

	public record Decision(String decision) {
	}
}
