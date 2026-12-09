package com.chatbot.cli;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.function.IntSupplier;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.CommandLineRunner;
import org.springframework.stereotype.Component;

import com.chatbot.router.ModelType;
import com.chatbot.service.ChatService;
import com.chatbot.service.MemoryService;
import com.chatbot.tools.ToolText;
import com.chatbot.voice.MicrophoneRecorder;
import com.chatbot.voice.SpeechToText;
import com.chatbot.voice.TextToSpeech;

/**
 * Interactive terminal front-end for the chatbot.
 *
 * Set the NO_COLOR environment variable to disable all colours and animations
 * (useful for logs, CI, or terminals without ANSI support).
 */
@Component
public class TerminalChat implements CommandLineRunner {

	// Unified column grid:
	// Col 0-1 : outer margin (" ")
	// Col 2-5 : speaker label ("You " / "AI ")
	// Col 6 : gutter rail (❯, →, ╭, │, ╰, ✓, spinner)
	// Col 8 : primary content start
	// Col 9 : thinking block content start (aligned under "╭─ ")
	private static final String OUTER_MARGIN = "  ";
	private static final String RAIL_INDENT = "      ";
	private static final String CONTENT_INDENT = "        ";

	private static final String[] SPINNER_FRAMES = { "⠋", "⠙", "⠹", "⠸", "⠼", "⠴", "⠦", "⠧", "⠇", "⠏" };
	private static final String CLEAR_LINE = "\r\u001B[2K";

	// ANSI styles (blank when NO_COLOR is set)
	private final boolean ansi = System.getenv("NO_COLOR") == null;
	private final String reset = code("\u001B[0m");
	private final String bold = code("\u001B[1m");
	private final String dim = code("\u001B[2m");
	private final String italic = code("\u001B[3m");
	private final String red = code("\u001B[31m");
	private final String green = code("\u001B[32m");
	private final String yellow = code("\u001B[33m");
	private final String magenta = code("\u001B[35m");
	private final String cyan = code("\u001B[36m");

	private final ChatService chatService;
	private final MemoryService memoryService;
	private final ConsoleInput console;
	private final MicrophoneRecorder microphone;
	private final SpeechToText speechToText;
	private final TextToSpeech textToSpeech;
	private final IntSupplier columnsProvider;

	/** When on, every AI reply is read aloud. Toggled with /speak. */
	private boolean speakReplies;

	private final long sessionStart = System.nanoTime();
	private int messageCount;
	private volatile boolean waitingForInput;
	private volatile Turn activeTurn;

	@Value("${chatbot.cli.enabled:true}")
	private boolean cliEnabled = true;

	TerminalChat(ChatService chatService, ConsoleInput console, MicrophoneRecorder microphone,
			SpeechToText speechToText, TextToSpeech textToSpeech, boolean speakReplies) {
		this(chatService, null, console, microphone, speechToText, textToSpeech, speakReplies,
				TerminalChat::detectTerminalColumns);
	}

	TerminalChat(ChatService chatService, ConsoleInput console, MicrophoneRecorder microphone,
			SpeechToText speechToText, TextToSpeech textToSpeech, boolean speakReplies,
			IntSupplier columnsProvider) {
		this(chatService, null, console, microphone, speechToText, textToSpeech, speakReplies, columnsProvider);
	}

	@Autowired
	public TerminalChat(ChatService chatService, MemoryService memoryService, ConsoleInput console,
			MicrophoneRecorder microphone, SpeechToText speechToText, TextToSpeech textToSpeech,
			@Value("${voice.auto-speak:false}") boolean speakReplies) {
		this(chatService, memoryService, console, microphone, speechToText, textToSpeech, speakReplies,
				TerminalChat::detectTerminalColumns);
	}

