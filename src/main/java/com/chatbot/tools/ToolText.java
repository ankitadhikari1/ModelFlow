package com.chatbot.tools;

import com.chatbot.service.ChatRun;

/** Small helpers shared by the tool classes. */
public final class ToolText {

	public interface OutputListener {
		void announce(String action, String detail);
		void beforePrompt();
		void afterPrompt();
	}

	private static final String BOLD = "\u001B[1m";
	private static final String GREEN = "\u001B[32m";
	private static final String RESET = "\u001B[0m";

	static final int MAX_OUTPUT_CHARS = 4_000;

	private static volatile OutputListener listener;

	private ToolText() {
	}

	public static void setOutputListener(OutputListener outputListener) {
		listener = outputListener;
	}

	/** Cuts long output so one tool result cannot flood the model's context window. */
	static String truncate(String text, int maxChars) {
		if (text.length() <= maxChars) {
			return text;
		}
		return text.substring(0, maxChars) + "\n...[truncated, " + (text.length() - maxChars) + " more characters]";
	}

	/** Shows the user what the agent is doing, e.g. "● Explored '*.pdf' in /Users/..." */
	public static void announce(String text) {
		announce(text, "");
	}

	/** Shows the user what the agent is doing with a bold verb and detail. */
	public static void announce(String action, String detail) {
		ChatRun run = ChatRun.currentToolRun();
		if (run != null && !run.terminal()) {
			return;
		}
		OutputListener active = listener;
		if (active != null) {
			active.announce(action, detail);
			return;
		}
		String suffix = isBlank(detail) ? "" : " " + detail;
		System.out.println(GREEN + "      ● " + RESET + BOLD + action + RESET + suffix);
	}

	static void beforePrompt() {
		OutputListener active = listener;
		if (active != null) {
			active.beforePrompt();
		}
	}

	static void afterPrompt() {
		OutputListener active = listener;
		if (active != null) {
			active.afterPrompt();
		}
	}

	/** Errors go back to the model as text so it can correct itself and try again. */
	static String error(Exception exception) {
		String message = exception.getMessage();
		return "ERROR: " + (message != null ? message : exception.getClass().getSimpleName());
	}

	static boolean isBlank(String text) {
		return text == null || text.isBlank();
	}
}
