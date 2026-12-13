package com.chatbot.config;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.chatbot.models.ModelClients;
import com.chatbot.models.SwitchingChatClient;
import com.chatbot.router.ModelType;

/**
 * One chat client per routing slot. Each forwards to the provider and model the user selected for that slot
 * ({@link com.chatbot.models.ModelSelection}), so /model changes take effect on the next message.
 */
@Configuration
public class AIConfiguration {

	@Bean("localChatClient")
	public ChatClient localChatClient(ModelClients clients) {
		return new SwitchingChatClient(() -> clients.client(ModelType.LOCAL));
	}

	@Bean("cloudFastChatClient")
	public ChatClient cloudFastChatClient(ModelClients clients) {
		return new SwitchingChatClient(() -> clients.client(ModelType.CLOUD_FAST));
	}

	@Bean("cloudStrongChatClient")
	public ChatClient cloudStrongChatClient(ModelClients clients) {
		return new SwitchingChatClient(() -> clients.client(ModelType.CLOUD_STRONG));
	}
}
