package com.chatbot.cli;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;

import org.jline.terminal.Terminal;
import org.jline.utils.AttributedString;
import org.jline.utils.AttributedStringBuilder;
import org.jline.utils.AttributedStyle;
import org.jline.utils.InfoCmp.Capability;

/** Displays the current conversation above a composer pinned to the bottom of the terminal. */
final class TerminalViewport {

	private static final int MAX_TRANSCRIPT_LINES = 2_000;
	private static final int MAX_INPUT_ROWS = 5;

	private final Terminal terminal;
	private final boolean color;
	private final Deque<TranscriptLine> transcript = new ArrayDeque<>();
	private int transcriptWidth = 80;
	private int transcriptRowCount;
	private int scrollOffset;
	private int visibleTranscriptRows = 1;
	private int previousWidth;
	private int previousHeight;
	private List<AttributedString> displayedRows = List.of();
	private Frame displayedFrame;
	private TerminalSelection selection;
	private String copyNotice = "";

	static boolean isSupported(Terminal terminal) {
		return terminal.getStringCapability(Capability.enter_ca_mode) != null
				&& terminal.getStringCapability(Capability.exit_ca_mode) != null
				&& terminal.getStringCapability(Capability.cursor_address) != null
				&& terminal.getStringCapability(Capability.clear_screen) != null
				&& terminal.getStringCapability(Capability.clr_eol) != null;
	}

	TerminalViewport(Terminal terminal, boolean color) {
		this.terminal = terminal;
		this.color = color;
		terminal.puts(Capability.enter_ca_mode);
	}

	void append(String text) {
		String[] lines = text.replace("\r", "").split("\n", -1);
		int count = text.endsWith("\n") ? lines.length - 1 : lines.length;
		for (int index = 0; index < count; index++) {
			AttributedString textLine = AttributedString.fromAnsi(lines[index]);
			TranscriptLine line = appendWrapped(textLine);
			if (scrollOffset > 0) {
				scrollOffset += line.rows().size();
			}
			if (transcript.size() > MAX_TRANSCRIPT_LINES) {
				transcriptRowCount -= transcript.removeFirst().rows().size();
			}
		}
		scrollOffset = Math.min(scrollOffset, oldestPage());
	}

	private TranscriptLine appendWrapped(AttributedString text) {
		List<AttributedString> rows = text.columnSplitLength(transcriptWidth);
		TranscriptLine line = new TranscriptLine(text, rows);
		transcript.addLast(line);
		transcriptRowCount += rows.size();
		return line;
	}

	private void reflowTranscript(int width) {
		if (transcriptWidth == width) {
			return;
		}
		transcriptWidth = width;
		transcriptRowCount = 0;
		int count = transcript.size();
		for (int index = 0; index < count; index++) {
			appendWrapped(transcript.removeFirst().text());
		}
	}

	void scrollPage(int direction) {
		scrollLines(direction * Math.max(1, visibleTranscriptRows - 1));
	}

	void scrollLines(int lines) {
		cancelSelection();
		scrollOffset = Math.max(0, Math.min(oldestPage(), scrollOffset + lines));
	}

	private int oldestPage() {
		return Math.max(0, transcriptRowCount - visibleTranscriptRows);
	}

	void followLatest() {
		scrollOffset = 0;
	}

	void clearDisplay() {
		cancelSelection();
		displayedFrame = null;
		terminal.puts(Capability.clear_screen);
		displayedRows = List.of();
	}

	void startSelection(int column, int row) {
		if (displayedFrame != null) {
			selection = new TerminalSelection(displayedFrame, column, row);
		}
	}

	void extendSelection(int column, int row) {
		if (selection != null) {
			selection.extend(column, row);
		}
	}

	String finishSelection(int column, int row) {
		if (selection == null) {
			return "";
		}
		selection.extend(column, row);
		String text = selection.text();
		cancelSelection();
		return text;
	}

	void cancelSelection() {
		selection = null;
	}

	void setCopyNotice(String notice) {
		copyNotice = notice;
	}

	void paint(String prompt, String input, String toCursor, List<AttributedString> activity,
			List<AttributedString> suggestions) {
		var size = terminal.getSize();
		int width = Math.max(1, size.getColumns());
		int height = Math.max(1, size.getRows());
		if (width != previousWidth || height != previousHeight) {
			clearDisplay();
			previousWidth = width;
			previousHeight = height;
		}

		Frame frame;
		if (selection == null) {
			frame = layout(width, height, prompt, input, toCursor, activity, suggestions);
			displayedFrame = frame;
		} else {
			// Keep the text under the pointer stable while incoming output updates the transcript.
			frame = selection.highlightedFrame();
		}
		List<AttributedString> rows = frame.rows();
		if (frame.noticeRow() >= 0 && !copyNotice.isEmpty()) {
			rows = new ArrayList<>(rows);
			rows.set(frame.noticeRow(), formatCopyNotice(width));
		}
		// Use absolute coordinates so a terminal's wrap mode cannot shift the composer during a resize.
		for (int row = 0; row < rows.size(); row++) {
			AttributedString line = rows.get(row);
			if (row < displayedRows.size() && line.equals(displayedRows.get(row))) {
				continue;
			}
			terminal.puts(Capability.cursor_address, row, 0);
			terminal.writer().print(line.toAnsi(terminal));
			terminal.puts(Capability.clr_eol);
		}
		displayedRows = rows;
		terminal.puts(Capability.cursor_address, frame.cursorRow(), frame.cursorColumn());
		terminal.flush();
	}