	private TerminalChat(ChatService chatService, MemoryService memoryService, ConsoleInput console,
			MicrophoneRecorder microphone, SpeechToText speechToText, TextToSpeech textToSpeech,
			boolean speakReplies, IntSupplier columnsProvider) {
		this.chatService = chatService;
		this.memoryService = memoryService;
		this.console = console;
		this.microphone = microphone;
		this.speechToText = speechToText;
		this.textToSpeech = textToSpeech;
		this.speakReplies = speakReplies;
		this.columnsProvider = columnsProvider;
	}

	// ------------------------------------------------------------------
	// Main loop
	// ------------------------------------------------------------------

	@Override
	public void run(String... args) {
		if (!cliEnabled) {
			return;
		}
		printHeader();
		if (memoryService != null) {
			memoryService.setOnSaved(this::onMemorySaved);
		}

		try {
			while (true) {
				printPrompt();
				waitingForInput = true;

				if (!console.hasNextLine()) {
					waitingForInput = false;
					break; // Ctrl+D / end of input
				}

				String message = console.nextLine().trim();
				waitingForInput = false;
				if (message.isEmpty()) {
					continue;
				}

				if (isCommand(message)) {
					if (!handleCommand(message)) {
						break;
					}
					continue;
				}

				respond(message);
			}
		} finally {
			waitingForInput = false;
			if (memoryService != null) {
				memoryService.setOnSaved(null);
			}
		}

		printGoodbye();
	}

	private boolean isCommand(String message) {
		return message.startsWith("/") && message.indexOf(' ') < 0;
	}

	/** Returns false when the session should end. */
	private boolean handleCommand(String command) {
		switch (command.toLowerCase(Locale.ROOT)) {
		case "/exit":
		case "/quit":
			return false;

		case "/help":
			printHelp();
			return true;

		case "/clear":
			chatService.clearHistory();
			printSuccess("Conversation history cleared.");
			System.out.println();
			return true;

		case "/speak":
			speakReplies = !speakReplies;
			printSuccess("Voice read-aloud: " + (speakReplies ? "on" : "off"));
			System.out.println();
			return true;

		case "/listen":
			String spoken = listen();
			if (spoken != null) {
				printUserMessage(spoken);
				respond(spoken);
			}
			return true;

		case "/local":
			chatService.setForcedModel(ModelType.LOCAL);
			printSuccess("Routing mode: pinned to local model");
			System.out.println();
			return true;

		case "/fast":
			chatService.setForcedModel(ModelType.CLOUD_FAST);
			printSuccess("Routing mode: pinned to fast cloud model");
			System.out.println();
			return true;

		case "/cloud":
			chatService.setForcedModel(ModelType.CLOUD_STRONG);
			printSuccess("Routing mode: pinned to strong cloud model");
			System.out.println();
			return true;

		case "/auto":
			chatService.setForcedModel(null);
			printSuccess("Routing mode: automatic");
			System.out.println();
			return true;

		default:
			printWarning("Unknown command " + command + ". Type /help to see available commands.");
			System.out.println();
			return true;
		}
	}

	// ------------------------------------------------------------------
	// Chat turn
	// ------------------------------------------------------------------

	/**
	 * Sends one message to the chat model, streams the answer, and reads it aloud
	 * if enabled.
	 */
	private void respond(String message) {
		Turn turn = new Turn();
		activeTurn = turn;
		ToolText.setOutputListener(turn);
		try {
			ChatService.ChatResult result = chatService.chat(message, turn::onRoute, turn::onThought, turn::onToken);

			turn.finish(result.response());
			messageCount++;

			if (speakReplies) {
				speakReply(result.response());
			}

		} catch (Exception exception) {
			turn.abort();
			printError(describe(exception));
		} finally {
			activeTurn = null;
			ToolText.setOutputListener(null);
		}
	}

