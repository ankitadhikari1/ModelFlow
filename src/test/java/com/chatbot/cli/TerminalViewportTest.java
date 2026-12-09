package com.chatbot.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.List;
import java.util.UUID;

import org.jline.terminal.Size;
import org.jline.terminal.Terminal;
import org.jline.utils.AttributedString;
import org.junit.jupiter.api.Test;

import com.chatbot.service.FileChange;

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
	void changingChatsDropsOldScrollbackAndKeepsTheComposer() {
		TerminalViewport viewport = new TerminalViewport(mock(Terminal.class), false);
		for (int index = 1; index <= 12; index++) {
			viewport.append("Old reply " + index);
		}
		viewport.scrollPage(1);
		viewport.setCopyNotice("Copied from old chat");
		viewport.resetTranscript();
		viewport.append("New chat");
		var frame = viewport.layout(60, 8, "You ❯ ", "draft", "draft", List.of(), List.of());
		assertEquals("New chat", frame.rows().getFirst().toString());
		assertEquals("   You ❯ draft", frame.rows().get(6).toString());
		assertFalse(frame.rows().stream().anyMatch(row -> row.toString().contains("Old reply")));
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

	@Test
	void opensAndClosesOnlyTheClickedDiffAndKeepsTheDraft() {
		Terminal terminal = mock(Terminal.class);
		when(terminal.getSize()).thenReturn(new Size(60, 18));
		when(terminal.writer()).thenReturn(new PrintWriter(new StringWriter()));
		TerminalViewport viewport = new TerminalViewport(terminal, true);
		viewport.appendDiff(diff("First.java", true));
		viewport.appendDiff(diff("Second.java", true));
		TerminalViewport.Frame closed = frame(viewport);
		assertEquals(2, closed.buttons().size());
		assertTrue(closed.fills().isEmpty());
		assertFalse(closed.rows().stream().anyMatch(row -> row.toString().contains("-old")));

		int first = closed.buttons().keySet().stream().min(Integer::compareTo).orElseThrow();
		viewport.startSelection(1, first);
		assertEquals("", viewport.finishSelection(1, first));
		assertTrue(frame(viewport).fills().isEmpty());
		viewport.startSelection(8, first);
		assertEquals("", viewport.finishSelection(8, first));
		TerminalViewport.Frame opened = frame(viewport);
		assertEquals(2, opened.fills().size());
		assertEquals(2, opened.fills().values().stream().distinct().count());
		assertTrue(opened.rows().stream().anyMatch(row -> row.toString().matches("\\s+8\\s+-old")));
		assertTrue(opened.rows().stream().anyMatch(row -> row.toString().contains("8  +new")));
		assertEquals(closed.rows().get(closed.cursorRow()), opened.rows().get(opened.cursorRow()));
		assertEquals(1, opened.rows().stream().filter(row -> row.toString().contains("Show details")).count());

		int expanded = opened.buttons().keySet().stream().min(Integer::compareTo).orElseThrow();
		viewport.startSelection(8, expanded);
		viewport.extendSelection(14, expanded);
		assertFalse(viewport.finishSelection(14, expanded).isEmpty());
		assertEquals(2, frame(viewport).fills().size());

		viewport.startSelection(8, expanded);
		assertEquals("", viewport.finishSelection(8, expanded));
		assertTrue(frame(viewport).fills().isEmpty());
	}

	@Test
	void toolCallsUpdateOneDisclosureAndKeepTheirOrderWhenFinishedOutOfOrder() {
		Terminal terminal = mock(Terminal.class);
		when(terminal.getSize()).thenReturn(new Size(60, 18));
		when(terminal.writer()).thenReturn(new PrintWriter(new StringWriter()));
		var viewport = new TerminalViewport(terminal, false);
		var group = new TerminalToolCalls();
		group.update(0, "findFiles", com.chatbot.service.ToolActivity.Status.REQUESTED);
		viewport.updateTools(group);
		group.update(1, "readTextFile", com.chatbot.service.ToolActivity.Status.RETURNED);
		viewport.updateTools(group);
		var collapsed = frame(viewport);
		assertEquals(1, collapsed.buttons().size());
		assertTrue(collapsed.rows().stream().anyMatch(row -> row.toString().contains("2 tool calls · 1 running")));
		assertFalse(collapsed.rows().stream().anyMatch(row -> row.toString().contains("findFiles")));
		assertTrue(viewport.toggleVisibleTools());
		group.update(0, "findFiles", com.chatbot.service.ToolActivity.Status.FAILED);
		viewport.updateTools(group);
		var rows = frame(viewport).rows().stream().map(Object::toString).toList();
		assertTrue(rows.contains("        findFiles · Failed"));
		assertTrue(rows.indexOf("        readTextFile · Done") > rows.indexOf("        findFiles · Failed"));
		assertTrue(viewport.toggleVisibleTools());
		assertEquals(1, frame(viewport).buttons().size());
	}

	@Test
	void keyboardTogglesDiffWithNoColor() {
		Terminal terminal = mock(Terminal.class);
		when(terminal.getSize()).thenReturn(new Size(60, 18));
		when(terminal.writer()).thenReturn(new PrintWriter(new StringWriter()));
		TerminalViewport viewport = new TerminalViewport(terminal, false);
		viewport.appendDiff(diff("Notes.txt", false));
		frame(viewport);
		assertTrue(viewport.toggleVisibleDiff());
		var expanded = frame(viewport);
		assertTrue(expanded.fills().isEmpty());
		assertTrue(expanded.rows().stream().anyMatch(row -> row.toString().contains("+new")));
		assertTrue(viewport.toggleVisibleDiff());
		assertFalse(frame(viewport).rows().stream().anyMatch(row -> row.toString().contains("+new")));
	}

	private static TerminalViewport.Frame frame(TerminalViewport viewport) {
		viewport.paint("You ❯ ", "draft", "draft", List.of(), List.of());
		return viewport.layout(60, 18, "You ❯ ", "draft", "draft", List.of(), List.of());
	}

	private static TerminalDiff diff(String name, boolean color) {
		return new TerminalDiff(new FileChange(UUID.randomUUID(), "/project/" + name, FileChange.Kind.MODIFIED, 1, 1,
				List.of(new FileChange.Hunk(8, 1, 8, 1, List.of("-old", "+new"))), null), color);
	}
}
