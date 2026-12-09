package com.chatbot.remote;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

import org.springframework.context.annotation.Profile;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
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

import com.chatbot.service.ApprovalService;
import com.chatbot.service.ApprovalService.Approval;
import com.chatbot.service.ChatRun;
import com.chatbot.service.ChatService;
import com.chatbot.service.SessionHistory;
import com.chatbot.router.ModelType;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

@RestController
@Profile("remote")
@RequestMapping("/api")
public class RemoteChatController {

	private final ChatService chat;
	private final ApprovalService approvals;
	private final Sinks.One<Boolean> workspaceShutdown = Sinks.one();

	public RemoteChatController(ChatService chat, ApprovalService approvals) {
		this.chat = chat;
		this.approvals = approvals;
	}

	@GetMapping("/workspace")
	public Workspace workspace(@RequestParam(required = false) UUID knownSession,
			@RequestParam(defaultValue = "-1") int knownTurns) {
		ChatService.Workspace snapshot = chat.workspace(knownSession, knownTurns);
		return new Workspace(snapshot.id(), snapshot.turns(), snapshot.runs().stream().map(this::withApprovalStatus).toList(),
				snapshot.model(), approvals.pending());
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

	@PostMapping("/sessions/{id}/messages")
	@ResponseStatus(HttpStatus.ACCEPTED)
	public RunReference message(@PathVariable UUID id, @RequestBody Message message) throws IOException {
		String text = validatedMessage(message);
		try {
			return new RunReference(chat.submitMessage(id, text));
		} catch (IllegalArgumentException exception) {
			throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Session not found");
		}
	}

	@GetMapping("/sessions/latest")
	public LatestSession latestSession() throws IOException {
		return chat.recentSessions().stream().findFirst()
				.map(session -> new LatestSession(session.id(), shortTitle(session.firstMessage())))
				.orElseGet(() -> new LatestSession(null, ""));
	}

	private String shortTitle(String message) {
		String title = message.strip().lines().findFirst().orElse("New chat");
		return title.codePointCount(0, title.length()) <= 72 ? title
				: title.substring(0, title.offsetByCodePoints(0, 71)) + "…";
	}

	@PostMapping("/sessions/with-message")
	@ResponseStatus(HttpStatus.ACCEPTED)
	public RunReference createWithMessage(@RequestBody Message message) throws IOException {
		String text = validatedMessage(message);
		return new RunReference(chat.submitMessage(chat.createSession(), text));
	}

	private String validatedMessage(Message message) {
		String text = message.message();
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
			ModelType model, List<Approval> approvals) {
	}

	private record WorkspaceRevision(long chat, long approvals) {
	}

	public record LatestSession(UUID id, String title) {
	}

	public record Message(String message) {
	}

	public record RunReference(UUID id, String receipt) {
		RunReference(UUID id) {
			this(id, "Message queued in ModelFlow.");
		}
	}

	public record Decision(String decision) {
	}
}
