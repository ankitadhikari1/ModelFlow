package com.chatbot.router;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import com.chatbot.dto.ModelDecision;
import com.fasterxml.jackson.core.io.JsonStringEncoder;

@Service
public class ModelRouter {

	private static final Logger log = LoggerFactory.getLogger(ModelRouter.class);

	private static final double DEFAULT_CLOUD_STRONG_THRESHOLD = 0.56;
	private static final int DECISION_CACHE_MAX_SIZE = 128;

	private static final Pattern STACK_OR_CODE_PATTERN = Pattern.compile(
			"```|\\b(?:Exception|Error|Traceback|Caused by:|NullPointerException|StackOverflowError)\\b|\\bat\\s+[\\w.$]+\\(");

	private static final Pattern CLOCK_QUESTION = Pattern.compile(
			"(?:what(?: is|'s) the (?:current |local )?time|what time is it)(?: (?:now|right now))?[?!.]*",
			Pattern.CASE_INSENSITIVE);

	public static boolean isClockQuestion(String message) {
		return message != null && message.length() < 80 && CLOCK_QUESTION.matcher(message.strip()).matches();
	}

	// Anchored forms keep independent, bounded tasks out of the classifier and history-size gate.
	private static final Pattern PROFILE_QUESTION = Pattern.compile(
			"(?:what(?: is|'s) my (?:name|preferred name|time ?zone|preferred language)|"
			+ "what do you (?:know|remember) about me|what are my (?:preferences|saved preferences))[?.!]*",
			Pattern.CASE_INSENSITIVE);
	private static final Pattern DEFINITION = Pattern.compile(
			"(?:define|what (?:is|are)|what does) [\\p{L}\\p{N}+#-]+(?: [\\p{L}\\p{N}+#-]+){0,5}[?.!]*",
			Pattern.CASE_INSENSITIVE);
	private static final Pattern DEFINITION_EXCLUSION = Pattern.compile(
			"\\b(?:my|our|this|that|it|the|today|latest|current|and|or|best|worth|cost|price|status|version|population)\\b",
			Pattern.CASE_INSENSITIVE);
	private static final Pattern TRANSFORM = Pattern.compile(
			"^(?:please )?(?:summari[sz]e|translate|proofread|reformat)\\b[^:\\n]{0,80}[:\\n]\\s*\\S",
			Pattern.CASE_INSENSITIVE);
	private static final Pattern ENGINEERING = Pattern.compile(
			"\\b(?:design|implement|build|optimi[sz]e|migrate|analy[sz]e)\\b", Pattern.CASE_INSENSITIVE);
	private static final Pattern BUILD_ARTIFACT = Pattern.compile(
			"\\b(?:build|create|make|implement|develop)\\b", Pattern.CASE_INSENSITIVE);
	private static final Pattern SOFTWARE_ARTIFACT = Pattern.compile(
			"\\b(?:app|application|website|webpage|dashboard|calculator|web app|html.{0,24}css)\\b",
			Pattern.CASE_INSENSITIVE);
	private static final Pattern CONSTRAINT = Pattern.compile(
			"\\b(?:distributed|concurren(?:t|cy)|latency|throughput|backward compatib\\w*|multi[- ]region|"
			+ "race condition|fault[- ]toleran\\w*|then|across services)\\b", Pattern.CASE_INSENSITIVE);
	private static final Pattern FOLLOWUP_CUE_PATTERN = Pattern.compile(
			"\\b(?:it|that|this|those|these|they|still|same|instead|again)\\b|^(?:continue|why|how so|try again|tell me more)[?!.]*$",
			Pattern.CASE_INSENSITIVE);

	private final LayaDecisionClient layaClient;
	private final double cloudProbabilityThreshold;
	private final double cloudStrongProbabilityThreshold;
	private final RouterProperties properties;
	private final Set<String> trivialLocalMessages;
	private final Pattern complexIntentPattern;
	private final Pattern cloudFastIntentPattern;

