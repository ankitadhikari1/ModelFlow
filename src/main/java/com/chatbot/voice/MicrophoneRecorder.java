package com.chatbot.voice;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import javax.sound.sampled.AudioFileFormat;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.LineUnavailableException;
import javax.sound.sampled.TargetDataLine;

import org.springframework.stereotype.Component;

/**
 * Records from the default microphone. Speech models work best on 16 kHz mono audio, so that is
 * the format used here.
 */
@Component
public class MicrophoneRecorder {

	private static final AudioFormat FORMAT = new AudioFormat(16_000f, 16, 1, true, false);

	/** Starts capturing immediately. Call {@link Recording#stop()} to finish and get the WAV file. */
	public Recording start() throws LineUnavailableException {
		TargetDataLine line = AudioSystem.getTargetDataLine(FORMAT);
		line.open(FORMAT);
		line.start();
		return new Recording(line);
	}

	public static final class Recording {

		private final TargetDataLine line;
		private final ByteArrayOutputStream pcm = new ByteArrayOutputStream();
		private volatile boolean running = true;
		private final Thread reader;

		private Recording(TargetDataLine line) {
			this.line = line;
			this.reader = new Thread(this::readLoop, "microphone-reader");
			this.reader.setDaemon(true);
			this.reader.start();
		}

		private void readLoop() {
			byte[] buffer = new byte[4096];
			while (running) {
				int read = line.read(buffer, 0, buffer.length);
				if (read > 0) {
					synchronized (pcm) {
						pcm.write(buffer, 0, read);
					}
				}
			}
		}

		/** Stops capturing and writes the audio to a temporary WAV file. The caller deletes it. */
		public Path stop() throws IOException, InterruptedException {
			running = false;
			line.stop();
			line.close();
			reader.join();

			byte[] audio;
			synchronized (pcm) {
				audio = pcm.toByteArray();
			}
			if (audio.length == 0) {
				throw new IOException("No audio was captured. Check the microphone input and permissions.");
			}

			Path file = Files.createTempFile("voice-input-", ".wav");
			try {
				AudioInputStream stream = new AudioInputStream(new ByteArrayInputStream(audio), FORMAT,
						audio.length / FORMAT.getFrameSize());
				AudioSystem.write(stream, AudioFileFormat.Type.WAVE, file.toFile());
			} catch (IOException exception) {
				Files.deleteIfExists(file);
				throw exception;
			}
			return file;
		}
	}
}
