package com.chatbot.cli;

import java.awt.Toolkit;
import java.awt.datatransfer.StringSelection;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.text.BreakIterator;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import org.jline.keymap.KeyMap;
import org.jline.reader.Binding;
import org.jline.reader.Reference;
import org.jline.reader.impl.LineReaderImpl;
import org.jline.terminal.MouseEvent;
import org.jline.terminal.Terminal;
import org.jline.utils.AttributedString;
import org.jline.utils.AttributedStringBuilder;
import org.jline.utils.AttributedStyle;
import org.jline.utils.InfoCmp.Capability;

final class CommandLineEditor extends LineReaderImpl {

	private static final int MAX_VISIBLE_COMMANDS = 6;
	private static final Pattern INPUT_CONTROLS = Pattern.compile("[\\p{Cc}&&[^\\n\\t]]");

	private final AttributedStyle selectedStyle;
	private final TerminalViewport viewport;
	private final ClipboardWriter clipboard;
	private final ScheduledExecutorService clipboardTasks = Executors.newSingleThreadScheduledExecutor(
			Thread.ofPlatform().name("modelflow-clipboard").daemon().factory());
	private final ScheduledExecutorService displayTasks = Executors.newSingleThreadScheduledExecutor(
			Thread.ofPlatform().name("modelflow-terminal-notice").daemon().factory());
	private ScheduledFuture<?> noticeExpiry;
	private ScheduledFuture<?> temporaryNoticeExpiry;
	private long temporaryNoticeVersion;
	private String composerLabel = "You ❯ ";
	private boolean clearingInput;
	private boolean commandPrompt;
	private String previousBuffer = "";
	private List<SlashCommand> matches = List.of();
	private boolean dismissed;
	private int selected;
	private final StringBuilder outputLine = new StringBuilder();
	private String status = "";
	private String temporaryNotice = "";

	private record ApprovalOption(String action, Predicate<Boolean> decide) {}
	private final LinkedHashMap<UUID, ApprovalOption> approvals = new LinkedHashMap<>();
	private int approvalChoice = -1;

	void showApproval(UUID id, String action, Predicate<Boolean> decide) {
		lock.lock();
		try {
			approvals.put(id, new ApprovalOption(action, decide));
			if (approvals.size() == 1) presentApproval();
		} finally {
			lock.unlock();
		}
	}

	void closeApproval(UUID id) {
		lock.lock();
		try {
			boolean visible = !approvals.isEmpty() && approvals.firstEntry().getKey().equals(id);
			approvals.remove(id);
			if (visible) presentApproval();
		} finally {
			lock.unlock();
		}
	}

	private void presentApproval() {
		approvalChoice = -1;
		if (!approvals.isEmpty()) printAbove(approvals.firstEntry().getValue().action());
		redisplay(true);
	}

	CommandLineEditor(Terminal terminal, boolean color) throws IOException {
		this(terminal, color, CommandLineEditor::writeClipboard);
	}