	private final AtomicInteger consecutiveCloudFailures = new AtomicInteger();
	private volatile long cloudCircuitOpenUntilMs = 0L;
	private final Map<DecisionCacheKey, ModelDecision> decisionCache = Collections.synchronizedMap(
			new LinkedHashMap<>(DECISION_CACHE_MAX_SIZE, 0.75f, true) {
				@Override
				protected boolean removeEldestEntry(Map.Entry<DecisionCacheKey, ModelDecision> eldest) {
					return size() > DECISION_CACHE_MAX_SIZE;
				}
			});

	private record DecisionCacheKey(String message, List<Map<String, String>> history) {}

	public ModelRouter(LayaDecisionClient layaClient, double cloudProbabilityThreshold) {
		this(layaClient, cloudProbabilityThreshold, DEFAULT_CLOUD_STRONG_THRESHOLD, new RouterProperties());
	}

	public ModelRouter(LayaDecisionClient layaClient, double cloudProbabilityThreshold,
			double cloudStrongProbabilityThreshold) {
		this(layaClient, cloudProbabilityThreshold, cloudStrongProbabilityThreshold, new RouterProperties());
	}

	@Autowired
	public ModelRouter(LayaDecisionClient layaClient,
			@Value("${laya.cloud-probability-threshold}") double cloudProbabilityThreshold,
			@Value("${laya.cloud-strong-probability-threshold:0.56}") double cloudStrongProbabilityThreshold,
			RouterProperties properties) {
		this.layaClient = layaClient;
		this.cloudProbabilityThreshold = cloudProbabilityThreshold;
		this.cloudStrongProbabilityThreshold = cloudStrongProbabilityThreshold;
		this.properties = properties == null ? new RouterProperties() : properties;
		this.trivialLocalMessages = new HashSet<>();
		for (String msg : this.properties.getTrivialLocalMessages()) {
			this.trivialLocalMessages.add(msg.toLowerCase(Locale.ROOT));
		}
		this.complexIntentPattern = Pattern.compile(this.properties.getComplexIntentPattern(), Pattern.CASE_INSENSITIVE);
		this.cloudFastIntentPattern = Pattern.compile(this.properties.getCloudFastIntentPattern(), Pattern.CASE_INSENSITIVE);
	}

	public ModelType route(String message) {
		return route(message, List.of(), null);
	}

	/**
	 * Routes a user message using the cloud circuit-breaker, deterministic pre-rules,
	 * follow-up stickiness, and context-aware Laya classification.
	 */
	/** False when the Laya service is not installed: routing then uses only the built-in rules. */
	private volatile boolean layaEnabled = true;

	@Value("${laya.enabled:true}")
	void setLayaEnabled(boolean layaEnabled) {
		this.layaEnabled = layaEnabled;
	}

	public boolean layaEnabled() {
		return layaEnabled;
	}

