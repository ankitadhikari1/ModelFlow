package com.chatbot.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import java.util.List;

import org.jline.terminal.Terminal;
import org.jline.utils.AttributedString;
import org.junit.jupiter.api.Test;

class TerminalViewportTest {

	@Test
	void composerStaysAtTheBottomAsTranscriptAndActivityChange() {
		TerminalViewport viewport = new TerminalViewport(mock(Terminal.class), true);
		viewport.append("Previous answer");
		TerminalViewport.Frame idle = viewport.layout(60, 18, "You ❯ ", "draft", "dra", List.of(), List.of());

		viewport.append("New answer");
		TerminalViewport.Frame busy = viewport.layout(60, 18, "You ❯ ", "draft", "dra",
				List.of(new AttributedString("Thinking…")), List.of(new AttributedString("Command suggestion")));

		assertEquals(16, idle.cursorRow());
		assertEquals(idle.cursorRow(), busy.cursorRow());
		assertEquals(12, busy.cursorColumn());
		assertEquals(18, busy.rows().size());
		assertEquals("New answer", busy.rows().get(1).toString());
		assertEquals("Thinking…", busy.rows().get(2).toString());
		assertEquals(AttributedString.EMPTY, busy.rows().get(3));
		assertEquals("Command suggestion", busy.rows().get(14).toString());
		assertEquals("  " + "─".repeat(55), busy.rows().get(15).toString());
		assertEquals("   You ❯ draft", busy.rows().get(16).toAnsi());
	}

	@Test
	void scrollingMovesTheTranscriptWithoutReplacingTheDraft() {
		TerminalViewport viewport = new TerminalViewport(mock(Terminal.class), false);
		for (int index = 1; index <= 12; index++) {
			viewport.append("Reply " + index);
		}

		TerminalViewport.Frame latest = viewport.layout(60, 8, "You ❯ ", "my draft", "my draft", List.of(), List.of());
		assertEquals("Reply 8", latest.rows().getFirst().toString());

		viewport.scrollLines(3);
		TerminalViewport.Frame earlier = viewport.layout(60, 8, "You ❯ ", "my draft", "my draft", List.of(), List.of());
		assertEquals("Reply 5", earlier.rows().getFirst().toString());
		assertEquals(latest.cursorRow(), earlier.cursorRow());
		assertEquals(latest.rows().get(6), earlier.rows().get(6));

		viewport.scrollPage(1);
		assertEquals("Reply 1", viewport.layout(60, 8, "You ❯ ", "", "", List.of(), List.of()).rows().getFirst().toString());
		viewport.scrollLines(-100);
		assertEquals("Reply 8", viewport.layout(60, 8, "You ❯ ", "", "", List.of(), List.of()).rows().getFirst().toString());
	}

	@Test
	void canScrollToTheStartOfOneWrappedReply() {
		TerminalViewport viewport = new TerminalViewport(mock(Terminal.class), false);
		viewport.append("Start of the reply " + "details ".repeat(30));
		TerminalViewport.Frame latest = viewport.layout(24, 8, "You ❯ ", "", "", List.of(), List.of());
		assertFalse(latest.rows().getFirst().toString().contains("Start of the reply"));

		viewport.scrollLines(100);
		TerminalViewport.Frame earliest = viewport.layout(24, 8, "You ❯ ", "", "", List.of(), List.of());
		assertTrue(earliest.rows().getFirst().toString().startsWith("Start of the reply"));
	}

	@Test
	void longDraftCanScrollWithinTheComposerAndResize() {
		TerminalViewport viewport = new TerminalViewport(mock(Terminal.class), false);
		String text = "A longer draft with enough words to wrap across several input rows";

		TerminalViewport.Frame narrow = viewport.layout(20, 9, "You ❯ ", text, text, List.of(), List.of());
		TerminalViewport.Frame wide = viewport.layout(100, 22, "You ❯ ", text, "A longer", List.of(), List.of());

		assertEquals(7, narrow.cursorRow());
		assertEquals(9, narrow.rows().size());
		assertEquals(20, wide.cursorRow());
		assertTrue(wide.rows().get(20).toString().contains(text));
		assertFalse(wide.rows().get(20).toAnsi().contains("\u001B"));
	}

	@Test
	void copiesAcrossWrappedRowsAndKeepsRealLineBreaks() {
		TerminalViewport viewport = new TerminalViewport(mock(Terminal.class), true);
		viewport.append("0123456789\033[31m界bé\033[0m\nnext");
		TerminalViewport.Frame frame = viewport.layout(13, 12, "", "", "", List.of(), List.of());
		TerminalSelection selection = new TerminalSelection(frame, 1, 2);

		selection.extend(11, 0);

		assertEquals("界bé\nne", selection.text());
		assertEquals(frame.rows().getFirst().toString(), selection.highlightedFrame().rows().getFirst().toString());
		assertTrue(selection.highlightedFrame().rows().getFirst().toAnsi().contains("\033["));
		assertFalse(selection.highlightedFrame().rows().getFirst().equals(frame.rows().getFirst()));
	}

	@Test
	void clickingWithoutDraggingLeavesTheClipboardAlone() {
		TerminalViewport viewport = new TerminalViewport(mock(Terminal.class), false);
		viewport.append("Reply");
		TerminalViewport.Frame frame = viewport.layout(60, 18, "", "", "", List.of(), List.of());

		assertEquals("", new TerminalSelection(frame, 1, 0).text());
	}
}