	private synchronized void onMemorySaved(String note) {
		Turn turn = activeTurn;
		if (turn != null) {
			turn.announce("Saved", "to memory: " + note);
			return;
		}
		String line = RAIL_INDENT + green + "● " + reset + bold + "Saved" + reset + " to memory: " + note;
		if (waitingForInput) {
			System.out.print(ansi ? CLEAR_LINE : "\n");
			System.out.println(line);
			printPrompt();
		} else {
			System.out.println(line);
			System.out.flush();
		}
	}

	Turn newTurn() {
		return new Turn();
	}

	/** Holds the display state for a single question/answer exchange. */
	final class Turn implements ToolText.OutputListener {

		private final long startedAt = System.nanoTime();
		private final BlockWriter thinking = new BlockWriter(RAIL_INDENT + dim + "│  " + reset,
				RAIL_INDENT + dim + "│  " + reset, dim + italic, thinkingWrapWidth());
		private final MarkdownWriter answer = new MarkdownWriter(new BlockWriter(
				OUTER_MARGIN + bold + magenta + "AI " + reset + dim + " ❯ " + reset, CONTENT_INDENT, "",
				answerWrapWidth()));

		private Spinner spinner = new Spinner("Routing request…").start();
		private ModelType model;
		private long thinkingStartedAt;
		private boolean thinkingShown;
		private boolean thinkingClosed;
		private boolean answerShown;

		synchronized void onRoute(ModelType routed) {
			spinner.stop();
			model = routed;
			System.out.println(RAIL_INDENT + dim + "→ " + reset + cyan + modelLabel(routed) + reset);
			spinner = new Spinner("Waiting for response…").start();
		}

		synchronized void onThought(String thought) {
			if (thought == null || thought.isEmpty()) {
				return;
			}
			if (!thinkingShown) {
				if (thought.isBlank()) {
					return; // Skip leading blank tokens before actual reasoning begins.
				}
				spinner.stop();
				thinkingShown = true;
				thinkingStartedAt = System.nanoTime();
				System.out.println(RAIL_INDENT + dim + "╭─ " + italic + "Thinking" + reset);
			}
			thinking.write(thought);
		}

		synchronized void onToken(String token) {
			if (token == null || token.isEmpty()) {
				return;
			}
			if (!answerShown) {
				if (token.isBlank()) {
					return;
				}
				spinner.stop();
				closeThinking();
				System.out.println();
				answerShown = true;
			}
			answer.write(token);
		}

		synchronized void finish(String fullResponse) {
			spinner.stop();

			// Fallback for models that return the whole answer without streaming.
			if (!answerShown && fullResponse != null && !fullResponse.isBlank()) {
				onToken(fullResponse);
			}

			closeThinking();
			answer.finish();

			String footer = RAIL_INDENT + dim + "✓ " + formatElapsed(System.nanoTime() - startedAt)
					+ (model != null ? "  ·  " + modelLabel(model) : "") + reset;
			System.out.println(footer);
			System.out.println();
		}

		synchronized void abort() {
			spinner.stop();
			closeThinking();
			answer.finish();
		}

		@Override
		public synchronized void announce(String action, String detail) {
			spinner.stop();
			if (thinkingShown && !thinkingClosed) {
				thinking.breakLine();
			}
			String suffix = (detail == null || detail.isBlank()) ? "" : " " + detail;
			System.out.println(RAIL_INDENT + green + "● " + reset + bold + action + reset + suffix);
			System.out.flush();
			if (!thinkingShown && !answerShown) {
				spinner = new Spinner("Waiting for response…").start();
			}
		}

		@Override
		public synchronized void beforePrompt() {
			spinner.stop();
			if (thinkingShown && !thinkingClosed) {
				thinking.breakLine();
			}
		}

		@Override
		public synchronized void afterPrompt() {
			if (!thinkingShown && !answerShown) {
				spinner = new Spinner("Waiting for response…").start();
			}
		}

