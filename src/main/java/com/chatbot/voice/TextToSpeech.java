package com.chatbot.voice;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;

import org.springframework.ai.audio.tts.TextToSpeechPrompt;
import org.springframework.ai.openai.OpenAiAudioSpeechModel;
import org.springframework.ai.openai.OpenAiAudioSpeechOptions;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/** Reads text aloud: OpenAI makes the audio, macOS {@code afplay} plays it. */
@Service
public class TextToSpeech {

	/** OpenAI's speech endpoint rejects input longer than this many characters. */
	static final int MAX_CHARS = 4000;

	private static final Pattern HEADING = Pattern.compile("(?m)^\\s*#{1,6}\\s+");
	private static final Pattern BULLET = Pattern.compile("(?m)^\\s*[-*+]\\s+");
	private static final Pattern MARKUP = Pattern.compile("\\*\\*|\\*|`|~~");

	private final OpenAiAudioSpeechModel model;
	private final String speechModel;
	private final String voice;

	public TextToSpeech(OpenAiAudioSpeechModel model,
			@Value("${voice.speech-model:gpt-4o-mini-tts}") String speechModel,
			@Value("${voice.voice:alloy}") String voice) {
		this.model = model;
		this.speechModel = speechModel;
		this.voice = voice;
	}

	/** Blocks until the audio has finished playing. */
	public void speak(String text) throws IOException, InterruptedException {
		String spoken = forSpeech(text);
		if (spoken.isBlank()) {
			return;
		}

		OpenAiAudioSpeechOptions options = OpenAiAudioSpeechOptions.builder()
				.model(speechModel)
				.voice(voice)
				.responseFormat(OpenAiAudioSpeechOptions.AudioResponseFormat.MP3)
				.build();

		byte[] audio = model.call(new TextToSpeechPrompt(spoken, options)).getResult().getOutput();

		Path file = Files.createTempFile("reply-", ".mp3");
		try {
			Files.write(file, audio);
			Process player = new ProcessBuilder("afplay", file.toString())
					.redirectOutput(ProcessBuilder.Redirect.DISCARD)
					.redirectError(ProcessBuilder.Redirect.DISCARD)
					.start();
			if (player.waitFor() != 0) {
				throw new IOException("afplay could not play the reply audio.");
			}
		} finally {
			Files.deleteIfExists(file);
		}
	}

	/**
	 * Removes markdown symbols that would be read out loud, and shortens the text to what the
	 * speech endpoint accepts. Shortened replies are cut at a word boundary.
	 */
	static String forSpeech(String text) {
		String cleaned = HEADING.matcher(text).replaceAll("");
		cleaned = BULLET.matcher(cleaned).replaceAll("");
		cleaned = MARKUP.matcher(cleaned).replaceAll("").trim();

		if (cleaned.length() <= MAX_CHARS) {
			return cleaned;
		}
		int cut = cleaned.lastIndexOf(' ', MAX_CHARS);
		return cleaned.substring(0, cut > 0 ? cut : MAX_CHARS);
	}
}
