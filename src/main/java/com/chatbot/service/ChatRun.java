package com.chatbot.service;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

import com.chatbot.router.ModelType;

/** Identifies a chat turn, including the tool calls that may pause it. */
public final class ChatRun {

	private static final ThreadLocal<ChatRun> TOOL_RUN = new ThreadLocal<>();
	private static final int THINKING_LIMIT = 16_000;
	private static final int DIFF_DETAIL_LIMIT = 256_000;
	private static final int TOOL_INPUT_LIMIT = 4_000;
	private static final int TOOL_RESULT_LIMIT = 8_000;
	private static final int TOOL_DETAIL_LIMIT = 256_000;

	private final UUID id = UUID.randomUUID();
	private final boolean terminal;
	private final String message;
	private final String imageModel;
	private final ChatControl control;
	private final Runnable onChange;
	private final StringBuilder streamed = new StringBuilder();
	private final StringBuilder thinking = new StringBuilder();
	private final List<FileChange> fileChanges = new ArrayList<>();
	private final List<ToolActivity> tools = new ArrayList<>();
	private int diffDetailSize;
	private int toolDetailSize;
	private boolean thinkingTruncated;
	private String progress;
	private int pendingApprovals;
	private Snapshot snapshot;
	private int turnIndex = -1;

	ChatRun(UUID sessionId, String message, boolean terminal, ChatControl control, Runnable onChange, String imageModel) {
		this.terminal = terminal;
		this.message = message;
		this.imageModel = imageModel;
		this.control = control;
		this.onChange = onChange;
		update(sessionId, Status.QUEUED, null, null);
	}

	public UUID id() {
		return id;
	}

	String imageModel() {
		return imageModel;
	}

	public boolean terminal() {
		return terminal;
	}

	public synchronized Snapshot snapshot() {
		return snapshot.status().isFinished() ? snapshot
				: snapshot(snapshot.sessionId(), snapshot.status(), null, snapshot.detail());
	}

	synchronized void start(UUID sessionId, int turnIndex) {
		this.turnIndex = turnIndex;
		update(sessionId, Status.RUNNING, null, null);
	}

	synchronized void append(String text) {
		streamed.append(text);
		progress = null;
	}

	synchronized boolean appendThinking(String text) {
		if (thinkingTruncated || (thinking.isEmpty() && text.isBlank())) {
			return false;
		}
		int length = Math.min(text.length(), THINKING_LIMIT - thinking.length());
		thinkingTruncated = length < text.length();
		if (thinkingTruncated && length > 0 && Character.isHighSurrogate(text.charAt(length - 1))) {
			length--;
		}
		thinking.append(text, 0, length);
		progress = null;
		return true;
	}

	synchronized void progress(String text) {
		progress = text;
	}

	ToolActivity requestTool(String name, String arguments) {
		ToolActivity activity;
		synchronized (this) {
			activity = new ToolActivity(tools.size(), preview(name, 200),
					toolPreview(arguments == null || arguments.isBlank() ? "{}" : arguments, TOOL_INPUT_LIMIT),
					ToolActivity.Status.REQUESTED, null);
			tools.add(activity);
		}
		publishTool(activity);
		return activity;
	}

	void finishTool(ToolActivity request, ToolActivity.Status status, String result) {
		ToolActivity activity;
		synchronized (this) {
			activity = request.finish(status, toolPreview(result, TOOL_RESULT_LIMIT));
			tools.set(activity.id(), activity);
			if (tools.stream().noneMatch(tool -> tool.status() == ToolActivity.Status.REQUESTED)) {
				progress = "Waiting for model…";
			}
		}
		publishTool(activity);
	}

	synchronized ToolActivity lastTool() {
		return tools.isEmpty() ? null : tools.getLast();
	}

	private void publishTool(ToolActivity activity) {
		onChange.run();
		control.showToolActivity(activity);
	}

	private String toolPreview(String text, int limit) {
		int available = Math.min(limit, Math.max(0, TOOL_DETAIL_LIMIT - toolDetailSize));
		String preview = preview(text, available);
		toolDetailSize += preview == null ? 0 : preview.length();
		return preview;
	}

	private static String preview(String text, int limit) {
		if (text == null || text.length() <= limit) {
			return text;
		}
		int end = limit > 0 && Character.isHighSurrogate(text.charAt(limit - 1)) ? limit - 1 : limit;
		return text.substring(0, end) + "\n… (truncated)";
	}

	public void approvalStarted() {
		changeApprovals(1);
	}

	public void approvalFinished() {
		changeApprovals(-1);
	}

	private void changeApprovals(int change) {
		boolean waiting;
		synchronized (this) {
			pendingApprovals += change;
			waiting = pendingApprovals > 0;
		}
		onChange.run();
		control.showApprovalStatus(waiting);
	}

	public boolean recordFileChange(FileChange change) {
		synchronized (this) {
			int size = change.detailSize();
			if (size > DIFF_DETAIL_LIMIT - diffDetailSize) {
				change = change.withoutDetails();
			} else {
				diffDetailSize += size;
			}
			fileChanges.add(change);
			if (snapshot.status().isFinished()) {
				snapshot = snapshot.withFileChanges(fileChanges());
			}
		}
		onChange.run();
		return control.showFileChange(change);
	}

	synchronized List<FileChange> fileChanges() {
		return List.copyOf(fileChanges);
	}

	synchronized void update(UUID sessionId, Status status, String reply, String detail) {
		snapshot = snapshot(sessionId, status, reply, detail);
		if (status.isFinished()) {
			streamed.setLength(0);
			thinking.setLength(0);
		}
	}

	private Snapshot snapshot(UUID sessionId, Status status, String reply, String detail) {
		String output = reply == null && !streamed.isEmpty() ? streamed.toString() : reply;
		String thought = thinking.isEmpty() ? null : thinking.toString();
		Snapshot current = new Snapshot(id, sessionId, status, message, output, detail, turnIndex, control.selectedModel(),
				thought, thinkingTruncated, status.isFinished() ? null : progress, fileChanges(), List.copyOf(tools), imageModel);
		return pendingApprovals > 0 ? current.waitingForApproval() : current;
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
			int turnIndex, ModelType model, String thinking, boolean thinkingTruncated, String progress,
			List<FileChange> fileChanges, List<ToolActivity> tools, String imageModel) {
		public Snapshot waitingForApproval() {
			return status == Status.RUNNING
					? new Snapshot(id, sessionId, Status.WAITING_FOR_APPROVAL, message, reply, detail, turnIndex,
							model, thinking, thinkingTruncated, progress, fileChanges, tools, imageModel) : this;
		}

		Snapshot withFileChanges(List<FileChange> changes) {
			return new Snapshot(id, sessionId, status, message, reply, detail, turnIndex, model, thinking,
					thinkingTruncated, progress, changes, tools, imageModel);
		}
	}
}
