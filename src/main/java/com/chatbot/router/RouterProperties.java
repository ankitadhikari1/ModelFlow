package com.chatbot.router;

import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Externalized configuration for {@link ModelRouter} pre-rules, stickiness,
 * circuit-breaker, and routing telemetry.
 */
@Component
@ConfigurationProperties(prefix = "laya.router")
public class RouterProperties {

	private int cloudMinCharLength = 500;
	private int cloudMinLineCount = 8;
	private int historyCloudCharBudget = 12_000;
	private int maxLayaHistoryMessages = 4;
	private int maxLayaTurnChars = 300;
	private int stickyFollowupMaxChars = 100;
	private int cloudCircuitFailureThreshold = 2;
	private int cloudCircuitCooldownSeconds = 60;
	private String telemetryFile = "";

	private List<String> trivialLocalMessages = List.of(
			"hi", "hello", "hey", "yo", "sup", "hola",
			"thanks", "thank you", "thx", "ty",
			"ok", "okay", "cool", "got it", "sounds good",
			"bye", "goodbye", "see you", "good morning", "good evening", "good night");

	private String complexIntentPattern = "\\b(?:architect(?:ure)?|refactor|debug(?:ging)?|root cause|stack trace|trade-?off|system design|security audit|multi-?file|investigate|diagnose)\\b";

	private String cloudFastIntentPattern = "\\b(?:search the web|look up|cite (?:the )?sources|weather|forecast|news|stock price|exchange rate|who won|what happened|latest|current .* prices?|today'?s .* news|find all .* files|write a (?:python|java|bash|sql|javascript|typescript|go|rust) |convert .* into )\\b";

	public int getCloudMinCharLength() {
		return cloudMinCharLength;
	}

	public void setCloudMinCharLength(int cloudMinCharLength) {
		this.cloudMinCharLength = cloudMinCharLength;
	}

	public int getCloudMinLineCount() {
		return cloudMinLineCount;
	}

	public void setCloudMinLineCount(int cloudMinLineCount) {
		this.cloudMinLineCount = cloudMinLineCount;
	}

	public int getHistoryCloudCharBudget() {
		return historyCloudCharBudget;
	}

	public void setHistoryCloudCharBudget(int historyCloudCharBudget) {
		this.historyCloudCharBudget = historyCloudCharBudget;
	}

	public int getMaxLayaHistoryMessages() {
		return maxLayaHistoryMessages;
	}

	public void setMaxLayaHistoryMessages(int maxLayaHistoryMessages) {
		this.maxLayaHistoryMessages = maxLayaHistoryMessages;
	}

	public int getMaxLayaTurnChars() {
		return maxLayaTurnChars;
	}

	public void setMaxLayaTurnChars(int maxLayaTurnChars) {
		this.maxLayaTurnChars = maxLayaTurnChars;
	}

	public int getStickyFollowupMaxChars() {
		return stickyFollowupMaxChars;
	}

	public void setStickyFollowupMaxChars(int stickyFollowupMaxChars) {
		this.stickyFollowupMaxChars = stickyFollowupMaxChars;
	}

	public int getCloudCircuitFailureThreshold() {
		return cloudCircuitFailureThreshold;
	}

	public void setCloudCircuitFailureThreshold(int cloudCircuitFailureThreshold) {
		this.cloudCircuitFailureThreshold = cloudCircuitFailureThreshold;
	}

	public int getCloudCircuitCooldownSeconds() {
		return cloudCircuitCooldownSeconds;
	}

	public void setCloudCircuitCooldownSeconds(int cloudCircuitCooldownSeconds) {
		this.cloudCircuitCooldownSeconds = cloudCircuitCooldownSeconds;
	}

	public String getTelemetryFile() {
		return telemetryFile;
	}

	public void setTelemetryFile(String telemetryFile) {
		this.telemetryFile = telemetryFile;
	}

	public List<String> getTrivialLocalMessages() {
		return trivialLocalMessages;
	}

	public void setTrivialLocalMessages(List<String> trivialLocalMessages) {
		this.trivialLocalMessages = trivialLocalMessages;
	}

	public String getComplexIntentPattern() {
		return complexIntentPattern;
	}

	public void setComplexIntentPattern(String complexIntentPattern) {
		this.complexIntentPattern = complexIntentPattern;
	}

	public String getCloudFastIntentPattern() {
		return cloudFastIntentPattern;
	}

	public void setCloudFastIntentPattern(String cloudFastIntentPattern) {
		this.cloudFastIntentPattern = cloudFastIntentPattern;
	}
}
