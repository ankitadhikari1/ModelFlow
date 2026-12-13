package com.chatbot.service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

import org.springframework.ai.image.ImagePrompt;
import org.springframework.ai.openai.OpenAiImageModel;
import org.springframework.stereotype.Service;

import com.openai.errors.OpenAIIoException;
import com.openai.errors.OpenAIServiceException;

@Service
public class ImageGenerationService {

	private static final Pattern FILE_NAME = Pattern.compile("image-[0-9]{13}-[0-9a-f-]{36}\\.png");
	private static final int MAX_PROMPT_LENGTH = 32_000;

	private final OpenAiImageModel model;
	private final Path directory;

	public ImageGenerationService(OpenAiImageModel model,
			@org.springframework.beans.factory.annotation.Value("${chatbot.images.directory:generated_image}") String directory) {
		this.model = model;
		this.directory = Path.of(directory).toAbsolutePath().normalize();
	}

	public Path directory() {
		return directory;
	}

	public String modelName() {
		return model.getOptions().getModel();
	}

	public void validatePrompt(String prompt) {
		if (prompt.isBlank()) {
			throw new IllegalArgumentException("Use /image <prompt>.");
		}
		if (prompt.length() > MAX_PROMPT_LENGTH) {
			throw new IllegalArgumentException("Image prompts must be at most 32,000 characters.");
		}

	}

	public Path generate(String prompt) throws IOException {
		validatePrompt(prompt);
		Files.createDirectories(directory);
		if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
			throw new IOException("The image folder is unavailable: " + directory);
		}

		byte[] png;
		try {
			String encoded = model.call(new ImagePrompt(prompt)).getResult().getOutput().getB64Json();
			if (encoded == null || encoded.isEmpty()) {
				throw new IllegalStateException("The image model returned no image data.");
			}
			png = Base64.getDecoder().decode(encoded);
		} catch (OpenAIServiceException exception) {
			throw new IOException(providerError(exception), exception);
		} catch (OpenAIIoException exception) {
			throw new IOException("Could not reach OpenAI or the image request timed out. Try again.", exception);
		} catch (RuntimeException exception) {
			throw new IOException("OpenAI did not return a usable image (" + exception.getClass().getSimpleName() + ").",
					exception);
		}

		Path image = directory.resolve("image-" + System.currentTimeMillis() + "-" + UUID.randomUUID() + ".png");
		Path temporary = Files.createTempFile(directory, ".image-", ".tmp");
		try {
			Files.write(temporary, png);
			return Files.move(temporary, image, StandardCopyOption.ATOMIC_MOVE);
		} finally {
			Files.deleteIfExists(temporary);
		}
	}

	private String providerError(OpenAIServiceException exception) {
		String modelName = modelName();
		String code = exception.code().orElse("");
		String errorKind = "invalid_value".equals(code) && exception.param().filter("model"::equals).isPresent()
				? "model_not_found" : code;
		String reason = switch (errorKind) {
			case "insufficient_quota", "billing_hard_limit_reached" ->
					"The OpenAI project is out of API quota. Check its billing and usage limits.";
			case "model_not_found" -> "The OpenAI project cannot use " + modelName
					+ ". Check model access or set OPENAI_IMAGE_MODEL to a model available to this project.";
			case "moderation_blocked", "content_policy_violation" -> "OpenAI blocked this image prompt. Try a different prompt.";
			default -> switch (exception.statusCode()) {
				case 400, 422 -> "OpenAI rejected the image request for " + modelName + ".";
				case 401 -> "OpenAI rejected the API key. Run 'modelflow setup' or check OPENAI_API_KEY.";
				case 403 -> "OpenAI denied access to " + modelName + ". Check the project's image model permissions "
						+ "and organization verification.";
				case 429 -> "OpenAI rate-limited image generation. Wait a moment and try again.";
				default -> "OpenAI could not generate the image.";
			};
		};
		return reason + " (HTTP " + exception.statusCode()
				+ (code.matches("[a-z0-9_]{1,64}") ? ", " + code : "") + ")";
	}

	public List<String> list() throws IOException {
		if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
			return List.of();
		}
		try (var files = Files.list(directory)) {
			return files.filter(this::isImage)
					.map(path -> path.getFileName().toString())
					.sorted(Comparator.reverseOrder())
					.toList();
		}
	}

	public Path find(String filename) {
		if (!FILE_NAME.matcher(filename).matches() || !Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
			return null;
		}
		Path image = directory.resolve(filename);
		return isImage(image) ? image : null;
	}

	private boolean isImage(Path path) {
		return FILE_NAME.matcher(path.getFileName().toString()).matches()
				&& Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS);
	}
}