		private void closeThinking() {
			if (thinkingShown && !thinkingClosed) {
				thinking.finish();
				System.out.println(
						RAIL_INDENT + dim + "╰─ " + formatElapsed(System.nanoTime() - thinkingStartedAt) + reset);
				thinkingClosed = true;
			}
		}
	}

	// ------------------------------------------------------------------
	// Voice
	// ------------------------------------------------------------------

	/**
	 * Records until the user presses Enter, then transcribes. Returns the spoken
	 * text, or null if nothing usable was heard.
	 */
	private String listen() {
		MicrophoneRecorder.Recording recording;
		try {
			recording = microphone.start();
		} catch (Exception exception) {
			printError("Microphone unavailable: " + describe(exception));
			return null;
		}

		System.out
				.println(RAIL_INDENT + red + "● " + reset + "Recording… press " + bold + "Enter" + reset + " to stop.");
		console.readLine("");

		Spinner spinner = new Spinner("Transcribing…").start();
		try {
			Path audio = recording.stop();
			try {
				String text = speechToText.transcribe(audio);
				spinner.stop();
				if (text == null || text.isBlank()) {
					printInfo("No speech detected.");
					System.out.println();
					return null;
				}
				return text.trim();
			} finally {
				Files.deleteIfExists(audio);
			}
		} catch (Exception exception) {
			spinner.stop();
			printError(describe(exception));
			return null;
		}
	}

	private void speakReply(String reply) {
		Spinner spinner = new Spinner("Speaking…").start();
		try {
			textToSpeech.speak(reply);
			spinner.stop();
		} catch (Exception exception) {
			spinner.stop();
			printError("Could not read the reply aloud: " + describe(exception));
		}
	}

	// ------------------------------------------------------------------
	// Screens and messages
	// ------------------------------------------------------------------

	private void printHeader() {
		int boxWidth = computeBoxWidth();
		String appName = "ModelFlow";
		String voiceBadge = "voice: " + (speakReplies ? "on" : "off");
		String styledVoice = (speakReplies ? green : dim) + voiceBadge + reset;

		System.out.println();
		System.out.println(OUTER_MARGIN + cyan + "╭" + "─".repeat(boxWidth) + "╮" + reset);
		System.out.println(boxRow(boxWidth, appName, bold + cyan + appName + reset, voiceBadge, styledVoice));
		System.out.println(boxRow(boxWidth, "Intelligent local & cloud model routing",
				dim + "Intelligent local & cloud model routing" + reset));
		System.out.println(OUTER_MARGIN + cyan + "╰" + "─".repeat(boxWidth) + "╯" + reset);
		System.out.println(
				OUTER_MARGIN + dim + "Type a message to begin  ·  /help for commands  ·  /exit to quit" + reset);
		System.out.println();
	}

	private String boxRow(int boxWidth, String plain, String styled) {
		int padding = Math.max(0, boxWidth - 2 - plain.length());
		return OUTER_MARGIN + cyan + "│" + reset + "  " + styled + " ".repeat(padding) + cyan + "│" + reset;
	}

	private String boxRow(int boxWidth, String leftPlain, String leftStyled, String rightPlain, String rightStyled) {
		int gap = Math.max(2, boxWidth - 4 - leftPlain.length() - rightPlain.length());
		return OUTER_MARGIN + cyan + "│" + reset + "  " + leftStyled + " ".repeat(gap) + rightStyled + "  " + cyan + "│"
				+ reset;
	}

	private void printHelp() {
		System.out.println();
		System.out.println(RAIL_INDENT + bold + "Commands" + reset);
		System.out.println(RAIL_INDENT + dim + "─".repeat(Math.min(54, answerWrapWidth())) + reset);
		System.out.println(commandRow("/listen", "Speak a message (press Enter to stop)"));
		System.out.println(commandRow("/speak", "Toggle voice read-aloud  [" + (speakReplies ? "on" : "off") + "]"));
		System.out.println(commandRow("/local", "Pin routing to local model"));
		System.out.println(commandRow("/fast", "Pin routing to fast cloud model"));
		System.out.println(commandRow("/cloud", "Pin routing to strong cloud model"));
		System.out.println(commandRow("/auto", "Restore automatic model routing"));
		System.out.println(commandRow("/clear", "Reset conversation history"));
		System.out.println(commandRow("/help", "Show this command list"));
		System.out.println(commandRow("/exit", "End session (or /quit)"));
		System.out.println();
	}

