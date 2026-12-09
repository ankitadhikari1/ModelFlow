package com.chatbot.service;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatResponse;

import com.chatbot.router.ModelType;

import reactor.core.publisher.Flux;

/** Captures usage across the model streams that belong to one user request. */
final class RequestUsage {

	private final List<Attempt> attempts = new CopyOnWriteArrayList<>();

	Flux<ChatResponse> track(ModelType tier, Flux<ChatResponse> responses) {
		return Flux.defer(() -> {
			Attempt attempt = new Attempt(tier);
			attempts.add(attempt);
			return responses.doOnNext(attempt::observe).doOnComplete(attempt::complete);
		});
	}

	List<ModelUsage> snapshot() {
		return attempts.stream().map(attempt -> attempt.usage).toList();
	}

	private static final class Attempt {

		private volatile ModelUsage usage;

		Attempt(ModelType tier) {
			usage = new ModelUsage(tier, "", 0, 0, 0, false);
		}

		void observe(ChatResponse response) {
			ChatResponseMetadata metadata = response.getMetadata();
			if (metadata == null) {
				return;
			}

			String model = metadata.getModel();
			if (model == null || model.isBlank()) {
				model = usage.model();
			}

			Usage counts = metadata.getUsage();
			long input = counts == null ? 0 : tokens(counts.getPromptTokens());
			long output = counts == null ? 0 : tokens(counts.getCompletionTokens());
			long total = counts == null ? 0 : tokens(counts.getTotalTokens());

			// Tool rounds are cumulative and empty chunks can follow a usage update.
			// Keep the most recent nonempty snapshot instead of summing stream chunks.
			if (input > 0 || output > 0 || total > 0) {
				usage = new ModelUsage(usage.tier(), model, input, output, total > 0 ? total : input + output, false);
			} else if (!model.equals(usage.model())) {
				usage = new ModelUsage(usage.tier(), model, usage.inputTokens(), usage.outputTokens(),
						usage.totalTokens(), false);
			}
		}

		void complete() {
			usage = new ModelUsage(usage.tier(), usage.model(), usage.inputTokens(), usage.outputTokens(),
					usage.totalTokens(), true);
		}

		private static long tokens(Integer count) {
			return count == null ? 0 : Math.max(0, count);
		}
	}
}
