package com.chatbot.models;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/** Lists the models each provider offers to this user, and downloads Ollama models. */
@Component
public class ModelDirectory {

	/** OpenAI lists every model it serves; these are not chat models. */
	private static final Pattern NOT_CHAT = Pattern.compile(
			"(embedding|whisper|tts|dall-e|image|audio|realtime|transcribe|moderation|search|instruct|babbage|davinci|computer-use|sora)");
	private static final Pattern OPENAI_CHAT = Pattern.compile("^(gpt-|chatgpt-|o\\d).*");
	/** Dated snapshots such as gpt-4.1-2025-04-14 duplicate their undated alias. */
	private static final Pattern DATED = Pattern.compile(".*-\\d{4}-\\d{2}-\\d{2}$");

	private final HttpClient http = HttpClient.newBuilder()
			.connectTimeout(Duration.ofSeconds(10))
			.followRedirects(HttpClient.Redirect.NORMAL)
			.build();
	private final ObjectMapper json = new ObjectMapper();
	private final String openAiBase;
	private final String anthropicBase;
	private final String ollamaBase;
	private final String openAiKey;
	private final String anthropicKey;

	@Autowired
	public ModelDirectory(Environment environment) {
		this(environment.getProperty("spring.ai.openai.base-url", "https://api.openai.com"),
				environment.getProperty("spring.ai.anthropic.base-url", "https://api.anthropic.com"),
				environment.getProperty("spring.ai.ollama.base-url", "http://localhost:11434"),
				environment.getProperty(Provider.OPENAI.keyProperty()),
				environment.getProperty(Provider.ANTHROPIC.keyProperty()));
	}

	ModelDirectory(String openAiBase, String anthropicBase, String ollamaBase, String openAiKey, String anthropicKey) {
		this.openAiBase = trim(openAiBase);
		this.anthropicBase = trim(anthropicBase);
		this.ollamaBase = trim(ollamaBase);
		this.openAiKey = openAiKey;
		this.anthropicKey = anthropicKey;
	}

	/** One model a user can pick. {@code detail} is a display name or the download size. */
	public record ModelInfo(ModelChoice choice, String detail, Instant created) {
	}

	/** Models for {@code provider}, newest first. Undated aliases only unless {@code all} is set. */
	public List<ModelInfo> list(Provider provider, boolean all) throws IOException, InterruptedException {
		return switch (provider) {
			case OPENAI -> openAi(all);
			case ANTHROPIC -> anthropic(all);
			case OLLAMA -> installedLocal();
		};
	}

	private List<ModelInfo> openAi(boolean all) throws IOException, InterruptedException {
		requireKey(Provider.OPENAI, openAiKey);
		String url = openAiBase.endsWith("/v1") ? openAiBase + "/models" : openAiBase + "/v1/models";
		JsonNode body = get(HttpRequest.newBuilder(URI.create(url)).header("Authorization", "Bearer " + openAiKey.strip()),
				Provider.OPENAI);
		List<ModelInfo> models = new ArrayList<>();
		for (JsonNode model : body.path("data")) {
			String id = model.path("id").asText("");
			String lower = id.toLowerCase(Locale.ROOT);
			if (!OPENAI_CHAT.matcher(lower).matches() || NOT_CHAT.matcher(lower).find() || (!all && DATED.matcher(id).matches())) {
				continue;
			}
			models.add(new ModelInfo(new ModelChoice(Provider.OPENAI, id), "",
					Instant.ofEpochSecond(model.path("created").asLong(0))));
		}
		models.sort(Comparator.comparing(ModelInfo::created).reversed().thenComparing(info -> info.choice().model()));
		return models;
	}

	private List<ModelInfo> anthropic(boolean all) throws IOException, InterruptedException {
		requireKey(Provider.ANTHROPIC, anthropicKey);
		JsonNode body = get(HttpRequest.newBuilder(URI.create(anthropicBase + "/v1/models?limit=1000"))
				.header("x-api-key", anthropicKey.strip())
				.header("anthropic-version", "2023-06-01"), Provider.ANTHROPIC);
		List<ModelInfo> models = new ArrayList<>();
		for (JsonNode model : body.path("data")) {
			String id = model.path("id").asText("");
			if (id.isEmpty()) {
				continue;
			}
			models.add(new ModelInfo(new ModelChoice(Provider.ANTHROPIC, id), model.path("display_name").asText(""),
					parseInstant(model.path("created_at").asText(""))));
		}
		// The API already lists newest first; keep that order but make it explicit.
		models.sort(Comparator.comparing(ModelInfo::created).reversed());
		return models;
	}

	/** Models already downloaded into Ollama. */
	public List<ModelInfo> installedLocal() throws IOException, InterruptedException {
		JsonNode body = get(HttpRequest.newBuilder(URI.create(ollamaBase + "/api/tags")), Provider.OLLAMA);
		List<ModelInfo> models = new ArrayList<>();
		for (JsonNode model : body.path("models")) {
			String name = model.path("name").asText("");
			// Embedding models such as nomic-embed-text cannot chat.
			if (!name.isEmpty() && !name.toLowerCase(Locale.ROOT).contains("embed")) {
				models.add(new ModelInfo(new ModelChoice(Provider.OLLAMA, name), formatSize(model.path("size").asLong(0)),
						parseInstant(model.path("modified_at").asText(""))));
			}
		}
		models.sort(Comparator.comparing(ModelInfo::created).reversed());
		return models;
	}

	public boolean localRunning() {
		try {
			installedLocal();
			return true;
		} catch (IOException exception) {
			return false;
		} catch (InterruptedException exception) {
			Thread.currentThread().interrupt();
			return false;
		}
	}

