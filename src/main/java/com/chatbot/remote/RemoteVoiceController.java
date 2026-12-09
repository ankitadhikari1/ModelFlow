package com.chatbot.remote;

import java.io.IOException;

import org.springframework.context.annotation.Profile;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.chatbot.voice.SpeechToText;

import jakarta.servlet.http.HttpServletRequest;

@RestController
@Profile("remote")
class RemoteVoiceController {

	private static final int MAX_AUDIO_BYTES = 10 * 1024 * 1024;
	private final SpeechToText speechToText;

	RemoteVoiceController(SpeechToText speechToText) {
		this.speechToText = speechToText;
	}

	@PostMapping(value = "/api/workspace/voice", consumes = {"audio/webm", "audio/mp4", "audio/ogg"})
	Transcript transcribe(HttpServletRequest request) throws IOException {
		String extension = MediaType.parseMediaType(request.getContentType()).getSubtype();
		if (request.getContentLengthLong() > MAX_AUDIO_BYTES) {
			throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE);
		}
		byte[] bytes = request.getInputStream().readNBytes(MAX_AUDIO_BYTES + 1);
		if (bytes.length > MAX_AUDIO_BYTES) {
			throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE);
		}
		if (bytes.length == 0) {
			throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "No audio was recorded");
		}
		var audio = new ByteArrayResource(bytes) {
			@Override
			public String getFilename() {
				return "recording." + extension;
			}
		};
		return new Transcript(speechToText.transcribe(audio));
	}

	record Transcript(String text) {
	}
}
