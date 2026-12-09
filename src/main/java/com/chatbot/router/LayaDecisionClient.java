package com.chatbot.router;


import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import com.chatbot.dto.ModelDecision;

import java.util.List;
import java.util.Map;

@Component
public class LayaDecisionClient {

    private final RestClient restClient;

    public LayaDecisionClient(
            RestClient.Builder builder,
            @Value("${laya.base-url}") String baseUrl) {

        this.restClient = builder
                .baseUrl(baseUrl)
                .build();
    }

    public ModelDecision decide(String message) {
        return decide(message, List.of());
    }

    public ModelDecision decide(String message, List<Map<String, String>> history) {
        Map<String, Object> payload = history == null || history.isEmpty()
                ? Map.of("message", message)
                : Map.of("message", message, "history", history);

        return restClient.post()
                .uri("/decide")
                .body(payload)
                .retrieve()
                .body(ModelDecision.class);
    }

    public ModelDecision decideMemory(String message) {

        return restClient.post()
                .uri("/decide-memory")
                .body(Map.of("message", message))
                .retrieve()
                .body(ModelDecision.class);
    }
}