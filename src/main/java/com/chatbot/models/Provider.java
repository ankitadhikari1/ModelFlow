package com.chatbot.models;

import java.util.Locale;

/** Where a model runs. OpenAI and Anthropic need an API key; Ollama runs models on this computer. */
public enum Provider {

	OPENAI("openai", "OpenAI", "OPENAI_API_KEY", "spring.ai.openai.api-key"),
	ANTHROPIC("anthropic", "Anthropic", "ANTHROPIC_API_KEY", "spring.ai.anthropic.api-key"),
	OLLAMA("ollama", "Ollama", null, null);

	/** Value application.yml uses when a key is not set, so the app starts with either provider alone. */
	public static final String MISSING_KEY = "not-set";

	private final String id;
	private final String displayName;
	private final String keyVariable;
	private final String keyProperty;

	Provider(String id, String displayName, String keyVariable, String keyProperty) {
		this.id = id;
		this.displayName = displayName;
		this.keyVariable = keyVariable;
		this.keyProperty = keyProperty;
	}

	public String id() {
		return id;
	}

	public String displayName() {
		return displayName;
	}

	/** Settings name of the API key, such as ANTHROPIC_API_KEY; null for Ollama. */
	public String keyVariable() {
		return keyVariable;
	}

	public String keyProperty() {
		return keyProperty;
	}

	public boolean isCloud() {
		return this != OLLAMA;
	}

	public static Provider parse(String text) {
		String value = text == null ? "" : text.strip().toLowerCase(Locale.ROOT);
		for (Provider provider : values()) {
			if (provider.id.equals(value)) {
				return provider;
			}
		}
		if (value.equals("claude")) {
			return ANTHROPIC;
		}
		if (value.equals("local")) {
			return OLLAMA;
		}
		return null;
	}

	/** Best guess from a bare model name, for commands such as {@code /model fast claude-haiku-5-5}. */
	public static Provider guess(String model) {
		String name = model.toLowerCase(Locale.ROOT);
		if (name.startsWith("claude")) {
			return ANTHROPIC;
		}
		if (name.startsWith("gpt-") || name.startsWith("chatgpt-") || name.matches("o\\d.*")) {
			return OPENAI;
		}
		return null;
	}
}
