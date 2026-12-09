package com.chatbot.voice;

import java.nio.file.Path;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.ai.openai.OpenAiAudioTranscriptionModel;
import org.springframework.ai.openai.OpenAiAudioTranscriptionOptions;
import org.springframework.ai.audio.transcription.AudioTranscriptionPrompt;
import org.springframework.stereotype.Service;

/** Turns a recorded audio file into text with OpenAI. The audio leaves this computer. */
@Service
public class SpeechToText {

	private final OpenAiAudioTranscriptionModel model;
	private final String transcriptionModel;
	private final String language;

	public SpeechToText(OpenAiAudioTranscriptionModel model,
			@Value("${voice.transcription-model:gpt-4o-transcribe}") String transcriptionModel,
			@Value("${voice.language:}") String language) {
		this.model = model;
		this.transcriptionModel = transcriptionModel;
		// Blank means "detect the language automatically".
		this.language = language == null || language.isBlank() ? null : language.trim();
	}

	public String transcribe(Path audioFile) {
		return transcribe(new FileSystemResource(audioFile));
	}

	public String transcribe(Resource audio) {
		OpenAiAudioTranscriptionOptions options = OpenAiAudioTranscriptionOptions.builder()
				.model(transcriptionModel)
				.language(language)
				.build();

		String text = model.call(new AudioTranscriptionPrompt(audio, options))
				.getResult()
				.getOutput();

		return text == null ? "" : text.trim();
	}
}
