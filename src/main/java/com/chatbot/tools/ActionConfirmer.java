package com.chatbot.tools;

import org.springframework.stereotype.Component;

import com.chatbot.cli.ConsoleInput;

/**
 * Asks the user to approve risky actions (deleting, overwriting, running shell commands).
 * Anything other than an explicit "y" is treated as no, including end of input.
 */
@Component
public class ActionConfirmer {

	private static final String YELLOW = "\u001B[33m";
	private static final String RESET = "\u001B[0m";

	private final ConsoleInput console;

	public ActionConfirmer(ConsoleInput console) {
		this.console = console;
	}

	public synchronized boolean confirm(String action) {
		ToolText.beforePrompt();
		try {
			System.out.println();
			System.out.println(YELLOW + "      ⚠ Approval needed: " + action + RESET);
			String answer = console.readLine("      Allow? [y/N] ");
			System.out.println();
			return answer != null && answer.trim().equalsIgnoreCase("y");
		} finally {
			ToolText.afterPrompt();
		}
	}
}