	private String commandRow(String command, String description) {
		return RAIL_INDENT + bold + cyan + String.format("%-10s", command) + reset + dim + description + reset;
	}

	private void printPrompt() {
		System.out.print(OUTER_MARGIN + bold + green + "You" + reset + dim + " ❯ " + reset);
		System.out.flush();
	}

	private void printUserMessage(String message) {
		BlockWriter userBlock = new BlockWriter(OUTER_MARGIN + bold + green + "You" + reset + dim + " ❯ " + reset,
				CONTENT_INDENT, "", answerWrapWidth());
		userBlock.write(message);
		userBlock.finish();
	}

	private void printGoodbye() {
		String messages = messageCount + (messageCount == 1 ? " message" : " messages");
		System.out.println();
		System.out.println(OUTER_MARGIN + dim + "─".repeat(computeBoxWidth() + 2) + reset);
		System.out.println(OUTER_MARGIN + dim + "Session ended  ·  " + messages + "  ·  "
				+ formatElapsed(System.nanoTime() - sessionStart) + reset);
		System.out.println();
	}

	private void printSuccess(String message) {
		System.out.println(RAIL_INDENT + green + "✓ " + reset + message);
	}

	private void printInfo(String message) {
		System.out.println(RAIL_INDENT + dim + "• " + message + reset);
	}

	private void printWarning(String message) {
		System.out.println(RAIL_INDENT + yellow + "! " + reset + message);
	}

	private void printError(String message) {
		System.out.println();
		System.out.println(RAIL_INDENT + red + "✗ " + message + reset);
		System.out.println();
	}

	// ------------------------------------------------------------------
	// Helpers
	// ------------------------------------------------------------------

	private int computeBoxWidth() {
		return Math.max(40, columnsProvider.getAsInt() - 6);
	}

	private int answerWrapWidth() {
		return Math.max(20, columnsProvider.getAsInt() - 10);
	}

	private int thinkingWrapWidth() {
		return Math.max(20, columnsProvider.getAsInt() - 11);
	}

	static int detectTerminalColumns() {
		return detectTerminalColumns(System.console() != null, System.getenv("COLUMNS"));
	}

	static int detectTerminalColumns(boolean hasConsole, String columnsEnv) {
		if (hasConsole) {
			Integer ttyColumns = queryTtyColumns();
			if (ttyColumns != null && ttyColumns >= 20) {
				return ttyColumns;
			}
		}
		if (columnsEnv != null && !columnsEnv.isBlank()) {
			try {
				int parsed = Integer.parseInt(columnsEnv.trim());
				if (parsed >= 20) {
					return parsed;
				}
			} catch (NumberFormatException ignored) {
				// Use default width.
			}
		}
		return 80;
	}

	private static Integer queryTtyColumns() {
		File tty = new File("/dev/tty");
		if (!tty.exists()) {
			return null;
		}
		Process process = null;
		try {
			process = new ProcessBuilder("stty", "size")
					.redirectInput(tty)
					.redirectError(ProcessBuilder.Redirect.DISCARD)
					.start();
			if (!process.waitFor(200, TimeUnit.MILLISECONDS)) {
				process.destroyForcibly();
				return null;
			}
			if (process.exitValue() != 0) {
				return null;
			}
			String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
			String[] parts = output.split("\\s+");
			if (parts.length >= 2) {
				return Integer.parseInt(parts[1]);
			}
		} catch (Exception ignored) {
			// Fall back to environment or default width.
		} finally {
			if (process != null) {
				process.destroy();
			}
		}
		return null;
	}

