package com.chatbot.dto;

import java.util.Map;

/**
 * Response from the Laya decision service ({@code POST /decide}).
 *
 * Mirrors the fields actually returned by laya-service/app.py:
 * choice, probabilities, confidence and model.
 */
public record ModelDecision(

        String choice,

        Map<String, Double> probabilities,

        Double confidence,

        String model
) {}
