package com.chatbot.service;

import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

import io.modelcontextprotocol.spec.McpError;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.execution.ToolExecutionException;
import org.springframework.ai.tool.metadata.ToolMetadata;

import tools.jackson.core.JacksonException;

import com.chatbot.router.ModelType;

/** Cancels one chat request and keeps later requests from overlapping its tool calls. */
public final class ChatControl {

	private static final Logger log = LoggerFactory.getLogger(ChatControl.class);

	private final Set<Thread> toolThreads = new HashSet<>();
	private final ModelType preferredModel;
	private final Boolean localThinking;
	private final boolean privateContext;
	private volatile ModelType selectedModel;
	private volatile boolean cancelled;
	private volatile boolean actionStarted;
	private boolean finished;
	private Thread owner;
	private volatile ChatRun run;
	private volatile Predicate<FileChange> fileChangeListener;
	private volatile Consumer<ToolActivity> toolListener;
	private volatile Consumer<Boolean> approvalListener;
	private volatile Consumer<ChatRun> startListener;

	public ChatControl() {
		this(null);
	}

	public ChatControl(ModelType preferredModel) {
		this(preferredModel, false);
	}

	public ChatControl(ModelType preferredModel, boolean privateContext) {
		this(preferredModel, null, privateContext);
	}

	ChatControl(ModelType preferredModel, Boolean localThinking, boolean privateContext) {
		this.preferredModel = preferredModel;
		this.localThinking = localThinking;
		this.privateContext = privateContext;
	}

	Boolean localThinking() {
		return localThinking;
	}

	boolean privateContext() {
		return privateContext;
	}

	ModelType preferredModel() {
		return preferredModel;
	}

	void selectModel(ModelType model) {
		selectedModel = model;
	}

	public ModelType selectedModel() {
		return selectedModel;
	}

	public synchronized boolean cancel() {
		if (cancelled || finished) {
			return false;
		}
		cancelled = true;
		if (owner != null) {
			owner.interrupt();
		}
		toolThreads.forEach(Thread::interrupt);
		return true;
	}

	public boolean isCancelled() {
		return cancelled;
	}

	public boolean actionStarted() {
		return actionStarted;
	}

	public void onFileChange(Predicate<FileChange> listener) {
		fileChangeListener = listener;
	}

	public void onToolActivity(Consumer<ToolActivity> listener) {
		toolListener = listener;
	}

	public void onApprovalStatus(Consumer<Boolean> listener) {
		approvalListener = listener;
	}

	public void onRunStarted(Consumer<ChatRun> listener) {
		startListener = listener;
	}

	void showStarted() {
		notifyListener(startListener, run);
	}

	void showToolActivity(ToolActivity activity) {
		notifyListener(toolListener, activity);
	}

	void showApprovalStatus(boolean waiting) {
		notifyListener(approvalListener, waiting);
	}

	private <T> void notifyListener(Consumer<T> listener, T update) {
		if (listener != null) {
			try {
				listener.accept(update);
			} catch (RuntimeException exception) {
				log.debug("Could not render activity for chat run {}", run.id(), exception);
			}
		}
	}

	ChatRun run() {
		return run;
	}

	boolean showFileChange(FileChange change) {
		Predicate<FileChange> listener = fileChangeListener;
		try {
			return listener != null && listener.test(change);
		} catch (RuntimeException exception) {
			log.debug("Could not render a file change for chat run {}", run.id(), exception);
			return false;
		}
	}

	synchronized void start(ChatRun run) {
		checkCancelled();
		this.run = run;
		owner = Thread.currentThread();
	}

	void checkCancelled() {
		if (cancelled) {
			throw new CancellationException("Request stopped");
		}
	}

	synchronized void commit() {
		checkCancelled();
		finished = true;
	}

	synchronized void close() {
		finished = true;
		owner = null;
		boolean interrupted = false;
		while (!toolThreads.isEmpty()) {
			try {
				wait();
			} catch (InterruptedException exception) {
				interrupted = true;
			}
		}
		fileChangeListener = null;
		toolListener = null;
		approvalListener = null;
		startListener = null;
		if (interrupted) {
			Thread.currentThread().interrupt();
		}
	}

	<T> T executeToolBatch(Supplier<T> callback) {
		Thread thread = Thread.currentThread();
		synchronized (this) {
			checkCancelled();
			if (finished) {
				throw new CancellationException("Request finished");
			}
			toolThreads.add(thread);
		}
		try {
			return run.withToolContext(callback);
		} finally {
			synchronized (this) {
				toolThreads.remove(thread);
				notifyAll();
			}
		}
	}

	ToolCallback guard(ToolCallback delegate, boolean changesState) {
		return guard(delegate, changesState, input -> null);
	}

	ToolCallback guard(ToolCallback delegate, boolean changesState, Function<String, String> refusal) {
		return new ToolCallback() {
			@Override
			public ToolDefinition getToolDefinition() {
				return delegate.getToolDefinition();
			}

			@Override
			public ToolMetadata getToolMetadata() {
				return delegate.getToolMetadata();
			}

			@Override
			public String call(String input) {
				return call(input, null);
			}

			@Override
			public String call(String input, ToolContext context) {
				synchronized (ChatControl.this) {
					checkCancelled();
					if (finished) {
						throw new CancellationException("Request finished");
					}
					actionStarted |= changesState;
				}
				String reason = refusal.apply(input);
				checkCancelled();
				if (reason != null) {
					return reason;
				}
				try {
					return delegate.call(input, context);
				} catch (ToolExecutionException exception) {
					if (exception.getCause() instanceof JacksonException) {
						return "Invalid arguments for " + getToolDefinition().name()
								+ ". Use the parameter names and value types from the tool schema.";
					}
					throw exception;
				} catch (McpError exception) {
					return "The MCP call failed at the protocol level. Verify its outcome before retrying.";
				}
			}
		};
	}
}
