package com.chatbot.cli;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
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
	private TranscriptLine pressedButton;
	private String copyNotice = "";
	private String temporaryNotice = "";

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
			appendBlock(new TranscriptLine(AttributedString.fromAnsi(lines[index]), null));
		}
		scrollOffset = Math.min(scrollOffset, oldestPage());
	}

	void appendDiff(TerminalDiff diff) {
		appendBlock(new TranscriptLine(diff.summary(), null));
		appendBlock(new TranscriptLine(null, diff));
		scrollOffset = Math.min(scrollOffset, oldestPage());
	}

	void updateTools(TerminalToolCalls tools) {
		int laterRows = 0;
		for (var reverse = transcript.descendingIterator(); reverse.hasNext();) {
			TranscriptLine line = reverse.next();
			if (line.tools == tools) {
				int before = line.rows.size();
				line.reflow(transcriptWidth);
				int delta = line.rows.size() - before;
				transcriptRowCount += delta;
				if (scrollOffset > laterRows) scrollOffset = Math.clamp(scrollOffset + delta, 0, oldestPage());
				return;
			}
			laterRows += line.rows.size();
		}
		appendBlock(new TranscriptLine(tools));
	}

	private void appendBlock(TranscriptLine line) {
		line.reflow(transcriptWidth);
		transcript.addLast(line);
		transcriptRowCount += line.rows.size();
		if (scrollOffset > 0) {
			scrollOffset += line.rows.size();
		}
		if (transcript.size() > MAX_TRANSCRIPT_LINES) {
			transcriptRowCount -= transcript.removeFirst().rows.size();
		}
	}

	private void reflowTranscript(int width) {
		if (transcriptWidth == width) {
			return;
		}
		transcriptWidth = width;
		transcriptRowCount = 0;
		for (TranscriptLine line : transcript) {
			line.reflow(width);
			transcriptRowCount += line.rows.size();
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

	void resetTranscript() {
		transcript.clear();
		transcriptRowCount = 0;
		followLatest();
		copyNotice = "";
		clearDisplay();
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
			pressedButton = buttonAt(column, row);
		}
	}

	void extendSelection(int column, int row) {
		if (selection != null) {
			selection.extend(column, row);
			pressedButton = null;
		}
	}

	String finishSelection(int column, int row) {
		if (selection == null) {
			return "";
		}
		selection.extend(column, row);
		TranscriptLine button = pressedButton;
		boolean clicked = button != null && button == buttonAt(column, row);
		if (clicked) {
			cancelSelection();
			toggleGroup(button, row);
			return "";
		}
		String text = selection.text();
		cancelSelection();
		return text;
	}

	void cancelSelection() {
		selection = null;
		pressedButton = null;
	}

	private TranscriptLine buttonAt(int column, int row) {
		TranscriptLine button = displayedFrame.buttons().get(row);
		if (button == null) {
			return null;
		}
		AttributedString label = displayedFrame.rows().get(row);
		return column >= label.toString().indexOf('[') && column < label.columnLength() ? button : null;
	}

	boolean toggleVisibleDiff() {
		if (displayedFrame == null || displayedFrame.buttons().isEmpty()) {
			return false;
		}
		return toggleVisibleGroup(false);
	}

	boolean toggleVisibleTools() {
		return toggleVisibleGroup(true);
	}

	private boolean toggleVisibleGroup(boolean tools) {
		if (displayedFrame == null) return false;
		int row = displayedFrame.buttons().entrySet().stream()
				.filter(entry -> (entry.getValue().tools != null) == tools)
				.mapToInt(Map.Entry::getKey).max().orElse(-1);
		if (row < 0) return false;
		cancelSelection();
		toggleGroup(displayedFrame.buttons().get(row), row);
		return true;
	}

	private void toggleGroup(TranscriptLine line, int row) {
		int laterRows = 0;
		for (Iterator<TranscriptLine> reverse = transcript.descendingIterator(); reverse.hasNext();) {
			TranscriptLine block = reverse.next();
			if (block == line) {
				int previousRows = line.rows.size();
				line.open = !line.open;
				line.reflow(transcriptWidth);
				transcriptRowCount += line.rows.size() - previousRows;
				// Anchor to this button even if more output arrived while the pointer was down.
				int rowsBelow = Math.max(visibleTranscriptRows - row - 1,
						Math.min(line.rows.size() - 1, visibleTranscriptRows / 2));
				scrollOffset = Math.clamp(laterRows + line.rows.size() - 1 - rowsBelow, 0, oldestPage());
				return;
			}
			laterRows += block.rows.size();
		}
	}

	void setCopyNotice(String notice) {
		copyNotice = notice;
	}

	void setTemporaryNotice(String notice) {
		temporaryNotice = notice;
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
		String notice = temporaryNotice.isEmpty() ? copyNotice : temporaryNotice;
		if (frame.noticeRow() >= 0 && !notice.isEmpty()) {
			rows = new ArrayList<>(rows);
			rows.set(frame.noticeRow(), formatNotice(notice, width));
		}
		if (!frame.fills().isEmpty()) {
			rows = new ArrayList<>(rows);
			int screenWidth = Math.max(1, width - 1);
			for (var fill : frame.fills().entrySet()) {
				AttributedString line = rows.get(fill.getKey());
				int padding = screenWidth - line.columnLength();
				if (padding > 0) {
					rows.set(fill.getKey(), new AttributedStringBuilder().append(line).style(fill.getValue())
							.append(" ".repeat(padding)).toAttributedString());
				}
			}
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
		boolean showNotice = (!temporaryNotice.isEmpty() || !copyNotice.isEmpty()) && height > visibleInput;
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
		Map<Integer, TranscriptLine> buttons = new HashMap<>();
		Map<Integer, AttributedStyle> fills = new HashMap<>();
		for (HistoryRow row : historyRows(transcriptRows)) {
			if (row.continues()) {
				continuedRows.add(rows.size());
			}
			if (row.button() != null) {
				buttons.put(rows.size(), row.button());
			}
			if (row.fill() != null) {
				fills.put(rows.size(), row.fill());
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
				Math.min(screenWidth, margin + inset + cursorColumn), continuedRows, noticeRow, buttons, fills);
	}

	private AttributedString formatNotice(String text, int width) {
		int screenWidth = Math.max(1, width - 1);
		AttributedString notice = new AttributedString((width >= 16 ? "  " : "") + text);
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
			List<HistoryRow> rows = reverse.next().rows;
			int index = rows.size() - 1 - skip;
			skip = Math.max(0, skip - rows.size());
			for (; index >= 0 && visible.size() < limit; index--) {
				visible.add(rows.get(index));
			}
		}
		Collections.reverse(visible);
		return visible;
	}

	void close() {
		terminal.puts(Capability.exit_ca_mode);
		// Leave the recent transcript in the shell's normal scrollback when the app exits.
		for (TranscriptLine line : transcript) {
			if (line.tools != null) {
				terminal.writer().println("      " + line.tools.label());
				if (line.open) line.tools.details().forEach(terminal.writer()::println);
			} else if (line.diff == null) {
				terminal.writer().println(line.text.toAnsi(terminal));
			} else if (line.open) {
				for (var detail : line.diff.patch()) {
					terminal.writer().println(detail.text().toAnsi(terminal));
				}
			}
		}
		terminal.flush();
	}

	private static final class TranscriptLine {
		private final AttributedString text;
		private final TerminalDiff diff;
		private final TerminalToolCalls tools;
		private List<HistoryRow> rows;
		private boolean open;

		TranscriptLine(AttributedString text, TerminalDiff diff) {
			this.text = text;
			this.diff = diff;
			this.tools = null;
		}

		TranscriptLine(TerminalToolCalls tools) {
			this.text = null;
			this.diff = null;
			this.tools = tools;
		}

		void reflow(int width) {
			rows = new ArrayList<>();
			if (tools != null) {
				String title = (open ? "[▾ " : "[▸ ") + tools.label() + "]";
				var button = new AttributedString((width >= title.length() + 6 ? "      " : "") + title);
				rows.add(new HistoryRow(button.columnSubSequence(0, Math.min(width, button.columnLength())), false, this, null));
				if (open) tools.details().forEach(detail -> wrapLine(new AttributedString(detail), width, null));
				return;
			}
			if (diff == null) {
				wrapLine(text, width, null);
				return;
			}
			rows.add(new HistoryRow(diff.button(open, width), false, this, null));
			if (open) {
				for (var detail : diff.patch()) {
					wrapLine(detail.text(), width, detail.fill());
				}
			}
		}

		private void wrapLine(AttributedString line, int width, AttributedStyle fill) {
			List<AttributedString> wrapped = line.columnSplitLength(width);
			for (int index = 0; index < wrapped.size(); index++) {
				rows.add(new HistoryRow(wrapped.get(index), index < wrapped.size() - 1, null, fill));
			}
		}
	}

	private record HistoryRow(AttributedString text, boolean continues, TranscriptLine button, AttributedStyle fill) {
	}

	record Frame(List<AttributedString> rows, int cursorRow, int cursorColumn, Set<Integer> continuedRows, int noticeRow,
			Map<Integer, TranscriptLine> buttons, Map<Integer, AttributedStyle> fills) {
	}
}