	private String modelLabel(ModelType model) {
		return switch (model) {
			case LOCAL -> "local model";
			case CLOUD_FAST -> "fast cloud model";
			case CLOUD_STRONG -> "cloud model";
		};
	}

	private String describe(Exception exception) {
		String message = exception.getMessage();
		return (message == null || message.isBlank()) ? exception.getClass().getSimpleName() : message;
	}

	private String formatElapsed(long nanos) {
		double seconds = nanos / 1_000_000_000.0;
		if (seconds < 60) {
			return String.format(Locale.ROOT, "%.1fs", seconds);
		}
		long total = (long) seconds;
		return String.format(Locale.ROOT, "%dm %02ds", total / 60, total % 60);
	}

	private String code(String sequence) {
		return ansi ? sequence : "";
	}

	/**
	 * Streams word-wrapped text with a consistent prefix on every line (e.g. an "AI
	 * ❯ " label or a thinking gutter). Explicit newlines preserve indentation,
	 * soft-wrapped lines snap cleanly to the gutter, and trailing blank lines are
	 * never emitted.
	 */
	private final class BlockWriter {

		private final String firstPrefix;
		private final String nextPrefix;
		private String textStyle;
		private final int maxWidth;

		private final StringBuilder word = new StringBuilder();
		private boolean started;
		private boolean closed;
		private boolean needsPrefix;
		private int pendingBreaks;
		private int pendingSpaces;
		private int col;

		BlockWriter(String firstPrefix, String nextPrefix, String textStyle, int maxWidth) {
			this.firstPrefix = firstPrefix;
			this.nextPrefix = nextPrefix;
			this.textStyle = textStyle;
			this.maxWidth = maxWidth;
		}

		void setStyle(String style) {
			if (!closed) {
				flushWord();
				this.textStyle = style;
			}
		}

		void write(String text) {
			if (text == null || text.isEmpty() || closed) {
				return;
			}

			for (int i = 0; i < text.length(); i++) {
				char c = text.charAt(i);

				if (c == '\r') {
					continue;
				}

				if (c == '\n') {
					flushWord();
					pendingSpaces = 0;
					if (started) {
						pendingBreaks++;
					}
					col = 0;
					continue;
				}

				if (c == ' ' || c == '\t') {
					int spaces = (c == '\t') ? 4 : 1;
					if (!started && word.isEmpty()) {
						continue; // Trim leading spaces before first visible character.
					}
					flushWord();
					pendingSpaces += spaces;
					continue;
				}

				word.append(c);
				if (word.length() >= maxWidth) {
					flushWord();
				}
			}

			System.out.flush();
		}

		void breakLine() {
			if (closed) {
				return;
			}
			flushWord();
			if (!started) {
				return;
			}
			if (!needsPrefix) {
				System.out.println();
				System.out.flush();
				needsPrefix = true;
			}
			col = 0;
			pendingBreaks = 0;
			pendingSpaces = 0;
		}

		void finish() {
			if (closed) {
				return;
			}
			flushWord();
			if (started && !needsPrefix) {
				System.out.println();
				System.out.flush();
			}
			closed = true;
		}

