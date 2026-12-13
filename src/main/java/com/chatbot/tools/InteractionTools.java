package com.chatbot.tools;

import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.ai.tool.execution.ToolCallResultConverter;
import org.springframework.stereotype.Component;

import com.chatbot.cli.ConsoleInput;

@Component
public final class InteractionTools {

	private static final int MAX_CLIPBOARD_BYTES = 32 * 1024;

	private final ActionConfirmer confirmer;
	private final ConsoleInput console;

	public InteractionTools(ActionConfirmer confirmer, ConsoleInput console) {
		this.confirmer = confirmer;
		this.console = console;
	}

	@Tool(returnDirect = true, resultConverter = PlainText.class,
			description = "Ask the user one question and end this turn. The user can answer as their next chat message. "
					+ "Call this tool by itself when more input is required.")
	public String promptUser(@ToolParam(description = "Question to show to the user") String question) {
		return ToolText.isBlank(question) ? "ERROR: provide a question." : ToolText.truncate(question.strip(), 1000);
	}

	@Tool(description = "Ask the user a yes/no question through the existing interactive approval dialog.")
	public String confirmWithUser(@ToolParam(description = "Yes/no question to ask the user") String question) {
		if (ToolText.isBlank(question) || question.length() > 1000) {
			return "ERROR: provide a question of up to 1,000 characters.";
		}
		return confirmer.confirm(question) ? "The user confirmed." : "The user did not confirm.";
	}

	@Tool(description = "Show a desktop notification on the computer running ModelFlow (macOS, Windows, or Linux "
			+ "with notify-send). Falls back to a message in the ModelFlow console.")
	public String sendNotification(@ToolParam(description = "Notification message, up to 1,000 characters") String message) {
		if (!validMessage(message)) {
			return "ERROR: give a notification message of up to 1,000 characters.";
		}
		return deliverNotification(message);
	}

	String deliverNotification(String message) {
		String text = message.replaceAll("[\\p{C}&&[^\\n\\t]]", "");
		try {
			if (HostPlatform.notify(text)) {
				return "Sent a desktop notification.";
			}
		} catch (InterruptedException exception) {
			Thread.currentThread().interrupt();
			return "ERROR: notification interrupted.";
		}
		console.showNotification("ModelFlow notification: " + text);
		return "Displayed the notification in the ModelFlow console.";
	}

	@Tool(description = "Copy text to the clipboard of the computer running ModelFlow after approval.")
	public String copyToClipboard(@ToolParam(description = "Text to copy to the clipboard") String text) {
		try {
			if (text == null) {
				return "ERROR: provide text to copy.";
			}
			byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
			if (bytes.length > MAX_CLIPBOARD_BYTES) {
				return "ERROR: clipboard text exceeds 32 KiB.";
			}
			if (!confirmer.confirm("Copy " + bytes.length + " bytes of text to the host clipboard?")) {
				return "Cancelled by the user. The clipboard was not changed.";
			}
			HostPlatform.copyToClipboard(text);
			return "Copied text to the host clipboard.";
		} catch (InterruptedException exception) {
			Thread.currentThread().interrupt();
			return "ERROR: clipboard operation interrupted.";
		} catch (Exception exception) {
			return "ERROR: host clipboard unavailable: " + exception.getMessage();
		}
	}

	@Tool(description = "Read text from the host clipboard after approval. The text is shared with the current model "
			+ "and may be saved in the session's tool history.")
	public String pasteFromClipboard() {
		try {
			if (!confirmer.confirm("Share text from the host clipboard with the current model and session history?")) {
				return "Cancelled by the user. The clipboard was not read.";
			}
			String text = HostPlatform.pasteFromClipboard();
			return text.isEmpty() ? "The clipboard has no text."
					: "Clipboard text:\n" + ToolText.truncate(text, ToolText.MAX_OUTPUT_CHARS);
		} catch (InterruptedException exception) {
			Thread.currentThread().interrupt();
			return "ERROR: clipboard operation interrupted.";
		} catch (Exception exception) {
			return "ERROR: host clipboard unavailable: " + exception.getMessage();
		}
	}

	boolean clipboardAvailable() {
		return HostPlatform.clipboardAvailable();
	}

	static boolean validMessage(String message) {
		return !ToolText.isBlank(message) && message.length() <= 1000;
	}

	public static final class PlainText implements ToolCallResultConverter {
		@Override
		public String convert(Object result, Type returnType) {
			return (String) result;
		}
	}
}