	public ModelType route(String message, List<Message> history, ModelType previousModel) {
		long startNanos = System.nanoTime();
		String trimmed = message == null ? "" : message.trim();
		List<Message> safeHistory = history == null ? List.of() : history;

		if (isCloudCircuitOpen()) {
			log.debug("Routing: cloud circuit open, using LOCAL for '{}'", preview(trimmed));
			recordTelemetry(ModelType.LOCAL, "circuit-breaker", null, startNanos, trimmed);
			return ModelType.LOCAL;
		}

		ModelType preRouted = preRoute(trimmed, safeHistory);
		if (preRouted != null) {
			log.debug("Routing: pre-rule matched '{}' -> {}", preview(trimmed), preRouted);
			recordTelemetry(preRouted, "pre-rule", null, startNanos, trimmed);
			return preRouted;
		}

		if (isStickyCloudFollowUp(trimmed, previousModel)) {
			log.debug("Routing: sticky {} follow-up '{}' -> {}", previousModel, preview(trimmed), previousModel);
			recordTelemetry(previousModel, "sticky", null, startNanos, trimmed);
			return previousModel;
		}

		if (!layaEnabled) {
			ModelType fallback = fallbackModel(previousModel);
			recordTelemetry(fallback, "rules", null, startNanos, trimmed);
			return fallback;
		}

		try {
			List<Map<String, String>> layaHistory = toLayaHistory(safeHistory);
			DecisionCacheKey cacheKey = new DecisionCacheKey(trimmed.toLowerCase(Locale.ROOT), layaHistory);
			ModelDecision cached = decisionCache.get(cacheKey);
			boolean fromCache = cached != null;
			ModelDecision decision = fromCache ? cached : layaClient.decide(trimmed, layaHistory);

			Double cloudProbability = decision == null || decision.probabilities() == null
					? null : decision.probabilities().get("CLOUD");
			if (cloudProbability == null || !Double.isFinite(cloudProbability)
					|| cloudProbability < 0 || cloudProbability > 1) {
				ModelType fallback = fallbackModel(previousModel);
				log.debug("Routing: invalid probabilities from Laya ({}), using {}", decision, fallback);
				recordTelemetry(fallback, "fallback", null, startNanos, trimmed);
				return fallback;
			}

			if (!fromCache) {
				decisionCache.put(cacheKey, decision);
			}

			ModelType route = classifyCloudTier(cloudProbability);
			String source = fromCache ? "laya-cache" : "laya";
			log.debug("Routing: message='{}' P(CLOUD)={} thresholds=[{}, {}] source={} -> {}", preview(trimmed),
					cloudProbability, cloudProbabilityThreshold, cloudStrongProbabilityThreshold, source, route);
			recordTelemetry(route, source, cloudProbability, startNanos, trimmed);
			return route;

		} catch (Exception exception) {
			ModelType fallback = fallbackModel(previousModel);
			log.warn("Routing: Laya call failed, using {}: {}", fallback, exception.toString());
			recordTelemetry(fallback, "fallback", null, startNanos, trimmed);
			return fallback;
		}
	}

	public void recordCloudSuccess() {
		consecutiveCloudFailures.set(0);
		cloudCircuitOpenUntilMs = 0L;
	}

	public void recordCloudFailure() {
		int failures = consecutiveCloudFailures.incrementAndGet();
		if (failures >= properties.getCloudCircuitFailureThreshold()) {
			long cooldownMs = properties.getCloudCircuitCooldownSeconds() * 1000L;
			cloudCircuitOpenUntilMs = System.currentTimeMillis() + cooldownMs;
			log.warn("Cloud circuit opened for {}s after {} consecutive failures",
					properties.getCloudCircuitCooldownSeconds(), failures);
		}
	}

	public boolean isCloudCircuitOpen() {
		return System.currentTimeMillis() < cloudCircuitOpenUntilMs;
	}

	private ModelType classifyCloudTier(double cloudProbability) {
		if (cloudProbability < cloudProbabilityThreshold) {
			return ModelType.LOCAL;
		}
		return cloudProbability >= cloudStrongProbabilityThreshold
				? ModelType.CLOUD_STRONG
				: ModelType.CLOUD_FAST;
	}

	private ModelType preRoute(String message, List<Message> history) {
		if (message.isEmpty() || isClockQuestion(message) || PROFILE_QUESTION.matcher(message).matches()) {
			return ModelType.LOCAL;
		}

		int end = message.length();
		while (end > 0 && "!?. ".indexOf(message.charAt(end - 1)) >= 0) {
			end--;
		}
		String normalized = message.substring(0, end).trim().toLowerCase(Locale.ROOT);
		if (trivialLocalMessages.contains(normalized)) {
			return ModelType.LOCAL;
		}

		if (DEFINITION.matcher(message).matches() && !DEFINITION_EXCLUSION.matcher(message).find()
				&& !cloudFastIntentPattern.matcher(message).find()) {
			return ModelType.LOCAL;
		}

		boolean constrainedEngineering = ENGINEERING.matcher(message).find() && CONSTRAINT.matcher(message).find();
		boolean softwareBuild = BUILD_ARTIFACT.matcher(message).find() && SOFTWARE_ARTIFACT.matcher(message).find();
		if (softwareBuild || constrainedEngineering || STACK_OR_CODE_PATTERN.matcher(message).find() || complexIntentPattern.matcher(message).find()) {
			return ModelType.CLOUD_STRONG;
		}

		if (cloudFastIntentPattern.matcher(message).find() || TRANSFORM.matcher(message).find()) {
			return ModelType.CLOUD_FAST;
		}

		if (message.length() >= properties.getCloudMinCharLength()
				|| countLines(message) >= properties.getCloudMinLineCount()) {
			return ModelType.CLOUD_STRONG;
		}

		if (reachesHistoryBudget(history, (long) properties.getHistoryCloudCharBudget() - message.length())) {
			return ModelType.CLOUD_STRONG;
		}

		return null;
	}