		private void flushWord() {
			if (word.isEmpty()) {
				return;
			}

			String token = word.toString();
			word.setLength(0);

			StringBuilder out = new StringBuilder();

			if (!started) {
				out.append(firstPrefix).append(textStyle);
				started = true;
				pendingBreaks = 0;
				pendingSpaces = 0;
				col = 0;
				needsPrefix = false;
			} else if (needsPrefix) {
				out.append(nextPrefix).append(textStyle);
				needsPrefix = false;
				pendingBreaks = 0;
				pendingSpaces = 0;
				col = 0;
			} else if (pendingBreaks > 0) {
				for (int b = 0; b < pendingBreaks; b++) {
					out.append('\n').append(nextPrefix);
				}
				out.append(textStyle);
				pendingBreaks = 0;
				col = 0;

				if (pendingSpaces > 0) {
					int indent = Math.min(pendingSpaces, Math.max(0, maxWidth - 10));
					out.append(" ".repeat(indent));
					col = indent;
					pendingSpaces = 0;
				}
			} else {
				int needed = pendingSpaces + token.length();
				if (col > 0 && col + needed > maxWidth) {
					out.append('\n').append(nextPrefix).append(textStyle);
					col = 0;
					pendingSpaces = 0;
				} else {
					out.append(textStyle);
					if (pendingSpaces > 0) {
						out.append(" ".repeat(pendingSpaces));
						col += pendingSpaces;
						pendingSpaces = 0;
					}
				}
			}

			int offset = 0;
			while (offset < token.length()) {
				int available = maxWidth - col;
				if (available <= 0) {
					out.append(reset).append('\n').append(nextPrefix).append(textStyle);
					col = 0;
					available = maxWidth;
				}
				int take = Math.min(available, token.length() - offset);
				out.append(token, offset, offset + take);
				col += take;
				offset += take;
			}

			out.append(reset);
			System.out.print(out);
		}
	}

	/**
	 * Streams basic Markdown (headings, bullet lists, bold, inline code, and
	 * fenced code blocks) into a {@link BlockWriter} with ANSI styling.
	 */
	private final class MarkdownWriter {

		private final BlockWriter out;
		private final StringBuilder lineStart = new StringBuilder();
		private boolean atLineStart = true;
		private boolean inHeading;
		private boolean inBold;
		private boolean inCode;
		private boolean inCodeBlock;
		private boolean skippingFenceLine;
		private boolean pendingStar;

		MarkdownWriter(BlockWriter out) {
			this.out = out;
		}

		void write(String text) {
			if (text == null || text.isEmpty()) {
				return;
			}
			for (int i = 0; i < text.length(); i++) {
				char c = text.charAt(i);
				if (c == '\r') {
					continue;
				}
				if (inCodeBlock) {
					if (skippingFenceLine) {
						if (c == '\n') {
							skippingFenceLine = false;
							atLineStart = true;
						}
						continue;
					}
					handleCodeBlockChar(c);
				} else if (atLineStart) {
					handleLineStartChar(c);
				} else if (c == '\n') {
					flushPendingStar();
					inHeading = false;
					inBold = false;
					inCode = false;
					out.setStyle("");
					out.write("\n");
					atLineStart = true;
				} else {
					processInline(c);
				}
			}
		}

		void finish() {
			if (!lineStart.isEmpty()) {
				String leftover = lineStart.toString();
				lineStart.setLength(0);
				for (int i = 0; i < leftover.length(); i++) {
					processInline(leftover.charAt(i));
				}
			}
			flushPendingStar();
			out.setStyle("");
			out.finish();
		}

		private void handleCodeBlockChar(char c) {
			if (atLineStart) {
				if (c == '`' && lineStart.length() < 3) {
					lineStart.append(c);
					return;
				}
				if (lineStart.length() == 3) {
					if (c == '\n') {
						lineStart.setLength(0);
						inCodeBlock = false;
						out.setStyle("");
						return;
					}
					return; // Skip language/trailing chars on closing fence line.
				}
				if (!lineStart.isEmpty()) {
					out.write(lineStart.toString());
					lineStart.setLength(0);
				}
				atLineStart = false;
			}
			if (c == '\n') {
				out.write("\n");
				atLineStart = true;
			} else {
				out.write(String.valueOf(c));
			}
		}

