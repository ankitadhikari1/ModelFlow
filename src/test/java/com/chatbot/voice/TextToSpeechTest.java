package com.chatbot.voice;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class TextToSpeechTest {

	@Test
	void stripsMarkdownSymbolsSoTheyAreNotReadAloud() {
		String reply = "## Plan\n- **First**, run `make`\n* Then ~~skip~~ nothing";

		assertEquals("Plan\nFirst, run make\nThen skip nothing", TextToSpeech.forSpeech(reply));
	}

	@Test
	void keepsShortRepliesWhole() {
		assertEquals("Hello there.", TextToSpeech.forSpeech("  Hello there.  "));
	}

	@Test
	void cutsLongRepliesAtAWordBoundaryWithinTheLimit() {
		String longReply = "word ".repeat(2000);

		String spoken = TextToSpeech.forSpeech(longReply);

		assertTrue(spoken.length() <= TextToSpeech.MAX_CHARS);
		assertTrue(spoken.endsWith("word"));
	}
}
