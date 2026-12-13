package com.chatbot.models;

import java.util.Objects;

/**
 * A provider and one of its models. Written in settings as {@code provider:model}, for example
 * {@code anthropic:claude-sonnet-5-5} or {@code ollama:qwen3.5:4b} (only the first colon separates them).
 */
public record ModelChoice(Provider provider, String model) {

	public ModelChoice {
		Objects.requireNonNull(provider, "provider");
		if (model == null || model.isBlank()) {
			throw new IllegalArgumentException("Model name is empty");
		}
		model = model.strip();
	}

	/**
	 * Reads {@code provider:model}. Without a known provider prefix, the provider is guessed from the name and
	 * otherwise taken from {@code fallback}. Returns null when the text is blank or the provider is unknown.
	 */
	public static ModelChoice parse(String text, Provider fallback) {
		if (text == null || text.isBlank()) {
			return null;
		}
		String value = text.strip();
		int colon = value.indexOf(':');
		if (colon > 0) {
			Provider prefixed = Provider.parse(value.substring(0, colon));
			if (prefixed != null && colon < value.length() - 1) {
				return new ModelChoice(prefixed, value.substring(colon + 1));
			}
		}
		Provider guessed = Provider.guess(value);
		Provider provider = guessed != null ? guessed : fallback;
		return provider == null ? null : new ModelChoice(provider, value);
	}

	/** Settings form, {@code provider:model}. */
	public String id() {
		return provider.id() + ":" + model;
	}

	@Override
	public String toString() {
		return id();
	}
}
