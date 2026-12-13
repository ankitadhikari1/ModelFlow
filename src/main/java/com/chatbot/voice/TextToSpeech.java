package com.chatbot.voice;

import java.io.IOException;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.LineUnavailableException;
import javax.sound.sampled.SourceDataLine;
import java.util.regex.Pattern;

import org.springframework.ai.audio.tts.TextToSpeechPrompt;
import org.springframework.ai.openai.OpenAiAudioSpeechModel;
import org.springframework.ai.openai.OpenAiAudioSpeechOptions;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * Reads text aloud: OpenAI makes raw PCM audio and Java Sound plays it, so it works the same on macOS, Windows
 * and Linux without an external player.
 */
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
				.responseFormat(OpenAiAudioSpeechOptions.AudioResponseFormat.PCM)
				.build();

		byte[] audio = model.call(new TextToSpeechPrompt(spoken, options)).getResult().getOutput();
		play(audio);
	}

	/** OpenAI's PCM output: 24 kHz, 16-bit signed little-endian, mono. */
	static final AudioFormat PCM_FORMAT = new AudioFormat(24_000f, 16, 1, true, false);

	private static void play(byte[] pcm) throws IOException, InterruptedException {
		SourceDataLine line;
		try {
			line = AudioSystem.getSourceDataLine(PCM_FORMAT);
			line.open(PCM_FORMAT);
		} catch (LineUnavailableException | IllegalArgumentException exception) {
			throw new IOException("No audio output device is available.", exception);
		}
		try {
			line.start();
			int chunk = 4_800; // 100 ms, so an interrupt stops playback quickly.
			for (int offset = 0; offset < pcm.length; offset += chunk) {
				if (Thread.currentThread().isInterrupted()) {
					line.stop();
					line.flush();
					throw new InterruptedException("Playback stopped");
				}
				line.write(pcm, offset, Math.min(chunk, pcm.length - offset) & ~1);
			}
			line.drain();
		} finally {
			line.close();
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
