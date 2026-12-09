package com.chatbot.service;

import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CancellationException;

import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;

import com.chatbot.router.ModelType;

/** Cancels one chat request and keeps later requests from overlapping its tool calls. */
public final class ChatControl {

	private final Set<Thread> toolThreads = new HashSet<>();
	private final ModelType preferredModel;
	private volatile ModelType selectedModel;
	private volatile boolean cancelled;
	private volatile boolean actionStarted;
	private boolean finished;
	private Thread owner;
	private volatile ChatRun run;

	public ChatControl() {
		this(null);
	}

	public ChatControl(ModelType preferredModel) {
		this.preferredModel = preferredModel;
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
		if (interrupted) {
			Thread.currentThread().interrupt();
		}
	}

	ToolCallback guard(ToolCallback delegate, boolean changesState) {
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
				Thread thread = Thread.currentThread();
				synchronized (ChatControl.this) {
					checkCancelled();
					if (finished) {
						throw new CancellationException("Request finished");
					}
					toolThreads.add(thread);
					actionStarted |= changesState;
				}
				try {
					return run.withToolContext(() -> delegate.call(input, context));
				} finally {
					synchronized (ChatControl.this) {
						toolThreads.remove(thread);
						ChatControl.this.notifyAll();
					}
				}
			}
		};
	}
}
