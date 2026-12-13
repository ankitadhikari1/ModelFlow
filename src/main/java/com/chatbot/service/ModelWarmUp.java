package com.chatbot.service;

import java.util.concurrent.CompletableFuture;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationStartedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import com.chatbot.router.LayaDecisionClient;

/**
 * Sends one tiny request to the router and the local model when the app starts, so the first
 * real message does not pay for loading the models or prefilling the system+tools KV cache.
 * Runs in the background so the prompt appears immediately.
 */
@Component
public class ModelWarmUp {

	private static final Logger log = LoggerFactory.getLogger(ModelWarmUp.class);

	private final LayaDecisionClient laya;
	private final ChatService chatService;

	@Value("${chatbot.warmup.enabled:true}")
	private boolean warmupEnabled = true;

	@Value("${laya.enabled:true}")
	private boolean layaEnabled = true;

	public ModelWarmUp(LayaDecisionClient laya, ChatService chatService) {
		this.laya = laya;
		this.chatService = chatService;
	}

	@EventListener(ApplicationStartedEvent.class)
	public void warmUp() {
		if (!warmupEnabled) {
			return;
		}
		CompletableFuture.runAsync(() -> {
			long start = System.currentTimeMillis();
			try {
				if (layaEnabled) {
					laya.decide("hello");
				}
			} catch (Exception exception) {
				log.debug("Laya warm-up skipped: {}", exception.toString());
			}
			try {
				chatService.warmUpLocal();
			} catch (Exception exception) {
				log.debug("Local model warm-up skipped: {}", exception.toString());
			}
			log.info("Models warmed up in {} ms", System.currentTimeMillis() - start);
		});
	}
}
