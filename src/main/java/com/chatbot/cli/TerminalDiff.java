package com.chatbot.cli;

import java.util.ArrayList;
import java.util.List;

import org.jline.utils.AttributedString;
import org.jline.utils.AttributedStringBuilder;
import org.jline.utils.AttributedStyle;

import com.chatbot.service.FileChange;

/** Styles the file change summary and the numbered patch for the terminal. */
final class TerminalDiff {

	private static final String INDENT = "      ";
	private static final AttributedStyle INSERTION = AttributedStyle.DEFAULT
			.backgroundRgb(0x185438).foregroundRgb(0xe3f8e9);
	private static final AttributedStyle DELETION = AttributedStyle.DEFAULT
			.backgroundRgb(0x642f34).foregroundRgb(0xffe9e5);

	private final FileChange change;
	private final boolean color;
	private List<PatchLine> patch;

	TerminalDiff(FileChange change, boolean color) {
		this.change = change;
		this.color = color;
	}

	AttributedString summary() {
		String action = switch (change.kind()) {
			case CREATED -> "Created";
			case MODIFIED -> "Edited";
			case DELETED -> "Deleted";
		};
		String path = clean(change.path()).replace("\n", "\\n").replace("\t", "\\t");
		var row = new AttributedStringBuilder().append(INDENT)
				.style(color ? AttributedStyle.BOLD : AttributedStyle.DEFAULT).append(action)
				.style(AttributedStyle.DEFAULT).append("  ").append(path);
		if (change.added() != null) {
			row.append("  ").style(color ? AttributedStyle.DEFAULT.foreground(AttributedStyle.GREEN) : AttributedStyle.DEFAULT)
					.append("+" + change.added()).style(AttributedStyle.DEFAULT).append("  ")
					.style(color ? AttributedStyle.DEFAULT.foreground(AttributedStyle.RED) : AttributedStyle.DEFAULT)
					.append("−" + change.removed());
		}
		return row.toAttributedString();
	}

	AttributedString button(boolean expanded, int width) {
		String label = expanded ? "[▾ Hide details]" : "[▸ Show details]";
		var button = new AttributedStringBuilder().append(width >= INDENT.length() + label.length() ? INDENT : "")
				.style(color ? AttributedStyle.DEFAULT.bold().foreground(AttributedStyle.CYAN) : AttributedStyle.DEFAULT)
				.append(label).toAttributedString();
		return button.columnSubSequence(0, Math.min(width, button.columnLength()));
	}

	List<PatchLine> patch() {
		if (patch != null) {
			return patch;
		}
		List<PatchLine> lines = new ArrayList<>();
		for (var hunk : change.hunks()) {
			lines.add(note("@@ -%d,%d +%d,%d @@".formatted(hunk.oldStart(), hunk.oldCount(), hunk.newStart(), hunk.newCount())));
			int oldLine = hunk.oldStart();
			int newLine = hunk.newStart();
			for (String line : hunk.lines()) {
				char marker = line.charAt(0);
				if (marker == '\\') {
					lines.add(note(line));
					continue;
				}
				String oldNumber = marker == '+' ? "" : Integer.toString(oldLine++);
				String newNumber = marker == '-' ? "" : Integer.toString(newLine++);
				AttributedStyle fill = !color ? null : switch (marker) {
					case '+' -> INSERTION;
					case '-' -> DELETION;
					default -> null;
				};
				var row = new AttributedStringBuilder().tabs(4).append(INDENT)
						.style(fill == null ? AttributedStyle.DEFAULT : fill)
						.append("%5s %5s  ".formatted(oldNumber, newNumber)).append(clean(line));
				lines.add(new PatchLine(row.toAttributedString(), fill));
			}
		}
		if (change.notice() != null) {
			lines.add(note(change.notice()));
		}
		patch = List.copyOf(lines);
		return patch;
	}

	private static PatchLine note(String text) {
		return new PatchLine(new AttributedString(INDENT + clean(text)), null);
	}

	private static String clean(String text) {
		return text.replaceAll("[\\p{Cc}&&[^\\n\\t]]", "");
	}

	record PatchLine(AttributedString text, AttributedStyle fill) {
	}
}