	CommandLineEditor(Terminal terminal, boolean color, ClipboardWriter clipboard) throws IOException {
		super(terminal, "ModelFlow");
		this.clipboard = clipboard;
		option(Option.DISABLE_EVENT_EXPANSION, true);
		option(Option.HISTORY_BEEP, false);
		selectedStyle = color ? AttributedStyle.DEFAULT.bold().foreground(AttributedStyle.CYAN)
				: AttributedStyle.DEFAULT;

		KeyMap<Binding> keys = getKeyMaps().get(EMACS);
		keys.setAmbiguousTimeout(150);
		getWidgets().put("interrupt-input", () -> {
			state = State.INTERRUPT;
			return true;
		});
		keys.bind(new Reference("interrupt-input"), KeyMap.ctrl('C'));
		getWidgets().put("command-up", () -> moveSelection(-1));
		getWidgets().put("command-down", () -> moveSelection(1));
		getWidgets().put("command-complete", this::completeSelection);
		getWidgets().put("command-dismiss", this::dismissMenu);
		Reference up = new Reference("command-up");
		Reference down = new Reference("command-down");
		keys.bind(up, "\033[A", "\033OA");
		keys.bind(down, "\033[B", "\033OB");
		String terminalUp = KeyMap.key(terminal, Capability.key_up);
		String terminalDown = KeyMap.key(terminal, Capability.key_down);
		if (terminalUp != null) {
			keys.bind(up, terminalUp);
		}
		if (terminalDown != null) {
			keys.bind(down, terminalDown);
		}
		keys.bind(new Reference("command-complete"), "\t");
		keys.bind(new Reference("command-dismiss"), "\033");
		viewport = TerminalViewport.isSupported(terminal) ? new TerminalViewport(terminal, color) : null;
		if (viewport != null) {
			bindScroll(keys, "chat-page-up", Capability.key_ppage, "\033[5~", 1);
			bindScroll(keys, "chat-page-down", Capability.key_npage, "\033[6~", -1);
			getWidgets().put("chat-toggle-diff", viewport::toggleVisibleDiff);
			keys.bind(new Reference("chat-toggle-diff"), KeyMap.ctrl('X') + "d");
			getWidgets().put("chat-toggle-tools", viewport::toggleVisibleTools);
			keys.bind(new Reference("chat-toggle-tools"), KeyMap.ctrl('X') + "t");
			keys.bind(new Reference(UP_LINE_OR_HISTORY), KeyMap.ctrl('P'));
			keys.bind(new Reference(DOWN_LINE_OR_HISTORY), KeyMap.ctrl('N'));
			if (terminal.hasMouseSupport()) {
				getWidgets().put(CALLBACK_INIT, () -> terminal.trackMouse(Terminal.MouseTracking.Button));
				getWidgets().put("chat-mouse", this::handleMouse);
				keys.bind(new Reference("chat-mouse"), "\033[<", "\033[M");
			}
		}
	}

	private void bindScroll(KeyMap<Binding> keys, String name, Capability capability, String fallback, int direction) {
		getWidgets().put(name, () -> {
			viewport.scrollPage(direction);
			return true;
		});
		Reference binding = new Reference(name);
		keys.bind(binding, fallback);
		String terminalKey = KeyMap.key(getTerminal(), capability);
		if (terminalKey != null) {
			keys.bind(binding, terminalKey);
		}
	}

	private boolean handleMouse() {
		MouseEvent event = readMouseEvent();
		if (event.getType() == MouseEvent.Type.Wheel) {
			switch (event.getButton()) {
				case WheelUp -> viewport.scrollLines(3);
				case WheelDown -> viewport.scrollLines(-3);
				default -> { }
			}
		} else if (event.getButton() == MouseEvent.Button.Button1) {
			switch (event.getType()) {
				case Pressed -> viewport.startSelection(event.getX(), event.getY());
				case Dragged -> viewport.extendSelection(event.getX(), event.getY());
				case Released -> {
					String text = visibleInput(viewport.finishSelection(event.getX(), event.getY()));
					if (!text.isEmpty()) {
						clipboardTasks.execute(() -> copySelection(text));
					}
				}
				default -> { }
			}
		}
		return true;
	}

	private void copySelection(String text) {
		String notice;
		try {
			clipboard.write(text);
			BreakIterator characters = BreakIterator.getCharacterInstance(Locale.ROOT);
			characters.setText(text);
			int count = 0;
			while (characters.next() != BreakIterator.DONE) {
				count++;
			}
			notice = "Copied " + count + (count == 1 ? " character" : " characters")
					+ " · " + text.strip().replaceAll("(?U)\\s+", " ");
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return;
		} catch (IOException | RuntimeException e) {
			notice = "Couldn’t copy selection";
		}

		lock.lock();
		try {
			if (clipboardTasks.isShutdown()) {
				return;
			}
			viewport.setCopyNotice(notice);
			if (noticeExpiry != null) {
				noticeExpiry.cancel(false);
			}
			noticeExpiry = clipboardTasks.schedule(this::dismissCopyNotice, 5, TimeUnit.SECONDS);
			redisplay(true);
		} finally {
			lock.unlock();
		}
	}

	private void dismissCopyNotice() {
		lock.lock();
		try {
			if (!clipboardTasks.isShutdown()) {
				viewport.setCopyNotice("");
				redisplay(true);
			}
		} finally {
			lock.unlock();
		}
	}

