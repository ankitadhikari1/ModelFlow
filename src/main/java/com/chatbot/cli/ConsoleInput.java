package com.chatbot.cli;

import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Scanner;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.function.Predicate;

import org.jline.reader.EndOfFileException;
import org.jline.reader.UserInterruptException;
import org.jline.terminal.Attributes;
import org.jline.terminal.Terminal;
import org.jline.terminal.TerminalBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** Keeps chat, voice, and approval prompts on the same input reader. */
@Component
public class ConsoleInput {

	private static final Logger log = LoggerFactory.getLogger(ConsoleInput.class);

	private final Scanner scanner;
	private final boolean systemInput;
	private volatile CommandLineEditor editor;
	private final Map<UUID, Predicate<Boolean>> sharedApprovals = new HashMap<>();
	private CompletableFuture<Boolean> pendingApproval;

	public ConsoleInput() {
		this(System.in, true);
	}

	public ConsoleInput(InputStream in) {
		this(in, false);
	}

	private ConsoleInput(InputStream in, boolean systemInput) {
		this.scanner = new Scanner(in);
		this.systemInput = systemInput;
	}

	boolean openInteractive() {
		if (!systemInput || System.console() == null || "dumb".equals(System.getenv("TERM"))) {
			return false;
		}
		try {
			Terminal terminal = TerminalBuilder.builder().system(true).dumb(false).build();
			try {
				// Deliver Ctrl+C to the editor as a key. The terminal restores its original modes on close.
				Attributes attributes = terminal.getAttributes();
				attributes.setLocalFlag(Attributes.LocalFlag.ISIG, false);
				terminal.setAttributes(attributes);
				editor = new CommandLineEditor(terminal, System.getenv("NO_COLOR") == null);
			} catch (IOException | RuntimeException exception) {
				terminal.close();
				throw exception;
			}
			return true;
		} catch (IOException | RuntimeException exception) {
			log.debug("Could not initialize the terminal line editor", exception);
			return false;
		}
	}

	synchronized void closeInteractive() {
		CommandLineEditor current = editor;
		editor = null;
		if (current != null) {
			try {
				current.closeViewport();
				current.getTerminal().close();
			} catch (IOException exception) {
				log.debug("Could not close the terminal line editor", exception);
			}
		}
	}

	synchronized boolean printAbove(String text) {
		if (editor == null) {
			return false;
		}
		editor.printAbove(text);
		return true;
	}

	public void showNotification(String text) {
		if (!printAbove(text)) {
			System.out.println(text);
		}
	}

	synchronized void resetTranscript() {
		if (editor != null) {
			editor.resetTranscript();
		}
	}

	boolean showDiff(TerminalDiff diff) {
		CommandLineEditor current = editor;
		return current != null && current.showDiff(diff);
	}

	boolean showTools(TerminalToolCalls tools, int id, String name, com.chatbot.service.ToolActivity.Status status) {
		CommandLineEditor current = editor;
		return current != null && current.showTools(tools, id, name, status);
	}

	String readChatLine(String prompt) {
		return readLine(prompt, true);
	}

	/** Returns null at end of input or when the user interrupts the prompt. */
	public String readLine(String prompt) {
		try {
			return readLine(prompt, false);
		} catch (UserInterruptException exception) {
			return null;
		}
	}

	boolean setStatus(String text) {
		CommandLineEditor current = editor;
		if (current == null) {
			return false;
		}
		current.setStatus(text);
		return true;
	}

	void showTemporaryNotice(String text, Duration duration) {
		CommandLineEditor current = editor;
		if (current != null) {
			current.showTemporaryNotice(text, duration);
		}
	}

	public boolean hasLineEditor() {
		return editor != null;
	}

	int columns() {
		CommandLineEditor current = editor;
		return current == null ? 0 : current.getTerminal().getWidth();
	}

	void print(String text) {
		CommandLineEditor current = editor;
		if (current == null) {
			System.out.print(text);
		} else {
			current.writeOutput(text);
		}
	}

	void println(String text) {
		print(text + "\n");
	}

	void println() {
		print("\n");
	}

	void flush() {
		if (!hasLineEditor()) {
			System.out.flush();
		}
	}

	public boolean readApproval(String action) {
		if (!hasLineEditor()) {
			System.out.println();
			System.out.println("\u001B[33m" + approvalDetails(action) + "\u001B[0m");
			String answer = readLine("      Allow? [y/N] ");
			System.out.println();
			return answer != null && answer.trim().equalsIgnoreCase("y");
		}

		CompletableFuture<Boolean> approval = new CompletableFuture<>();
		if (Thread.currentThread().isInterrupted()) {
			return false;
		}
		UUID id = UUID.randomUUID();
		synchronized (this) {
			pendingApproval = approval;
			if (editor != null) editor.showApproval(id, approvalDetails(action), approval::complete);
			else printAbove(approvalDetails(action));
		}
		try {
			return approval.get() && !Thread.currentThread().isInterrupted();
		} catch (InterruptedException exception) {
			Thread.currentThread().interrupt();
			return false;
		} catch (ExecutionException exception) {
			return false;
		} finally {
			synchronized (this) {
				pendingApproval = null;
				if (editor != null) editor.closeApproval(id);
			}
		}
	}

	public synchronized void showSharedApproval(UUID id, String action, Predicate<Boolean> answer) {
		sharedApprovals.put(id, answer);
		if (editor != null) editor.showApproval(id, approvalDetails(action), answer);
		else printAbove(approvalDetails(action));
	}

	public synchronized void finishSharedApproval(UUID id, Boolean approved) {
		if (sharedApprovals.remove(id) != null) {
			String result = approved == null ? "closed" : approved ? "approved" : "rejected";
			printAbove("      Request " + result + ".");
			if (editor != null) editor.closeApproval(id);
		}
	}

	synchronized boolean answerApproval(String line) {
		String[] parts = line.split("\\s+", 2);
		boolean approve = parts[0].equalsIgnoreCase("approve");
		if (!approve && !parts[0].equalsIgnoreCase("deny")) {
			return false;
		}
		if (parts.length == 1) {
			if (pendingApproval != null && !pendingApproval.isDone()) {
				return pendingApproval.complete(approve);
			}
			if (sharedApprovals.isEmpty()) {
				return false;
			}
			printAbove("      Include the approval ID shown in the prompt.");
			return true;
		}
		UUID id;
		try {
			id = UUID.fromString(parts[1]);
		} catch (IllegalArgumentException exception) {
			return false;
		}
		Predicate<Boolean> answer = sharedApprovals.get(id);
		if (answer == null || !answer.test(approve)) {
			printAbove("      That approval is no longer pending.");
		}
		return true;
	}

	private String approvalDetails(String action) {
		return "      ⚠ Approval needed: " + action.replaceAll("[\\p{Cc}&&[^\\n\\t]]", "");
	}

	private String readLine(String prompt, boolean showCommands) {
		CommandLineEditor current = editor;
		if (current != null) {
			try {
				return current.readPrompt(prompt, showCommands);
			} catch (EndOfFileException exception) {
				return null;
			}
		}
		System.out.print(prompt);
		System.out.flush();
		return scanner.hasNextLine() ? scanner.nextLine() : null;
	}
}
