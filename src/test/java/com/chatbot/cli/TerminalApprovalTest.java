package com.chatbot.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.jline.terminal.Size;
import org.jline.terminal.impl.DumbTerminal;
import org.jline.utils.AttributedString;
import org.junit.jupiter.api.Test;

class TerminalApprovalTest {
	@Test
	void temporaryNoticeExpiresWhileTheTerminalIsIdle() throws Exception {
		var input = new ByteArrayInputStream(new byte[0]);
		var output = new ByteArrayOutputStream();
		try (var terminal = new DumbTerminal("test", "xterm", input, output, StandardCharsets.UTF_8)) {
			terminal.setSize(new Size(90, 24));
			var editor = new CommandLineEditor(terminal, false);
			try {
				String notice = "Browser PIN: 0123";
				String divider = new AttributedString("  " + "─".repeat(85)).toAnsi(terminal);
				editor.showTemporaryNotice(notice, Duration.ofMillis(100));
				String display = output.toString(StandardCharsets.UTF_8);
				assertTrue(display.contains(notice));
				long deadline = System.nanoTime() + Duration.ofSeconds(3).toNanos();
				while (!display.contains(divider) && System.nanoTime() < deadline) {
					Thread.sleep(10);
					display = output.toString(StandardCharsets.UTF_8);
				}
				assertTrue(display.indexOf(divider, display.indexOf(notice)) >= 0,
						"The divider should replace the PIN. Display: " + display.replace("\u001b", "<ESC>"));
			} finally {
				editor.closeViewport();
			}
		}
	}

	@Test
	void arrowKeysResolveDisplayedRequestsAndPreserveTheComposer() throws Exception {
		String keys = "\rDraft\033[B\r\033[B\033[B\r\r";
		var input = new ByteArrayInputStream(keys.getBytes(StandardCharsets.UTF_8));
		var output = new ByteArrayOutputStream();
		try (var terminal = new DumbTerminal("test", "xterm", input, output, StandardCharsets.UTF_8)) {
			terminal.setSize(new Size(90, 24));
			var editor = new CommandLineEditor(terminal, false);
			try {
				List<String> decisions = new ArrayList<>();
				var expired = UUID.randomUUID();
				editor.showApproval(expired, "Expired action", choice -> decisions.add("expired"));
				editor.showApproval(UUID.randomUUID(), "First action", choice -> decisions.add("first " + choice));
				editor.showApproval(UUID.randomUUID(), "Second action", choice -> decisions.add("second " + choice));
				editor.closeApproval(expired);
				assertEquals("Draft", editor.readPrompt("You ❯ ", true));
				assertEquals(List.of("first true", "second false"), decisions);
				String display = output.toString(StandardCharsets.UTF_8);
				assertTrue(display.contains("Approve") && display.contains("Deny"), display);
			} finally {
				editor.closeViewport();
			}
		}
	}
}