	private boolean isStickyCloudFollowUp(String message, ModelType previousModel) {
		if (previousModel == null || !previousModel.isCloud()
				|| message.length() > properties.getStickyFollowupMaxChars()) {
			return false;
		}
		return FOLLOWUP_CUE_PATTERN.matcher(message).find();
	}

	private List<Map<String, String>> toLayaHistory(List<Message> history) {
		if (history.isEmpty()) {
			return List.of();
		}

		int maxMessages = properties.getMaxLayaHistoryMessages();
		int maxTurnChars = properties.getMaxLayaTurnChars();
		int start = Math.max(0, history.size() - maxMessages);
		List<Map<String, String>> turns = new ArrayList<>();
		for (int i = start; i < history.size(); i++) {
			Message msg = history.get(i);
			String role = switch (msg) {
				case UserMessage ignored -> "user";
				case AssistantMessage ignored -> "assistant";
				default -> null;
			};
			if (role == null) {
				continue;
			}
			String text = msg.getText();
			if (text == null || text.isBlank()) {
				continue;
			}
			String truncated = text.length() > maxTurnChars ? text.substring(0, maxTurnChars) : text;
			turns.add(Map.of("role", role, "content", truncated));
		}
		return turns;
	}

	private void recordTelemetry(ModelType route, String source, Double pCloud, long startNanos, String message) {
		String telemetryFile = properties.getTelemetryFile();
		if (telemetryFile == null || telemetryFile.isBlank()) {
			return;
		}
		try {
			long latencyMs = (System.nanoTime() - startNanos) / 1_000_000L;
			String line = String.format(Locale.ROOT,
					"{\"ts\":\"%s\",\"route\":\"%s\",\"source\":\"%s\",\"pCloud\":%s,\"latencyMs\":%d,\"msg\":\"%s\"}%n",
					Instant.now(),
					route.name(),
					source,
					pCloud == null ? "null" : String.format(Locale.ROOT, "%.4f", pCloud),
					latencyMs,
					new String(JsonStringEncoder.getInstance().quoteAsString(preview(message))));
			Path path = Path.of(telemetryFile);
			if (path.getParent() != null) {
				Files.createDirectories(path.getParent());
			}
			Files.writeString(path, line, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
		} catch (Exception e) {
			log.debug("Failed to write routing telemetry: {}", e.toString());
		}
	}

	private static ModelType fallbackModel(ModelType previousModel) {
		return previousModel != null ? previousModel : ModelType.LOCAL;
	}

	private static int countLines(String text) {
		int lines = 1;
		for (int i = 0; i < text.length(); i++) {
			if (text.charAt(i) == '\n') {
				lines++;
			}
		}
		return lines;
	}

	private static boolean reachesHistoryBudget(List<Message> history, long remaining) {
		for (Message msg : history) {
			String text = msg.getText();
			if (text != null) {
				remaining -= text.length();
				if (remaining <= 0) {
					return true;
				}
			}
		}
		return remaining <= 0;
	}

	private static String preview(String message) {
		return message.length() <= 60 ? message : message.substring(0, 60) + "...";
	}
}
