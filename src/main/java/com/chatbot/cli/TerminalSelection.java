package com.chatbot.cli;

import java.util.ArrayList;

import org.jline.utils.AttributedString;
import org.jline.utils.AttributedStringBuilder;
import org.jline.utils.AttributedStyle;
import org.jline.utils.WCWidth;

/** A mouse selection over the frame that was on screen when the drag began. */
final class TerminalSelection {

	private final TerminalViewport.Frame frame;
	private final Cell anchor;
	private Cell end;

	TerminalSelection(TerminalViewport.Frame frame, int column, int row) {
		this.frame = frame;
		anchor = cell(column, row);
		end = anchor;
	}

	void extend(int column, int row) {
		end = cell(column, row);
	}

	String text() {
		if (anchor.equals(end)) {
			return "";
		}
		Cell first = first();
		Cell last = last();
		StringBuilder text = new StringBuilder();
		for (int index = first.row(); index <= last.row(); index++) {
			AttributedString row = frame.rows().get(index);
			Span span = span(row, index, first, last);
			text.append(row, span.start(), span.end());
			if (index < last.row() && !frame.continuedRows().contains(index)) {
				text.append('\n');
			}
		}
		return text.toString();
	}

	TerminalViewport.Frame highlightedFrame() {
		if (anchor.equals(end)) {
			return frame;
		}
		Cell first = first();
		Cell last = last();
		var rows = new ArrayList<>(frame.rows());
		for (int index = first.row(); index <= last.row(); index++) {
			AttributedString row = rows.get(index);
			Span span = span(row, index, first, last);
			rows.set(index, new AttributedStringBuilder()
					.append(row, 0, span.start())
					.style(AttributedStyle.INVERSE).append(row, span.start(), span.end())
					.style(AttributedStyle.DEFAULT).append(row, span.end(), row.length())
					.toAttributedString());
		}
		return new TerminalViewport.Frame(rows, frame.cursorRow(), frame.cursorColumn(), frame.continuedRows(),
				frame.noticeRow(), frame.buttons(), frame.fills());
	}

	private Cell first() {
		return anchor.compareTo(end) <= 0 ? anchor : end;
	}

	private Cell last() {
		return anchor.compareTo(end) <= 0 ? end : anchor;
	}

	private Cell cell(int column, int row) {
		return new Cell(Math.clamp(row, 0, frame.rows().size() - 1), Math.max(0, column));
	}

	private static Span span(AttributedString row, int index, Cell first, Cell last) {
		int start = index == first.row() ? offset(row, first.column(), false) : 0;
		int end = index == last.row() ? offset(row, last.column(), true) : row.length();
		return new Span(start, end);
	}

	private static int offset(AttributedString row, int target, boolean inclusive) {
		int column = 0;
		int index = 0;
		while (index < row.length()) {
			int codePoint = row.codePointAt(index);
			int width = row.isHidden(index) ? 0 : Math.max(0, WCWidth.wcwidth(codePoint));
			if (column + width > target) {
				if (!inclusive) {
					return index;
				}
				index += Character.charCount(codePoint);
				while (index < row.length() && WCWidth.wcwidth(row.codePointAt(index)) == 0) {
					index += Character.charCount(row.codePointAt(index));
				}
				return index;
			}
			column += width;
			index += Character.charCount(codePoint);
		}
		return row.length();
	}

	private record Span(int start, int end) {
	}

	private record Cell(int row, int column) implements Comparable<Cell> {
		@Override
		public int compareTo(Cell other) {
			int rows = Integer.compare(row, other.row);
			return rows == 0 ? Integer.compare(column, other.column) : rows;
		}
	}
}
