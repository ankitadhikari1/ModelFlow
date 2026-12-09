package com.chatbot.tools;

import java.util.Optional;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.chatbot.cli.ConsoleInput;
import com.chatbot.service.ApprovalService;
import com.chatbot.service.ChatRun;

/**
 * Asks the user to approve risky actions (deleting, overwriting, running shell commands).
 * An action proceeds only after an explicit approval.
 */
@Component
public class ActionConfirmer {

	private final ConsoleInput console;
	private final Optional<ApprovalService> approvals;

	public ActionConfirmer(ConsoleInput console) {
		this(console, Optional.empty());
	}

	@Autowired
	public ActionConfirmer(ConsoleInput console, Optional<ApprovalService> approvals) {
		this.console = console;
		this.approvals = approvals;
	}

	public boolean confirm(String action) {
		ChatRun run = ChatRun.currentToolRun();
		if (run != null && !run.terminal()) {
			return approvals.isPresent() && approvals.get().request(run, action, sharedConsole());
		}
		return confirmInTerminal(action, run);
	}

	private synchronized boolean confirmInTerminal(String action, ChatRun run) {
		if (run != null && console.hasLineEditor() && approvals.isPresent()) {
			return approvals.get().request(run, action, console);
		}
		if (run == null) {
			ToolText.beforePrompt();
		} else {
			run.approvalStarted();
		}
		try {
			return console.readApproval(action);
		} finally {
			if (run == null) {
				ToolText.afterPrompt();
			} else {
				run.approvalFinished();
			}
		}
	}

	private ConsoleInput sharedConsole() {
		return console.hasLineEditor() ? console : null;
	}
}
