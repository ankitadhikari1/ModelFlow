package com.chatbot.router;

public enum ModelType {
	LOCAL,
	CLOUD_FAST,
	CLOUD_STRONG;

	public boolean isCloud() {
		return this == CLOUD_FAST || this == CLOUD_STRONG;
	}
}
