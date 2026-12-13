package com.chatbot.models;

import java.util.function.Supplier;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.prompt.Prompt;

/**
 * A chat client for one routing slot that forwards each new request to the client of the model currently
 * selected for that slot, so a model change applies from the next message without restarting.
 */
public final class SwitchingChatClient implements ChatClient {

	private final Supplier<ChatClient> current;

	public SwitchingChatClient(Supplier<ChatClient> current) {
		this.current = current;
	}

	@Override
	public ChatClientRequestSpec prompt() {
		return current.get().prompt();
	}

	@Override
	public ChatClientRequestSpec prompt(String content) {
		return current.get().prompt(content);
	}

	@Override
	public ChatClientRequestSpec prompt(Prompt prompt) {
		return current.get().prompt(prompt);
	}

	@Override
	public Builder mutate() {
		return current.get().mutate();
	}
}
