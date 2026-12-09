package com.chatbot.service;

import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.messages.part.ReasoningPart;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.ollama.api.OllamaChatOptions;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import com.chatbot.router.ModelRouter;
import com.chatbot.router.ModelType;
import com.chatbot.tools.DateTimeTools;
import com.chatbot.tools.FileTools;
import com.chatbot.tools.SystemTools;
import com.chatbot.tools.WebSearchTools;

import reactor.core.publisher.Flux;

@Service
public class ChatService {

	private static final Logger log = LoggerFactory.getLogger(ChatService.class);

	private final ChatClient localClient;
	private final ChatClient cloudFastClient;
	private final ChatClient cloudStrongClient;
	private final ModelRouter router;
	private final MemoryService memoryService;

	/** Tool beans exposed to all models. Spring AI reads their @Tool methods. */
	private final Object[] tools;

	private final List<Message> history = new ArrayList<>();
	private ModelType lastSelectedModel;
	private ModelType forcedModel;

	public ChatService(@Qualifier("localChatClient") ChatClient localClient,
			@Qualifier("cloudFastChatClient") ChatClient cloudFastClient,
			@Qualifier("cloudStrongChatClient") ChatClient cloudStrongClient,
			ModelRouter router,
			MemoryService memoryService,
			DateTimeTools dateTimeTools,
			FileTools fileTools,
			SystemTools systemTools,
			WebSearchTools webSearchTools) {

		this.localClient = localClient;
		this.cloudFastClient = cloudFastClient;
		this.cloudStrongClient = cloudStrongClient;
		this.router = router;
		this.memoryService = memoryService;
		this.tools = new Object[] { dateTimeTools, fileTools, systemTools, webSearchTools };
	}

	private String systemPrompt() {
		ZonedDateTime now = ZonedDateTime.now();
		String basePrompt = """
				You are a personal assistant running on the user's computer. You can use tools to work with \
				files, folders, applications and shell commands.

				Rules:
				- To find a file, call findFiles, then give the user the full path. If they want to see it, \
				call openPath. If they want to run an app, call runApplication.
				- Never guess a path or a file's contents. Search or read first.
				- Use getSystemInfo when you need the home folder or the user's folder layout.
				- For news, prices, recent events or anything you are not sure of, call webSearch and cite the URLs you used.
				- Deletions and shell commands need the user's approval. If the user refuses, say so and do not retry.
				- After using tools, reply in plain language. Say what you did and where.

				Today's date: %s. For the exact current time, call getCurrentDateTime. Home folder: %s.
				"""
				// Date only, no clock time: a prompt that changes every minute defeats the model's prompt cache
				// and forces the whole prompt (tools + history) to be re-read on every message.
				.formatted(now.format(DateTimeFormatter.ofPattern("yyyy-MM-dd EEEE", Locale.ENGLISH)),
						System.getProperty("user.home"));

		String memory = memoryService.loadMemory();
		if (memory.isEmpty()) {
			return basePrompt;
		}
		return basePrompt + "\nSaved user memory:\n" + memory + "\n";
	}

	/**
	 * Streams the model's reasoning to {@code onThinking} and the answer token by token to
	 * {@code onToken}, then saves the answer (without reasoning) to history.
	 */
	public ChatResult chat(String message, Consumer<ModelType> onRoute, Consumer<String> onThinking,
			Consumer<String> onToken) {

		ModelType selectedModel = forcedModel != null
				? forcedModel
				: router.route(message, history, lastSelectedModel);

		// Tell the caller which model answers before any tokens are streamed.
		onRoute.accept(selectedModel);

		StringBuilder response = new StringBuilder();
		// Set once any reasoning or answer text reached the caller; a fallback would duplicate it.
		boolean[] shown = { false };

		try {

			stream(clientFor(selectedModel), message, response, shown, onThinking, onToken);
			if (selectedModel.isCloud()) {
				router.recordCloudSuccess();
			}

		} catch (Exception exception) {

			if (shown[0]) {
				if (selectedModel.isCloud()) {
					router.recordCloudFailure();
				}
				throw exception;
			}

			if (selectedModel.isCloud()) {
				// Fall back to local only if the cloud failed before anything was shown.
				router.recordCloudFailure();
				log.warn("Cloud model failed, falling back to local: {}", exception.toString());

				selectedModel = ModelType.LOCAL;
				onRoute.accept(selectedModel);
				stream(localClient, message, response, shown, onThinking, onToken);
			} else if (forcedModel != ModelType.LOCAL && !router.isCloudCircuitOpen()) {
				// Escalate local failures to CLOUD_FAST when no tokens were shown yet.
				log.warn("Local model failed, escalating to CLOUD_FAST: {}", exception.toString());

				selectedModel = ModelType.CLOUD_FAST;
				onRoute.accept(selectedModel);
				try {
					stream(cloudFastClient, message, response, shown, onThinking, onToken);
					router.recordCloudSuccess();
				} catch (Exception cloudException) {
					router.recordCloudFailure();
					throw cloudException;
				}
			} else {
				throw exception;
			}
		}

		String answer = response.toString();

		// Save both messages for the next turn.
		history.add(new UserMessage(message));
		history.add(new AssistantMessage(answer));
		lastSelectedModel = selectedModel;

		memoryService.processInBackground(message);

		return new ChatResult(selectedModel, answer);
	}

	private void stream(ChatClient client, String message, StringBuilder response, boolean[] shown,
			Consumer<String> onThinking, Consumer<String> onToken) {

		// chatResponse() rather than content(): content() drops the reasoning of thinking models.
		Flux<ChatResponse> chunks = client.prompt()
				.system(systemPrompt())
				.messages(history)
				.user(message)
				.tools(tools)
				.stream()
				.chatResponse();

		chunks.doOnNext(chunk -> {
			if (chunk.getResult() == null || chunk.getResult().getOutput() == null) {
				return;
			}
			AssistantMessage output = chunk.getResult().getOutput();

			for (ReasoningPart reasoning : output.getReasoning()) {
				if (reasoning.text() != null && !reasoning.text().isEmpty()) {
					shown[0] = true;
					onThinking.accept(reasoning.text());
				}
			}

			String text = output.getText();
			if (text != null && !text.isEmpty()) {
				response.append(text);
				shown[0] = true;
				onToken.accept(text);
			}
		}).blockLast();
	}

	public void setForcedModel(ModelType forcedModel) {
		this.forcedModel = forcedModel;
	}

	public ModelType getForcedModel() {
		return forcedModel;
	}

	private ChatClient clientFor(ModelType model) {
		return switch (model) {
			case LOCAL -> localClient;
			case CLOUD_FAST -> cloudFastClient;
			case CLOUD_STRONG -> cloudStrongClient;
		};
	}

	public void clearHistory() {
		history.clear();
		lastSelectedModel = null;
	}

	/**
	 * Pre-warms Ollama's KV prompt cache with the exact system prompt and tool schemas
	 * used by {@link #chat}, generating only a single token.
	 */
	public void warmUpLocal() {
		localClient.prompt()
				.system(systemPrompt())
				.user("hi")
				.tools(tools)
				.options(OllamaChatOptions.builder().numPredict(1))
				.call()
				.content();
	}

	public record ChatResult(ModelType model, String response) {
	}
}
