package com.chatbot.tools;

import org.springframework.stereotype.Component;

import com.chatbot.cli.ConsoleInput;

/**
 * Asks the user to approve risky actions (deleting, overwriting, running shell commands).
 * Anything other than an explicit "y" is treated as no, including end of input.
 */
@Component
public class ActionConfirmer {

	private final ConsoleInput console;

	public ActionConfirmer(ConsoleInput console) {
		this.console = console;
	}

	public synchronized boolean confirm(String action) {
		ToolText.beforePrompt();
		try {
			return console.readApproval(action);
		} finally {
			ToolText.afterPrompt();
		}
	}
}
