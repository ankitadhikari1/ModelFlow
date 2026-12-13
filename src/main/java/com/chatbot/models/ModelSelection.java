package com.chatbot.models;

import java.io.IOException;
import java.nio.file.Path;
import java.util.EnumMap;
import java.util.Map;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import com.chatbot.router.ModelType;

/**
 * Which provider and model answers for each routing slot. The router still picks local, fast or strong per
 * message; this decides what those slots mean. Choices come from settings ({@code MODELFLOW_LOCAL_MODEL},
 * {@code MODELFLOW_FAST_MODEL}, {@code MODELFLOW_STRONG_MODEL}) and can be changed while the app runs.
 */
@Component
public class ModelSelection {

	static final String DEFAULT_OPENAI_STRONG = "gpt-4.1";
	static final String DEFAULT_OPENAI_FAST = "gpt-4.1-mini";
	static final String DEFAULT_ANTHROPIC_STRONG = "claude-sonnet-5-5";
	static final String DEFAULT_ANTHROPIC_FAST = "claude-haiku-5-5";
	static final String DEFAULT_LOCAL = "qwen3.5:4b";

	private final Map<ModelType, ModelChoice> choices = new EnumMap<>(ModelType.class);
	private final Map<Provider, Boolean> keys = new EnumMap<>(Provider.class);
	private final SettingsFile settings;

	@Autowired
	public ModelSelection(Environment environment) {
		this(environment, new SettingsFile(Path.of(environment.getProperty("modelflow.home",
				Path.of(System.getProperty("user.home"), ".modelflow").toString())).resolve(".env")));
	}

	ModelSelection(Environment environment, SettingsFile settings) {
		this.settings = settings;
		for (Provider provider : Provider.values()) {
			keys.put(provider, provider.keyProperty() == null || usableKey(environment.getProperty(provider.keyProperty())));
		}
		boolean openAi = keys.get(Provider.OPENAI);
		boolean anthropic = keys.get(Provider.ANTHROPIC);
		// With only an Anthropic key, cloud slots default to Claude; otherwise they keep the earlier OpenAI defaults.
		Provider cloud = !openAi && anthropic ? Provider.ANTHROPIC : Provider.OPENAI;

		choices.put(ModelType.LOCAL, configured(environment, "agent.models.local", Provider.OLLAMA,
				new ModelChoice(Provider.OLLAMA, environment.getProperty("spring.ai.ollama.chat.options.model", DEFAULT_LOCAL))));
		choices.put(ModelType.CLOUD_FAST, configured(environment, "agent.models.fast", cloud, cloud == Provider.ANTHROPIC
				? new ModelChoice(Provider.ANTHROPIC, DEFAULT_ANTHROPIC_FAST)
				: new ModelChoice(Provider.OPENAI, environment.getProperty("agent.cloud.fast-model", DEFAULT_OPENAI_FAST))));
		choices.put(ModelType.CLOUD_STRONG, configured(environment, "agent.models.strong", cloud, cloud == Provider.ANTHROPIC
				? new ModelChoice(Provider.ANTHROPIC, DEFAULT_ANTHROPIC_STRONG)
				: new ModelChoice(Provider.OPENAI, environment.getProperty("spring.ai.openai.chat.options.model", DEFAULT_OPENAI_STRONG))));
	}

	private static ModelChoice configured(Environment environment, String property, Provider fallback, ModelChoice otherwise) {
		ModelChoice choice = ModelChoice.parse(environment.getProperty(property), fallback);
		return choice != null ? choice : otherwise;
	}

	static boolean usableKey(String key) {
		return key != null && !key.isBlank() && !key.strip().equals(Provider.MISSING_KEY);
	}

	public ModelChoice get(ModelType slot) {
		return choices.get(slot);
	}

	public Map<ModelType, ModelChoice> all() {
		synchronized (choices) {
			return Map.copyOf(choices);
		}
	}

	public boolean hasKey(Provider provider) {
		return keys.get(provider);
	}

	public Path settingsFile() {
		return settings.path();
	}

	/** Uses {@code choice} for {@code slot} from the next message on, and saves it for later sessions. */
	public void set(ModelType slot, ModelChoice choice) throws IOException {
		if (slot == ModelType.LOCAL && choice.provider() != Provider.OLLAMA) {
			throw new IllegalArgumentException("The local slot runs on this computer, so it needs an Ollama model.");
		}
		if (slot != ModelType.LOCAL && !choice.provider().isCloud()) {
			throw new IllegalArgumentException("The fast and strong slots use OpenAI or Anthropic models.");
		}
		settings.set(settingName(slot), choice.id());
		if (slot == ModelType.LOCAL) {
			settings.set("MODELFLOW_LOCAL_ENABLED", "true");
		}
		synchronized (choices) {
			choices.put(slot, choice);
		}
	}

	public static String settingName(ModelType slot) {
		return switch (slot) {
			case LOCAL -> "MODELFLOW_LOCAL_MODEL";
			case CLOUD_FAST -> "MODELFLOW_FAST_MODEL";
			case CLOUD_STRONG -> "MODELFLOW_STRONG_MODEL";
		};
	}

	/** Short slot name used by commands: local, fast, strong. */
	public static String slotName(ModelType slot) {
		return switch (slot) {
			case LOCAL -> "local";
			case CLOUD_FAST -> "fast";
			case CLOUD_STRONG -> "strong";
		};
	}

	public static ModelType parseSlot(String text) {
		return switch (text.strip().toLowerCase(java.util.Locale.ROOT)) {
			case "local" -> ModelType.LOCAL;
			case "fast" -> ModelType.CLOUD_FAST;
			case "strong", "cloud" -> ModelType.CLOUD_STRONG;
			default -> null;
		};
	}
}
