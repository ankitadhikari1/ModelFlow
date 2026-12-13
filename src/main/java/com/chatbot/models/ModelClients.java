package com.chatbot.models;

import java.util.concurrent.ConcurrentHashMap;

import org.springframework.ai.anthropic.AnthropicChatModel;
import org.springframework.ai.anthropic.AnthropicChatOptions;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.ollama.OllamaChatModel;
import org.springframework.ai.ollama.api.OllamaChatOptions;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.chatbot.router.ModelType;

/** Builds (once per model) the chat client for whatever {@link ModelSelection} currently picks for a slot. */
@Component
public class ModelClients {

	/** Anthropic requires a reply length limit; long enough for code edits and file contents. */
	static final int ANTHROPIC_MAX_TOKENS = 16_000;
	private static final java.util.regex.Pattern REASONING = java.util.regex.Pattern.compile("^(o\\d|gpt-5).*");

	private final ModelSelection selection;
	private final ObjectProvider<OpenAiChatModel> openAi;
	private final ObjectProvider<AnthropicChatModel> anthropic;
	private final ObjectProvider<OllamaChatModel> ollama;
	private final boolean localThinking;
	private final ConcurrentHashMap<ModelChoice, ChatClient> clients = new ConcurrentHashMap<>();

	public ModelClients(ModelSelection selection, ObjectProvider<OpenAiChatModel> openAi,
			ObjectProvider<AnthropicChatModel> anthropic, ObjectProvider<OllamaChatModel> ollama,
			@Value("${agent.local.thinking:false}") boolean localThinking) {
		this.selection = selection;
		this.openAi = openAi;
		this.anthropic = anthropic;
		this.ollama = ollama;
		this.localThinking = localThinking;
	}

	public ChatClient client(ModelType slot) {
		ModelChoice choice = selection.get(slot);
		if (!selection.hasKey(choice.provider())) {
			throw new IllegalStateException("No " + choice.provider().displayName() + " API key is set for "
					+ choice.model() + ". Run `modelflow config set " + choice.provider().keyVariable()
					+ " <key>` and restart, or pick another model with /model " + ModelSelection.slotName(slot) + ".");
		}
		return clients.computeIfAbsent(choice, this::build);
	}

	private ChatClient build(ModelChoice choice) {
		return switch (choice.provider()) {
			case OPENAI -> ChatClient.builder(required(openAi, choice))
					.defaultOptions(openAiOptions(choice.model()))
					.build();
			case ANTHROPIC -> ChatClient.builder(required(anthropic, choice))
					.defaultOptions(AnthropicChatOptions.builder().model(choice.model()).maxTokens(ANTHROPIC_MAX_TOKENS))
					.build();
			// Qwen-style thinking can run for hundreds of tokens before the answer; off unless agent.local.thinking.
			case OLLAMA -> ChatClient.builder(required(ollama, choice))
					.defaultOptions(localOptions(choice.model(), localThinking))
					.build();
		};
	}

	/** OpenAI reasoning models (o-series, gpt-5 family) accept only the default temperature. */
	static OpenAiChatOptions.Builder openAiOptions(String model) {
		OpenAiChatOptions.Builder options = OpenAiChatOptions.builder().model(model);
		return REASONING.matcher(model.toLowerCase(java.util.Locale.ROOT)).matches() ? options : options.temperature(0.7);
	}

	/** Ollama options for the selected local model; requests that override options must keep the model name. */
	public static OllamaChatOptions.Builder localOptions(String model, boolean thinking) {
		OllamaChatOptions.Builder options = OllamaChatOptions.builder().model(model);
		return thinking ? options.enableThinking() : options.disableThinking();
	}

	private static <T extends ChatModel> T required(ObjectProvider<T> provider, ModelChoice choice) {
		T model = provider.getIfAvailable();
		if (model == null) {
			throw new IllegalStateException(choice.provider().displayName() + " is not available in this build.");
		}
		return model;
	}
}