		private void handleLineStartChar(char c) {
			if (c == '\n') {
				flushLineStartAsInline();
				out.write("\n");
				inHeading = false;
				inBold = false;
				inCode = false;
				out.setStyle("");
				return;
			}
			if (lineStart.isEmpty()) {
				if (c == ' ' || c == '\t') {
					out.write(String.valueOf(c));
					return;
				}
				if (c == '#' || c == '-' || c == '*' || c == '`') {
					lineStart.append(c);
					return;
				}
				atLineStart = false;
				processInline(c);
				return;
			}

			char first = lineStart.charAt(0);
			if (first == '#') {
				if (c == '#' && lineStart.length() < 6) {
					lineStart.append(c);
					return;
				}
				if (c == ' ') {
					lineStart.setLength(0);
					inHeading = true;
					out.setStyle(bold + cyan);
					atLineStart = false;
					return;
				}
			} else if ((first == '-' || first == '*') && lineStart.length() == 1 && c == ' ') {
				lineStart.setLength(0);
				out.setStyle(cyan);
				out.write("•");
				out.setStyle("");
				out.write(" ");
				atLineStart = false;
				return;
			} else if (first == '`' && c == '`' && lineStart.length() < 3) {
				lineStart.append(c);
				if (lineStart.length() == 3) {
					lineStart.setLength(0);
					inCodeBlock = true;
					skippingFenceLine = true;
					out.setStyle(cyan);
				}
				return;
			}

			flushLineStartAsInline();
			atLineStart = false;
			processInline(c);
		}

		private void flushLineStartAsInline() {
			if (lineStart.isEmpty()) {
				return;
			}
			String buffered = lineStart.toString();
			lineStart.setLength(0);
			for (int i = 0; i < buffered.length(); i++) {
				processInline(buffered.charAt(i));
			}
		}

		private void processInline(char c) {
			if (pendingStar) {
				pendingStar = false;
				if (c == '*') {
					inBold = !inBold;
					out.setStyle(activeStyle());
					return;
				}
				out.write("*");
			}
			if (c == '*' && !inCode) {
				pendingStar = true;
				return;
			}
			if (c == '`') {
				inCode = !inCode;
				out.setStyle(activeStyle());
				return;
			}
			out.write(String.valueOf(c));
		}

		private void flushPendingStar() {
			if (pendingStar) {
				pendingStar = false;
				out.write("*");
			}
		}

		private String activeStyle() {
			if (inHeading) {
				return bold + cyan;
			}
			if (inCode) {
				return cyan;
			}
			if (inBold) {
				return bold;
			}
			return "";
		}
	}

	/**
	 * Animated "working" indicator shown while waiting for the model. Displays
	 * elapsed seconds after 2s, and falls back to a static line without ANSI.
	 */
	private final class Spinner {

		private final String label;
		private final long startedAt = System.nanoTime();
		private volatile boolean running;
		private Thread thread;

		Spinner(String label) {
			this.label = label;
		}

		Spinner start() {
			if (!ansi) {
				System.out.println(RAIL_INDENT + label);
				return this;
			}

			running = true;
			thread = new Thread(() -> {
				int frame = 0;
				while (running) {
					long elapsedSec = (System.nanoTime() - startedAt) / 1_000_000_000L;
					String timer = elapsedSec >= 2 ? "  " + elapsedSec + "s" : "";
					System.out.print(CLEAR_LINE + RAIL_INDENT + cyan + SPINNER_FRAMES[frame++ % SPINNER_FRAMES.length]
							+ reset + dim + " " + label + timer + reset);
					System.out.flush();
					try {
						Thread.sleep(80);
					} catch (InterruptedException interrupted) {
						Thread.currentThread().interrupt();
						return;
					}
				}
			}, "terminal-spinner");
			thread.setDaemon(true);
			thread.start();
			return this;
		}

		void stop() {
			if (thread == null) {
				return;
			}
			running = false;
			try {
				thread.join(300);
			} catch (InterruptedException interrupted) {
				Thread.currentThread().interrupt();
			}
			thread = null;
			System.out.print(CLEAR_LINE);
			System.out.flush();
		}
	}
}
