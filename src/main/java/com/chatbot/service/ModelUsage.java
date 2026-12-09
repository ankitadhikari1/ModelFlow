package com.chatbot.service;

import com.chatbot.router.ModelType;

/** Provider-reported token counts for one chat client stream, including its tool rounds. */
public record ModelUsage(ModelType tier, String model, long inputTokens, long outputTokens, long totalTokens,
		boolean completed) {

	public boolean hasCounts() {
		return inputTokens > 0 || outputTokens > 0 || totalTokens > 0;
	}
}