	Frame layout(int width, int height, String prompt, String input, String toCursor,
			List<AttributedString> activity, List<AttributedString> suggestions) {
		// Reserve the last column to avoid triggering the terminal's automatic wrap.
		int screenWidth = Math.max(1, width - 1);
		reflowTranscript(screenWidth);
		int margin = width >= 16 ? 2 : 0;
		int inset = width >= 8 ? 1 : 0;
		int paddingRows = height >= 8 ? 1 : 0;
		int panelWidth = screenWidth - 2 * margin;
		int inputWidth = panelWidth - 2 * inset;
		String label = width >= 16 ? prompt : "";
		List<AttributedString> inputRows = wrap(label + input, inputWidth);
		List<AttributedString> beforeCursor = wrap(label + toCursor, inputWidth);
		int cursorRow = beforeCursor.size() - 1;
		int cursorColumn = beforeCursor.getLast().columnLength();
		int visibleInput = Math.min(inputRows.size(), Math.min(MAX_INPUT_ROWS, Math.max(1, height / 3)));
		int inputStart = Math.max(0, cursorRow - visibleInput + 1);
		boolean showNotice = !copyNotice.isEmpty() && height > visibleInput;
		int separatorRows = paddingRows > 0 || showNotice ? 1 : 0;
		int composerRows = visibleInput + paddingRows + separatorRows;

		var rows = new ArrayList<AttributedString>(height);
		int availableRows = height - composerRows;
		int suggestionRows = Math.min(suggestions.size(), availableRows);
		int conversationRows = availableRows - suggestionRows;
		int activityRows = Math.min(activity.size(), conversationRows);
		int transcriptRows = conversationRows - activityRows;
		visibleTranscriptRows = Math.max(1, transcriptRows);
		scrollOffset = Math.min(scrollOffset, oldestPage());
		Set<Integer> continuedRows = new HashSet<>();
		for (HistoryRow row : historyRows(transcriptRows)) {
			if (row.continues()) {
				continuedRows.add(rows.size());
			}
			rows.add(row.text());
		}
		if (scrollOffset == 0) {
			for (AttributedString line : activity.subList(0, activityRows)) {
				rows.add(line.columnSubSequence(0, screenWidth));
			}
		}
		while (rows.size() < conversationRows) {
			rows.add(AttributedString.EMPTY);
		}
		for (AttributedString line : suggestions.subList(0, suggestionRows)) {
			rows.add(line.columnSubSequence(0, screenWidth));
		}

		int noticeRow = separatorRows > 0 ? rows.size() : -1;
		if (paddingRows > 0) {
			AttributedStyle dividerStyle = color ? AttributedStyle.DEFAULT.faint() : AttributedStyle.DEFAULT;
			rows.add(new AttributedStringBuilder().append(" ".repeat(margin)).style(dividerStyle)
					.append("─".repeat(panelWidth)).toAttributedString());
		} else if (showNotice) {
			rows.add(AttributedString.EMPTY);
		}
		String indentation = " ".repeat(margin + inset);
		for (AttributedString row : inputRows.subList(inputStart, inputStart + visibleInput)) {
			rows.add(new AttributedStringBuilder().append(indentation).append(row).toAttributedString());
		}
		if (paddingRows > 0) {
			rows.add(AttributedString.EMPTY);
		}
		return new Frame(rows, height - composerRows + separatorRows + cursorRow - inputStart,
				Math.min(screenWidth, margin + inset + cursorColumn), continuedRows, noticeRow);
	}

	private AttributedString formatCopyNotice(int width) {
		int screenWidth = Math.max(1, width - 1);
		AttributedString notice = new AttributedString((width >= 16 ? "  " : "") + copyNotice);
		if (screenWidth > 1 && notice.columnLength() > screenWidth) {
			return new AttributedStringBuilder().append(notice.columnSubSequence(0, screenWidth - 1))
					.append('…').toAttributedString();
		}
		return notice.columnSubSequence(0, screenWidth);
	}

	private static List<AttributedString> wrap(String text, int width) {
		// Add a temporary caret-width cell so a cursor at an exact wrap boundary has its own row.
		AttributedStringBuilder builder = new AttributedStringBuilder().tabs(4);
		builder.append(text).append(' ');
		List<AttributedString> rows = builder.toAttributedString().columnSplitLength(width, false, false);
		rows.set(rows.size() - 1, rows.getLast().subSequence(0, rows.getLast().length() - 1));
		return rows;
	}

	private List<HistoryRow> historyRows(int limit) {
		List<HistoryRow> visible = new ArrayList<>(limit);
		Iterator<TranscriptLine> reverse = transcript.descendingIterator();
		int skip = scrollOffset;
		while (visible.size() < limit && reverse.hasNext()) {
			List<AttributedString> rows = reverse.next().rows();
			int index = rows.size() - 1 - skip;
			skip = Math.max(0, skip - rows.size());
			for (; index >= 0 && visible.size() < limit; index--) {
				visible.add(new HistoryRow(rows.get(index), index + 1 < rows.size()));
			}
		}
		Collections.reverse(visible);
		return visible;
	}

	void close() {
		terminal.puts(Capability.exit_ca_mode);
		// Leave the recent transcript in the shell's normal scrollback when the app exits.
		for (TranscriptLine line : transcript) {
			terminal.writer().println(line.text().toAnsi(terminal));
		}
		terminal.flush();
	}

	private record TranscriptLine(AttributedString text, List<AttributedString> rows) {
	}

	private record HistoryRow(AttributedString text, boolean continues) {
	}

	record Frame(List<AttributedString> rows, int cursorRow, int cursorColumn, Set<Integer> continuedRows, int noticeRow) {
	}
}