	public boolean installed(String model) throws IOException, InterruptedException {
		String wanted = withDefaultTag(model);
		return installedLocal().stream().anyMatch(info -> withDefaultTag(info.choice().model()).equals(wanted));
	}

	/**
	 * Downloads {@code model} from the Ollama library, reporting progress as short lines. Ollama keeps the
	 * download if it is interrupted and resumes it next time.
	 */
	public void pull(String model, Consumer<String> progress) throws IOException, InterruptedException {
		HttpRequest request = HttpRequest.newBuilder(URI.create(ollamaBase + "/api/pull"))
				.header("Content-Type", "application/json")
				.POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(java.util.Map.of("model", model, "stream", true))))
				.build();
		HttpResponse<java.io.InputStream> response = send(request, HttpResponse.BodyHandlers.ofInputStream(), Provider.OLLAMA);
		try (BufferedReader reader = new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
			if (response.statusCode() != 200) {
				throw new IOException(errorMessage(Provider.OLLAMA, response.statusCode(), reader.lines().reduce("", String::concat)));
			}
			String lastStatus = "";
			int lastPercent = -1;
			String line;
			while ((line = reader.readLine()) != null) {
				if (line.isBlank()) {
					continue;
				}
				JsonNode event = json.readTree(line);
				if (event.hasNonNull("error")) {
					String error = event.path("error").asText();
					throw new IOException(error.contains("file does not exist") || error.contains("not found")
							? model + " is not in the Ollama library. Browse models at https://ollama.com/library"
							: "Ollama could not download " + model + ": " + error);
				}
				String status = event.path("status").asText("");
				long total = event.path("total").asLong(0);
				long completed = event.path("completed").asLong(0);
				if (total > 0 && status.startsWith("pulling")) {
					int percent = (int) (completed * 100 / total);
					if (percent / 10 != lastPercent / 10 || percent == 100 && lastPercent != 100) {
						progress.accept("Downloading " + formatSize(total) + "… " + percent + "%");
						lastPercent = percent;
					}
				} else if (!status.equals(lastStatus) && !status.startsWith("pulling")) {
					progress.accept(capitalize(status));
				}
				lastStatus = status;
			}
		}
	}

	/**
	 * Whether the model can call tools. ModelFlow relies on tools, so models without them can only chat. Returns
	 * null when Ollama does not report capabilities (versions before 0.6).
	 */
	public Boolean supportsTools(String model) throws IOException, InterruptedException {
		HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(ollamaBase + "/api/show"))
				.header("Content-Type", "application/json")
				.POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(java.util.Map.of("model", model))));
		JsonNode capabilities = get(request, Provider.OLLAMA).path("capabilities");
		if (!capabilities.isArray()) {
			return null;
		}
		for (JsonNode capability : capabilities) {
			if (capability.asText().equals("tools")) {
				return true;
			}
		}
		return false;
	}

	private JsonNode get(HttpRequest.Builder request, Provider provider) throws IOException, InterruptedException {
		HttpResponse<String> response = send(request.timeout(Duration.ofSeconds(30)).build(),
				HttpResponse.BodyHandlers.ofString(), provider);
		if (response.statusCode() != 200) {
			throw new IOException(errorMessage(provider, response.statusCode(), response.body()));
		}
		return json.readTree(response.body());
	}

	private <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler, Provider provider)
			throws IOException, InterruptedException {
		try {
			return http.send(request, handler);
		} catch (java.net.ConnectException exception) {
			throw new IOException(provider == Provider.OLLAMA
					? "Ollama is not running. Start it with `ollama serve`, or install it from https://ollama.com"
					: "Could not reach " + provider.displayName() + ". Check your internet connection.", exception);
		}
	}

	private String errorMessage(Provider provider, int status, String body) {
		String detail = "";
		try {
			JsonNode error = json.readTree(body).path("error");
			detail = error.isTextual() ? error.asText() : error.path("message").asText("");
		} catch (IOException ignored) {
			// Not JSON; the status code says enough.
		}
		String key = provider.keyVariable();
		return switch (status) {
			case 401, 403 -> provider.displayName() + " rejected the API key. Set a valid one with `modelflow config set "
					+ key + " <key>` and restart.";
			case 404 -> provider == Provider.OLLAMA && !detail.isEmpty() ? detail : provider.displayName() + " returned 404"
					+ (detail.isEmpty() ? "." : ": " + detail);
			default -> provider.displayName() + " returned HTTP " + status + (detail.isEmpty() ? "." : ": " + detail);
		};
	}

	private static void requireKey(Provider provider, String key) throws IOException {
		if (!ModelSelection.usableKey(key)) {
			throw new IOException("No " + provider.displayName() + " API key. Add one with `modelflow config set "
					+ provider.keyVariable() + " <key>` and restart.");
		}
	}

	static String withDefaultTag(String model) {
		return model.contains(":") ? model : model + ":latest";
	}

	private static Instant parseInstant(String text) {
		try {
			return text.isEmpty() ? Instant.EPOCH : java.time.OffsetDateTime.parse(text).toInstant();
		} catch (java.time.format.DateTimeParseException exception) {
			return Instant.EPOCH;
		}
	}

	static String formatSize(long bytes) {
		if (bytes <= 0) {
			return "";
		}
		double gigabytes = bytes / 1_000_000_000.0;
		return gigabytes >= 1 ? String.format(Locale.ROOT, "%.1f GB", gigabytes)
				: String.format(Locale.ROOT, "%d MB", Math.max(1, bytes / 1_000_000));
	}

	private static String capitalize(String text) {
		return text.isEmpty() ? text : Character.toUpperCase(text.charAt(0)) + text.substring(1);
	}

	private static String trim(String url) {
		return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
	}
}
