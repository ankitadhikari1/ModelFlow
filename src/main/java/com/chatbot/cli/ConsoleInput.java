package com.chatbot.cli;

import java.io.IOException;
import java.io.InputStream;
import java.util.Scanner;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;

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

	boolean hasLineEditor() {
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
		String details = "      ⚠ Approval needed: " + action
				.replaceAll("[\\p{Cc}&&[^\\n\\t]]", "");
		if (!hasLineEditor()) {
			System.out.println();
			System.out.println("\u001B[33m" + details + "\u001B[0m");
			String answer = readLine("      Allow? [y/N] ");
			System.out.println();
			return answer != null && answer.trim().equalsIgnoreCase("y");
		}

		CompletableFuture<Boolean> approval = new CompletableFuture<>();
		synchronized (this) {
			if (Thread.currentThread().isInterrupted()) {
				return false;
			}
			pendingApproval = approval;
			printAbove(details + "\n      Type approve or deny, or press Ctrl+C to stop.");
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
			}
		}
	}

	synchronized boolean answerApproval(String line) {
		if (pendingApproval == null || pendingApproval.isDone()) {
			return false;
		}
		if (line.equalsIgnoreCase("approve")) {
			return pendingApproval.complete(true);
		}
		if (line.equalsIgnoreCase("deny")) {
			return pendingApproval.complete(false);
		}
		return false;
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