	private static void writeClipboard(String text) throws IOException, InterruptedException {
		if (!System.getProperty("os.name", "").startsWith("Mac")) {
			Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new StringSelection(text), null);
			return;
		}
		ProcessBuilder command = new ProcessBuilder("/usr/bin/pbcopy")
				.redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD);
		command.environment().put("LC_ALL", "en_US.UTF-8");
		Process process = command.start();
		try {
			try (var input = process.getOutputStream()) {
				input.write(text.getBytes(StandardCharsets.UTF_8));
			}
			if (!process.waitFor(2, TimeUnit.SECONDS) || process.exitValue() != 0) {
				throw new IOException("pbcopy failed");
			}
		} finally {
			if (process.isAlive()) {
				process.destroyForcibly();
			}
		}
	}

	@FunctionalInterface
	interface ClipboardWriter {
		void write(String text) throws IOException, InterruptedException;
	}

	String readPrompt(String prompt, boolean showCommands) {
		lock.lock();
		try {
			commandPrompt = showCommands;
			composerLabel = AttributedString.stripAnsi(prompt).stripLeading();
			previousBuffer = "";
			matches = List.of();
			dismissed = false;
			selected = 0;
			setVariable(DISABLE_HISTORY, !showCommands);
		} finally {
			lock.unlock();
		}
		String input = readLine(prompt);
		if (viewport != null && showCommands && input != null && !input.isBlank()) {
			lock.lock();
			try {
				viewport.followLatest();
				printAbove("  " + composerLabel + visibleInput(input));
			} finally {
				lock.unlock();
			}
		}
		return input;
	}

	@Override
	protected void redisplay(boolean flush) {
		lock.lock();
		Supplier<AttributedString> normalPost = post;
		try {
			if (viewport != null) {
				paintViewport(normalPost);
				return;
			}
			if (normalPost == null) {
				boolean menu = hasMenu();
				String preview = outputLine.isEmpty() ? status : outputLine.toString();
				if (menu || !preview.isEmpty() || !temporaryNotice.isEmpty()) {
					post = () -> {
						AttributedStringBuilder display = new AttributedStringBuilder();
						if (!temporaryNotice.isEmpty() && getTerminal().getHeight() != 1) {
							display.append(temporaryNotice);
							if (!preview.isEmpty() || menu) display.append('\n');
						}
						if (!preview.isEmpty() && getTerminal().getHeight() != 1) {
							display.append(AttributedString.fromAnsi(preview));
							if (menu) {
								display.append('\n');
							}
						}
						if (menu) {
							display.append(renderMenu());
						}
						return display.toAttributedString();
					};
				}
			}
			super.redisplay(flush);
		} finally {
			post = normalPost;
			lock.unlock();
		}
	}

	private void paintViewport(Supplier<AttributedString> normalPost) {
		List<AttributedString> activity = new ArrayList<>();
		if (!outputLine.isEmpty()) {
			activity.add(AttributedString.fromAnsi(outputLine.toString()));
		}
		if (!status.isEmpty()) {
			activity.add(AttributedString.fromAnsi(status));
		}
		AttributedString menu = clearingInput ? null
				: normalPost != null ? normalPost.get() : hasMenu() ? renderMenu() : null;
		List<AttributedString> suggestions = menu == null ? List.of()
				: menu.columnSplitLength(Math.max(1, getTerminal().getWidth() - 1));
		boolean editing = isReading() && !clearingInput;
		String input = editing ? visibleInput(getBuffer().toString()) : "";
		String toCursor = editing ? visibleInput(getBuffer().upToCursor()) : "";
		viewport.paint(composerLabel, input, toCursor, activity, suggestions);
	}

	private static String visibleInput(String text) {
		return INPUT_CONTROLS.matcher(text).replaceAll("");
	}

	@Override
	public void printAbove(String text) {
		if (viewport == null) {
			super.printAbove(text);
			return;
		}
		lock.lock();
		try {
			viewport.append(text);
			redisplay(true);
		} finally {
			lock.unlock();
		}
	}

	boolean showDiff(TerminalDiff diff) {
		return updateTranscript(() -> viewport.appendDiff(diff));
	}

	boolean showTools(TerminalToolCalls tools, int id, String name, com.chatbot.service.ToolActivity.Status status) {
		return updateTranscript(() -> {
			tools.update(id, name, status);
			viewport.updateTools(tools);
		});
	}

	private boolean updateTranscript(Runnable update) {
		if (viewport == null) {
			return false;
		}
		lock.lock();
		try {
			if (!outputLine.isEmpty()) {
				viewport.append(outputLine.toString());
				outputLine.setLength(0);
			}
			update.run();
			redisplay(true);
			return true;
		} finally {
			lock.unlock();
		}
	}

	void closeViewport() {
		lock.lock();
		try {
			displayTasks.shutdownNow();
			clipboardTasks.shutdownNow();
			if (viewport != null) {
				viewport.close();
			}
		} finally {
			lock.unlock();
		}
	}

	void showTemporaryNotice(String text, Duration duration) {
		lock.lock();
		try {
			if (displayTasks.isShutdown()) return;
			if (temporaryNoticeExpiry != null) temporaryNoticeExpiry.cancel(false);
			long version = ++temporaryNoticeVersion;
			setTemporaryNotice(text);
			temporaryNoticeExpiry = displayTasks.schedule(() -> expireTemporaryNotice(version),
					duration.toNanos(), TimeUnit.NANOSECONDS);
		} finally {
			lock.unlock();
		}
	}

	private void expireTemporaryNotice(long version) {
		lock.lock();
		try {
			if (!displayTasks.isShutdown() && version == temporaryNoticeVersion) setTemporaryNotice("");
		} finally {
			lock.unlock();
		}
	}

	private void setTemporaryNotice(String text) {
		if (viewport != null) viewport.setTemporaryNotice(text);
		else temporaryNotice = text;
		if (viewport != null || isReading()) redisplay(true);
	}

	void resetTranscript() {
		lock.lock();
		try {
			outputLine.setLength(0);
			status = "";
			if (viewport == null) {
				super.clearScreen();
			} else {
				viewport.resetTranscript();
			}
			redisplay(true);
		} finally {
			lock.unlock();
		}
	}

	@Override
	public boolean clearScreen() {
		if (viewport == null) {
			return super.clearScreen();
		}
		viewport.clearDisplay();
		return true;
	}

	void setStatus(String text) {
		lock.lock();
		try {
			status = text;
			if (viewport != null || (isReading() && outputLine.isEmpty())) {
				redisplay(true);
			}
		} finally {
			lock.unlock();
		}
	}

	void writeOutput(String text) {
		lock.lock();
		try {
			int lineEnd = text.lastIndexOf('\n');
			if (lineEnd < 0) {
				outputLine.append(text);
				if (viewport != null || isReading()) {
					redisplay(true);
				}
			} else {
				String complete = outputLine + text.substring(0, lineEnd + 1);
				outputLine.setLength(0);
				outputLine.append(text, lineEnd + 1, text.length());
				printAbove(complete);
			}
		} finally {
			lock.unlock();
		}
	}

	@Override
	protected void doCleanup(boolean newline) {
		commandPrompt = false;
		if (viewport == null) {
			super.doCleanup(newline);
			return;
		}
		viewport.cancelSelection();
		clearingInput = true;
		try {
			super.doCleanup(false);
		} finally {
			clearingInput = false;
		}
	}

	@Override
	protected boolean acceptLine() {
		if (approvalMenu()) {
			if (approvalChoice < 0 && getBuffer().length() > 0) return super.acceptLine();
			if (approvalChoice >= 0) {
				var active = approvals.firstEntry();
				boolean approve = approvalChoice == 0;
				approvalChoice = -1;
				active.getValue().decide().test(approve);
				closeApproval(active.getKey());
			}
			return true;
		}
		if (hasMenu()) {
			SlashCommand command = insertSelection();
			if (command.takesArgument()) {
				return true;
			}
		}
		return super.acceptLine();
	}

	private boolean completeSelection() {
		if (approvalMenu()) return moveSelection(1);
		if (!hasMenu()) {
			return expandOrComplete();
		}
		insertSelection();
		return true;
	}

	private SlashCommand insertSelection() {
		SlashCommand command = matches.get(selected);
		getBuffer().clear();
		getBuffer().write(command.name());
		if (command.takesArgument()) {
			getBuffer().write(" ");
		}
		previousBuffer = getBuffer().toString();
		dismissed = true;
		return command;
	}

	private boolean moveSelection(int direction) {
		if (approvalMenu()) {
			approvalChoice = approvalChoice < 0 ? (direction > 0 ? 0 : 1) : 1 - approvalChoice;
			return true;
		}
		if (!hasMenu()) {
			if (viewport != null) {
				// Some terminals translate a wheel gesture into cursor keys in the alternate screen.
				viewport.scrollLines(-direction);
				return true;
			}
			return direction < 0 ? upLineOrHistory() : downLineOrHistory();
		}
		selected = Math.floorMod(selected + direction, matches.size());
		return true;
	}

	private boolean dismissMenu() {
		if (approvalMenu()) {
			approvalChoice = -1;
		} else if (hasMenu()) {
			dismissed = true;
		}
		return true;
	}

	private boolean approvalMenu() {
		return !approvals.isEmpty() && commandPrompt;
	}

	private boolean hasMenu() {
		if (approvalMenu()) return true;
		approvalChoice = -1;
		int height = getTerminal().getHeight();
		if (!commandPrompt || (height > 0 && height <= reservedRows() + previewRows())) {
			return false;
		}
		String buffer = getBuffer().toString();
		if (!buffer.equals(previousBuffer)) {
			previousBuffer = buffer;
			dismissed = false;
			selected = 0;
			String prefix = buffer.stripLeading().toLowerCase(Locale.ROOT);
			matches = prefix.startsWith("/")
					? SlashCommand.ALL.stream().filter(command -> command.name().startsWith(prefix)).toList()
					: List.of();
		}
		return !dismissed && !matches.isEmpty();
	}

	private int reservedRows() {
		return viewport == null ? 3 : 5;
	}

	private int previewRows() {
		if (viewport == null) {
			return (status.isEmpty() && outputLine.isEmpty() ? 0 : 1) + (temporaryNotice.isEmpty() ? 0 : 1);
		}
		return (status.isEmpty() ? 0 : 1) + (outputLine.isEmpty() ? 0 : 1);
	}

	private AttributedString renderMenu() {
		if (approvalMenu()) {
			var menu = new AttributedStringBuilder();
			for (int i = 0; i < 2; i++) {
				boolean focused = approvalChoice == i;
				appendRow(menu, (focused ? "  › " : "    ") + (i == 0 ? "Approve" : "Deny"),
						focused ? selectedStyle : AttributedStyle.DEFAULT, getTerminal().getWidth());
				menu.append('\n');
			}
			appendRow(menu, "  ↑/↓ select  ·  Enter confirm", AttributedStyle.DEFAULT, getTerminal().getWidth());
			return menu.toAttributedString();
		}
		int height = getTerminal().getHeight();
		int width = getTerminal().getWidth();
		int limit = Math.min(matches.size(), height > 0
				? Math.min(MAX_VISIBLE_COMMANDS, height - reservedRows() - previewRows()) : MAX_VISIBLE_COMMANDS);
		int start = Math.max(0, selected - limit + 1);
		AttributedStringBuilder menu = new AttributedStringBuilder();
		for (int index = start; index < start + limit; index++) {
			SlashCommand command = matches.get(index);
			String row = (index == selected ? "  › " : "    ")
					+ command.name() + " ".repeat(Math.max(1, SlashCommand.NAME_COLUMN_WIDTH - command.name().length()))
					+ command.description();
			appendRow(menu, row, index == selected ? selectedStyle : AttributedStyle.DEFAULT, width);
			menu.append('\n');
		}
		String enterAction = matches.get(selected).takesArgument() ? "add arguments" : "run";
		appendRow(menu, "  ↑/↓ select  ·  Enter " + enterAction + "  ·  Tab complete  ·  Esc close",
				AttributedStyle.DEFAULT, width);
		return menu.toAttributedString();
	}

	private static void appendRow(AttributedStringBuilder menu, String text, AttributedStyle style, int width) {
		AttributedString row = new AttributedString(text, style);
		menu.append(width > 1 ? row.columnSubSequence(0, width - 1) : row);
	}
}
