package com.chatbot.service;

import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

import com.chatbot.cli.ConsoleInput;

@Service
@Profile("remote")
public class ApprovalService {

	private final ConcurrentHashMap<UUID, Pending> requests = new ConcurrentHashMap<>();
	private final Duration timeout;
	private final ApplicationEventPublisher events;
	private final AtomicLong revision = new AtomicLong();

	public ApprovalService(Duration timeout) {
		this(timeout, event -> {});
	}

	@Autowired
	public ApprovalService(@Value("${chatbot.remote.approval-timeout:5m}") Duration timeout,
			ApplicationEventPublisher events) {
		if (timeout.toMillis() <= 0) {
			throw new IllegalArgumentException("Approval timeout must be positive");
		}
		this.timeout = timeout;
		this.events = events;
	}

	public boolean request(ChatRun run, String action, ConsoleInput console) {
		if (Thread.currentThread().isInterrupted()) {
			return false;
		}
		ChatRun.Snapshot snapshot = run.snapshot();
		Approval approval = new Approval(UUID.randomUUID(), snapshot.sessionId(), run.id(), action,
				Instant.now().plus(timeout));
		Pending pending = new Pending(approval);
		Predicate<Boolean> answer = allowed -> resolve(pending, allowed) == DecisionResult.ACCEPTED;
		requests.put(approval.id(), pending);
		revision.incrementAndGet();
		run.approvalStarted();
		try {
			if (console != null) {
				console.showSharedApproval(approval.id(), action, answer);
			}
			events.publishEvent(new ApprovalRequested(approval));
			return pending.decision.get(timeout.toMillis(), TimeUnit.MILLISECONDS)
					&& !Thread.currentThread().isInterrupted();
		} catch (InterruptedException exception) {
			Thread.currentThread().interrupt();
			return false;
		} catch (ExecutionException | TimeoutException exception) {
			return false;
		} finally {
			boolean closed = pending.decision.complete(false);
			requests.remove(approval.id());
			revision.incrementAndGet();
			if (console != null) {
				console.finishSharedApproval(approval.id(), closed ? null : pending.decision.getNow(false));
			}
			run.approvalFinished();
		}
	}

	public List<Approval> pending() {
		return requests.values().stream().filter(Pending::isOpen).map(pending -> pending.approval)
				.sorted(Comparator.comparing(Approval::expiresAt)).toList();
	}

	public boolean waiting(UUID runId) {
		return requests.values().stream().anyMatch(pending -> pending.approval.runId().equals(runId) && pending.isOpen());
	}

	public boolean isPending(UUID id) {
		Pending pending = requests.get(id);
		return pending != null && pending.isOpen();
	}

	public DecisionResult decide(UUID id, boolean approve) {
		Pending pending = requests.get(id);
		return pending == null ? DecisionResult.NOT_FOUND : resolve(pending, approve);
	}

	public long revision() {
		return revision.get();
	}

	private DecisionResult resolve(Pending pending, boolean approve) {
		DecisionResult result = pending.decide(approve);
		if (result == DecisionResult.ACCEPTED) {
			revision.incrementAndGet();
		}
		return result;
	}

	private static final class Pending {
		private final Approval approval;
		private final CompletableFuture<Boolean> decision = new CompletableFuture<>();

		private Pending(Approval approval) {
			this.approval = approval;
		}

		private boolean isOpen() {
			return !decision.isDone() && Instant.now().isBefore(approval.expiresAt());
		}

		private synchronized DecisionResult decide(boolean approve) {
			return isOpen() && decision.complete(approve) ? DecisionResult.ACCEPTED : DecisionResult.CLOSED;
		}
	}

	public record Approval(UUID id, UUID sessionId, UUID runId, String action, Instant expiresAt) {
	}

	public record ApprovalRequested(Approval approval) {
	}

	public enum DecisionResult {
		ACCEPTED, CLOSED, NOT_FOUND
	}
}
