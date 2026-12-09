package com.chatbot.service;

import java.util.UUID;
import java.util.function.Supplier;

/** Identifies a chat turn, including the tool calls that may pause it. */
public final class ChatRun {

	private static final ThreadLocal<ChatRun> TOOL_RUN = new ThreadLocal<>();

	private final UUID id = UUID.randomUUID();
	private final boolean terminal;
	private final String message;
	private final ChatControl control;
	private final StringBuilder streamed = new StringBuilder();
	private Snapshot snapshot;
	private int turnIndex = -1;

	ChatRun(UUID sessionId, String message, boolean terminal, ChatControl control) {
		this.terminal = terminal;
		this.message = message;
		this.control = control;
		update(sessionId, Status.QUEUED, null, null);
	}

	public UUID id() {
		return id;
	}

	public boolean terminal() {
		return terminal;
	}

	public synchronized Snapshot snapshot() {
		if (!snapshot.status().isFinished() && !streamed.isEmpty()) {
			return new Snapshot(id, snapshot.sessionId(), snapshot.status(), message, streamed.toString(),
					snapshot.detail(), turnIndex);
		}
		return snapshot;
	}

	synchronized void start(UUID sessionId, int turnIndex) {
		this.turnIndex = turnIndex;
		update(sessionId, Status.RUNNING, null, null);
	}

	synchronized void append(String text) {
		streamed.append(text);
	}

	synchronized void update(UUID sessionId, Status status, String reply, String detail) {
		String output = reply == null && !streamed.isEmpty() ? streamed.toString() : reply;
		snapshot = new Snapshot(id, sessionId, status, message, output, detail, turnIndex);
		if (status.isFinished()) {
			streamed.setLength(0);
		}
	}

	boolean cancel() {
		return control.cancel();
	}

	public static ChatRun currentToolRun() {
		return TOOL_RUN.get();
	}

	<T> T withToolContext(Supplier<T> callback) {
		ChatRun previous = TOOL_RUN.get();
		TOOL_RUN.set(this);
		try {
			return callback.get();
		} finally {
			if (previous == null) {
				TOOL_RUN.remove();
			} else {
				TOOL_RUN.set(previous);
			}
		}
	}

	public enum Status {
		QUEUED, RUNNING, WAITING_FOR_APPROVAL, COMPLETED, FAILED, CANCELLED;

		boolean isFinished() {
			return this == COMPLETED || this == FAILED || this == CANCELLED;
		}
	}

	public record Snapshot(UUID id, UUID sessionId, Status status, String message, String reply, String detail,
			int turnIndex) {
		public Snapshot waitingForApproval() {
			return status == Status.RUNNING
					? new Snapshot(id, sessionId, Status.WAITING_FOR_APPROVAL, message, reply, detail, turnIndex) : this;
		}
	}
}
