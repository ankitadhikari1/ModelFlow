package com.chatbot.service;

import java.nio.charset.StandardCharsets;
import java.util.List;

import org.springframework.ai.chat.messages.Message;

import com.chatbot.router.ModelType;

/** Bounds the conversation context sent to models, using UTF-8 size as a conservative token estimate. */
final class PromptHistory {

	private static final int LOCAL_PROMPT_BYTES = 4_096;
	private static final int CLOUD_PROMPT_BYTES = 65_536;
	private static final int TURN_OVERHEAD = 16;

	private PromptHistory() {
	}

	static List<Message> recent(ModelType model, List<Message> history, String system, String request) {
		// Leave headroom for tool definitions, message framing, and the reply.
		long remaining = (model.isCloud() ? CLOUD_PROMPT_BYTES : LOCAL_PROMPT_BYTES)
				- (long) utf8Size(system) - utf8Size(request);
		int start = history.size();
		while (start >= 2 && remaining > 0) {
			// ChatService flattens turns into user/assistant pairs. Keep complete pairs in order.
			remaining -= (long) utf8Size(history.get(start - 2).getText())
					+ utf8Size(history.get(start - 1).getText()) + TURN_OVERHEAD;
			if (remaining < 0) {
				break;
			}
			start -= 2;
		}
		return history.subList(start, history.size());
	}

	private static int utf8Size(String text) {
		return text.getBytes(StandardCharsets.UTF_8).length;
	}
}
