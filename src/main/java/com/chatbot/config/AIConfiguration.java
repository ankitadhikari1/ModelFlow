package com.chatbot.config;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.ollama.OllamaChatModel;
import org.springframework.ai.ollama.api.OllamaChatOptions;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class AIConfiguration {

	@Bean("localChatClient")
	public ChatClient localChatClient(OllamaChatModel model,
			@Value("${agent.local.thinking:false}") boolean thinking) {

		// Qwen's thinking phase can run for hundreds of tokens (minutes on a laptop) before the answer
		// starts. Off by default; set agent.local.thinking=true to see the reasoning again.
		OllamaChatOptions.Builder options = thinking
				? OllamaChatOptions.builder().enableThinking()
				: OllamaChatOptions.builder().disableThinking();

		return ChatClient.builder(model).defaultOptions(options).build();
	}

	@Bean("memoryChatClient")
	public ChatClient memoryChatClient(OllamaChatModel model) {
		// Background memory distillation should be fast and never spend 20-30s thinking.
		return ChatClient.builder(model)
				.defaultOptions(OllamaChatOptions.builder().disableThinking())
				.build();
	}

	@Bean("cloudFastChatClient")
	public ChatClient cloudFastChatClient(OpenAiChatModel model,
			@Value("${agent.cloud.fast-model:gpt-4.1-mini}") String fastModel) {

		return ChatClient.builder(model)
				.defaultOptions(OpenAiChatOptions.builder().model(fastModel))
				.build();
	}

	@Bean("cloudStrongChatClient")
	public ChatClient cloudStrongChatClient(OpenAiChatModel model) {

		return ChatClient.create(model);
	}
}