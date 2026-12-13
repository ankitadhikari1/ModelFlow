package com.chatbot.cli;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntSupplier;
import java.util.regex.Pattern;

import org.jline.reader.UserInterruptException;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.CommandLineRunner;
import org.springframework.stereotype.Component;

import com.chatbot.remote.CompanionPin;
import com.chatbot.remote.PhoneAccess;
import com.chatbot.models.ModelChoice;
import com.chatbot.models.ModelDirectory;
import com.chatbot.models.ModelSelection;
import com.chatbot.models.Provider;
import com.chatbot.router.ModelType;
import com.chatbot.service.ChatControl;
import com.chatbot.service.ChatRun;
import com.chatbot.service.ChatService;
import com.chatbot.service.FileChange;
import com.chatbot.service.MemoryService;
import com.chatbot.service.ModelUsage;
import com.chatbot.service.UsageSummary.TokenTotals;
import com.chatbot.service.SessionHistory;
import com.chatbot.service.ToolActivity;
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
	private static final Duration BROWSER_PIN_VISIBILITY = Duration.ofSeconds(30);

	private static final String[] SPINNER_FRAMES = { "⠋", "⠙", "⠹", "⠸", "⠼", "⠴", "⠦", "⠧", "⠇", "⠏" };
	private static final int[] FLOW_COLORS = { 30, 31, 32, 67, 68, 69, 105, 104, 98, 134, 99, 69, 68, 31 };
	private static final int[] LOGO_PHASES = { 0, 5, 9 };
	private static final String CLEAR_LINE = "\r\u001B[2K";
	private static final Pattern STEERING = Pattern.compile(
			"^(?:(?:actually|instead|wait|hold on|correction|change of plan|i meant|i don't want|i dont want)\\b"
			+ "|no[:,]|(?:please\\s+)?(?:make it|keep it|focus on|change the|skip the|don't|do not)\\b)"
			+ "|\\b(?:instead of|rather than)\\b|\\binstead[.!?]*$", Pattern.CASE_INSENSITIVE);
	private static final Pattern NEXT_REQUEST = Pattern.compile(
			"^(?:next|after this|when (?:you're|you are) done)\\b", Pattern.CASE_INSENSITIVE);
	private static final Pattern STOP_REQUEST = Pattern.compile(
			"^(?:please\\s+)?(?:stop(?: generation| the reply| the current task)?|cancel (?:this|the current) task)[.!]*$",
			Pattern.CASE_INSENSITIVE);
	private static final DateTimeFormatter SESSION_DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
			.withZone(ZoneId.systemDefault());

	private final boolean ansi;
	private final boolean animate;
	private final String reset;
	private final String bold;
	private final String dim;
	private final String italic;
	private final String red;
	private final String green;
	private final String yellow;
	private final String cyan;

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
	private volatile BrowserTerminalView browserTerminal;
	private CompanionPin companionPin;
	@Value("${chatbot.cli.enabled:true}")
	private boolean cliEnabled = true;
	@Value("${server.port:8765}")
	private int browserPort = 8765;
	private PhoneAccess phoneAccess;
	private org.springframework.context.ApplicationContext applicationContext;

	@Autowired(required = false)
	void setApplicationContext(org.springframework.context.ApplicationContext applicationContext) {
		this.applicationContext = applicationContext;
	}

	@Autowired(required = false)
	void setPhoneAccess(PhoneAccess phoneAccess) {
		this.phoneAccess = phoneAccess;
	}

	@Autowired(required = false)
	void setCompanionPin(CompanionPin companionPin) {
		this.companionPin = companionPin;
	}

	private ModelSelection modelSelection;
	private ModelDirectory modelDirectory;
	/** Numbered rows from the last /models listing, so /model fast 3 can refer to them. */
	private List<ModelChoice> listedModels = List.of();

	@Autowired(required = false)
	void setModels(ModelSelection modelSelection, ModelDirectory modelDirectory) {
		this.modelSelection = modelSelection;
		this.modelDirectory = modelDirectory;
	}

	TerminalChat(ChatService chatService, ConsoleInput console, MicrophoneRecorder microphone,
			SpeechToText speechToText, TextToSpeech textToSpeech, boolean speakReplies) {
		this(chatService, console, microphone, speechToText, textToSpeech, speakReplies, false);
	}

	TerminalChat(ChatService chatService, ConsoleInput console, MicrophoneRecorder microphone,
			SpeechToText speechToText, TextToSpeech textToSpeech, boolean speakReplies, boolean ansi) {
		this(chatService, null, console, microphone, speechToText, textToSpeech, speakReplies,
				() -> 80, ansi, false);
	}

	TerminalChat(ChatService chatService, ConsoleInput console, MicrophoneRecorder microphone,
			SpeechToText speechToText, TextToSpeech textToSpeech, boolean speakReplies,
			IntSupplier columnsProvider) {
		this(chatService, null, console, microphone, speechToText, textToSpeech, speakReplies,
				columnsProvider, false, false);
	}

	@Autowired
	public TerminalChat(ChatService chatService, MemoryService memoryService, ConsoleInput console,
			MicrophoneRecorder microphone, SpeechToText speechToText, TextToSpeech textToSpeech,
			@Value("${voice.auto-speak:false}") boolean speakReplies) {
		this(chatService, memoryService, console, microphone, speechToText, textToSpeech, speakReplies,
				TerminalChat::detectTerminalColumns,
				System.getenv("NO_COLOR") == null && !"dumb".equals(System.getenv("TERM")), System.console() != null);
	}

	private TerminalChat(ChatService chatService, MemoryService memoryService, ConsoleInput console,
			MicrophoneRecorder microphone, SpeechToText speechToText, TextToSpeech textToSpeech,
			boolean speakReplies, IntSupplier columnsProvider, boolean ansi, boolean interactive) {
		this.ansi = ansi;
		this.animate = ansi && interactive;
		this.reset = code("\u001B[0m");
		this.bold = code("\u001B[1m");
		this.dim = code("\u001B[2m");
		this.italic = code("\u001B[3m");
		this.red = code("\u001B[31m");
		this.green = code("\u001B[32m");
		this.yellow = code("\u001B[33m");

		this.cyan = code("\u001B[36m");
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
		boolean interactive = console.openInteractive();
		printHeader(interactive);
		if (interactive && companionPin != null) {
			companionPin.availableCode().ifPresent(this::showBrowserPin);
		}
		if (interactive && chatService != null) {
			browserTerminal = new BrowserTerminalView();
			chatService.setBrowserView(browserTerminal);
		}
		if (memoryService != null) {
			memoryService.setOnSaved(this::onMemorySaved);
		}

		try {
			if (interactive) {
				runInteractive();
			} else {
				runSequential();
			}
		} finally {
			waitingForInput = false;
			if (browserTerminal != null) {
				chatService.setBrowserView(null);
				browserTerminal.close();
				browserTerminal = null;
			}
			if (memoryService != null) {
				memoryService.setOnSaved(null);
			}
			console.closeInteractive();
		}

		printGoodbye();
		// With the browser companion on, its web server would keep the app running after /exit. Ending the
		// terminal session ends ModelFlow (which also stops phone sharing).
		if (applicationContext != null && companionPin != null) {
			Thread.ofPlatform().name("modelflow-exit").start(() -> System.exit(
					org.springframework.boot.SpringApplication.exit(applicationContext, () -> 0)));
		}
	}

	private void runSequential() {
		String line;
		while ((line = readChatInput()) != null) {
			Input input = parseInput(line.strip());
			if (input != null && !execute(input, input.control())) {
				return;
			}
		}
	}

	private void runInteractive() {
		try (InteractiveSession session = new InteractiveSession()) {
			while (true) {
				String line;
				try {
					line = readChatInput();
				} catch (UserInterruptException exception) {
					session.stop();
					continue;
				}
				if (line == null) {
					return;
				}
				String text = line.strip();
				if (text.isEmpty() || console.answerApproval(text) || session.handleWhileRunning(text)) {
					continue;
				}
				Input input = parseInput(text);
				if (input == null) {
					continue;
				}
				if ("/exit".equals(input.command()) || "/quit".equals(input.command())) {
					return;
				}
				if (SlashCommand.BROWSER_CONNECT.equals(input.command())) {
					browserConnect(input.text());
				} else if ("/listen".equals(input.command())) {
					if (session.busy()) {
						notice("Voice recording is available when the current work and queue are idle.");
					} else {
						String spoken = listen();
						if (spoken != null) {
							printUserMessage(spoken);
							session.enqueue(new Input(null, spoken));
						}
					}
				} else {
					session.enqueue(input);
				}
			}
		}
	}

	private String readChatInput() {
		waitingForInput = true;
		try {
			return console.readChatLine(prompt());
		} finally {
			waitingForInput = false;
		}
	}

	private Input parseInput(String text) {
		if (text.isEmpty()) {
			return null;
		}
		if (text.startsWith("/")) {
			SlashCommand.Invocation command = SlashCommand.parse(text);
			if (command.argument().isEmpty() || command.known()) {
				String error = command.argumentError();
				if (error != null) {
					printWarning(error);
					console.println();
					return null;
				}
				return new Input(command.name(), command.argument());
			}
		}
		return new Input(null, text);
	}

	private boolean execute(Input input, ChatControl control) {
		if (input.generatesImage()) {
			printInfo("Generating image…");
			try {
				var result = chatService.generateImage(input.sessionId(), input.text(), control);
				printSuccess(result.response());
				if (result.historyWarning() != null) {
					printWarning(result.historyWarning());
				}
				messageCount++;
			} catch (Exception exception) {
				reportFailure(control, exception);
			}
			console.println();
			return true;
		}
		if (input.generatesReply()) {
			respond(input.sessionId(), input.text(), "/team".equals(input.command()), control);
			return true;
		}
		if (input.managesPrivacy()) {
			try {
				if ("/privacy".equals(input.command())) {
					chatService.excludeLatestTurn(input.sessionId());
					printSuccess("Latest exchange excluded from future session context.");
				} else {
					boolean enabled = "/private".equals(input.command());
					chatService.setPrivateMode(input.sessionId(), enabled);
				printSuccess(SlashCommand.privacyModeMessage(enabled));
				}
			} catch (IOException | IllegalArgumentException | IllegalStateException exception) {
				printWarning(exception.getMessage());
			}
			console.println();
			return true;
		}
		return handleCommand(input.command(), input.text());
	}

	private void notice(String message) {
		if (!console.printAbove(RAIL_INDENT + flowColor(1) + "• " + reset + message)) {
			printInfo(message);
		}
	}

	private record Input(String command, String text, ModelType preferredModel, UUID sessionId) {
		Input(String command, String text) {
			this(command, text, null, null);
		}

		boolean generatesReply() {
			return command == null || (("/team".equals(command) || "/privacy".equals(command)) && !text.isBlank());
		}

		boolean generatesImage() {
			return "/image".equals(command) && !text.isBlank();
		}

		boolean managesPrivacy() {
			return "/private".equals(command) || "/public".equals(command) || "/privacy".equals(command);
		}

		ChatControl control() {
			return new ChatControl(preferredModel, "/privacy".equals(command));
		}

		boolean selectsSession() {
			return "/new".equals(command) || "/clear".equals(command) || "/resume".equals(command) || deletesSession();
		}

		boolean deletesSession() {
			return "/delete".equals(command);
		}
	}

	private record RunningTask(Input input, ChatControl control) {
	}

	/** Owns the task queue while the terminal thread reads and edits user input. */
	private final class InteractiveSession implements AutoCloseable {

		private final Deque<Input> pending = new ArrayDeque<>();
		private final Thread worker = Thread.ofVirtual().name("modelflow-tasks").start(this::work);
		private RunningTask active;
		private boolean closed;

		synchronized boolean busy() {
			return active != null || !pending.isEmpty();
		}

		synchronized void enqueue(Input input) {
			boolean queued = busy();
			if ((input.generatesReply() || input.generatesImage() || input.managesPrivacy()) && chatService != null
					&& (active == null || !active.input().selectsSession())
					&& pending.stream().noneMatch(Input::selectsSession)) {
				input = new Input(input.command(), input.text(), input.preferredModel(), chatService.retainActiveSession());
			}
			pending.addLast(input);
			if (queued) {
				notice("Queued " + pending.size() + (pending.size() == 1 ? " request." : " requests."));
			}
			notifyAll();
		}

		synchronized boolean handleWhileRunning(String text) {
			if (text.equalsIgnoreCase("show queue")) {
				notice(pending.isEmpty() ? "The queue is empty." : "Queued requests:");
				for (Input input : pending) {
					String preview = input.text().lines().findFirst().orElse("");
					if (preview.length() > 80) {
						preview = preview.substring(0, 77) + "…";
					}
					notice(input.command() == null ? preview : input.command() + " " + preview);
				}
				return true;
			}
			if (text.equalsIgnoreCase("clear queue")) {
				pending.clear();
				notice("Cleared the queue.");
				return true;
			}
			if (STOP_REQUEST.matcher(text).matches()) {
				stop();
				return true;
			}
			if (active == null || !active.input().generatesReply() || text.startsWith("/")
					|| NEXT_REQUEST.matcher(text).find() || !STEERING.matcher(text).find() || !active.control().cancel()) {
				return false;
			}

			Input original = active.input();
			ModelType model = active.control().selectedModel();
			if (active.control().actionStarted()) {
				pending.addFirst(new Input(original.command(), text, model, original.sessionId()));
				notice("Redirecting with your new instruction. The previous task may have already run a tool.");
			} else {
				pending.addFirst(new Input(original.command(), original.text() + "\n\nUpdated direction:\n" + text,
						model, original.sessionId()));
				notice("Redirecting the current task.");
			}
			return true;
		}

		synchronized void stop() {
			if (active != null && active.input().deletesSession()) {
				worker.interrupt();
				return;
			}
			if (chatService != null && chatService.cancelActiveBrowserRun()) {
				notice("Stopping the browser request.");
				return;
			}
			if (active != null && (active.input().generatesReply() || active.input().generatesImage())
					&& active.control().cancel()) {
				notice("Stopping the current task.");
			}
		}

		private void work() {
			try {
				while (true) {
					RunningTask next;
					synchronized (this) {
						while (pending.isEmpty() && !closed) {
							wait();
						}
						if (closed) {
							return;
						}
						Input input = pending.removeFirst();
						next = new RunningTask(input, input.control());
						active = next;
					}
					try {
						execute(next.input(), next.control());
					} catch (RuntimeException exception) {
						printError(describe(exception));
					} finally {
						Thread.interrupted();
						synchronized (this) {
							active = null;
						}
					}
				}
			} catch (InterruptedException exception) {
				Thread.currentThread().interrupt();
			}
		}

		@Override
		public void close() {
			synchronized (this) {
				closed = true;
				pending.clear();
				if (active != null) {
					active.control().cancel();
					if (active.input().deletesSession()) worker.interrupt();
				}
				notifyAll();
			}
			try {
				worker.join();
			} catch (InterruptedException exception) {
				Thread.currentThread().interrupt();
			}
		}
	}

	/** Returns false when the session should end. */
	private boolean handleCommand(String command, String argument) {
		switch (command.toLowerCase(Locale.ROOT)) {
		case "/exit":
		case "/quit":
			return false;

		case "/image":
			printWarning("Use /image <prompt>.");
			console.println();
			return true;

		case "/help":
			printHelp();
			return true;

		case SlashCommand.BROWSER_CONNECT:
			browserConnect(argument);
			return true;

		case "/clear":
		case "/new":
			chatService.clearHistory();
			hideBrowserReply();
			if (console.hasLineEditor()) {
				console.resetTranscript();
				printHeader(true);
			}
			printSuccess("Started a new conversation.");
			console.println();
			return true;

		case "/usage":
			if (argument.isBlank()) {
				printSessionUsage();
			} else if (argument.equalsIgnoreCase("all")) {
				printArchivedUsage();
			} else {
				printWarning("Use /usage or /usage all.");
				console.println();
			}
			return true;

		case "/diff":
			printLatestDiff();
			return true;

		case "/history":
			printSessions();
			return true;

		case "/resume":
			resumeSession(argument);
			return true;

		case "/delete":
			deleteSession(argument);
			return true;

		case "/team":
			if (argument.isBlank()) {
				printWarning("Use /team <task>.");
				console.println();
			}
			return true;

		case "/speak":
			speakReplies = !speakReplies;
			printSuccess("Voice read-aloud: " + (speakReplies ? "on" : "off"));
			console.println();
			return true;

		case "/listen":
			String spoken = listen();
			if (spoken != null) {
				printUserMessage(spoken);
				respond(null, spoken, false, new ChatControl());
			}
			return true;

		case "/models":
			listModels(argument);
			return true;

		case "/phone":
			phone(argument);
			return true;

		case "/model":
			changeModel(argument);
			return true;

		case "/local", "/fast", "/cloud", "/auto":
			SlashCommand.Invocation route = new SlashCommand.Invocation(command, argument);
			chatService.setForcedModel(route.routingOverride());
			printSuccess(route.routingMessage());
			console.println();
			return true;

		default:
			printWarning("Unknown command " + command + ". Type /help to see available commands.");
			console.println();
			return true;
		}
	}

	private void printSessions() {
		try {
			List<SessionHistory.Summary> sessions = chatService.listSessions();
			if (sessions.isEmpty()) {
				printInfo("No saved sessions yet.");
			}
			for (SessionHistory.Summary session : sessions) {
				String preview = session.firstMessage().replaceAll("[\\p{Cc}\\p{Z}]+", " ").strip();
				if (preview.isEmpty()) {
					preview = "New chat";
				}
				if (preview.codePointCount(0, preview.length()) > 48) {
					preview = preview.substring(0, preview.offsetByCodePoints(0, 48)) + "…";
				}
				printInfo(session.id() + "  " + SESSION_DATE.format(session.updatedAt()) + "  " + preview);
			}
			console.println();
		} catch (IOException exception) {
			printError("Could not list saved sessions. " + exception.getMessage());
		}
	}

	private void resumeSession(String id) {
		if (id.isBlank()) {
			printWarning("Use /resume <id>. Run /history to see session IDs.");
			console.println();
			return;
		}
		try {
			List<SessionHistory.Turn> turns = chatService.resumeSession(id.strip());
			hideBrowserReply();
			printSuccess("Resumed session " + id.strip() + ".");
			console.println();
			printTurns(turns);
		} catch (IllegalArgumentException exception) {
			printError(exception.getMessage());
		} catch (IOException exception) {
			printError("Could not open that session. " + exception.getMessage());
		}
	}

	private void deleteSession(String argument) {
		try {
			UUID id = argument.isBlank() ? chatService.activeSessionId() : chatService.resolveSessionId(argument);
			if (console.readApproval("Permanently delete saved chat " + id + "?")) {
				boolean active = chatService.deleteSession(id);
				if (!active || browserTerminal == null) {
					printSuccess(active ? "Chat deleted. Started a new conversation." : "Chat deleted.");
				}
			} else {
				printInfo("Chat deletion cancelled.");
			}
		} catch (IOException | IllegalArgumentException | IllegalStateException exception) {
			printError("Could not delete the chat. " + exception.getMessage());
		}
		console.println();
	}

	private void printTurns(List<SessionHistory.Turn> turns) {
		for (SessionHistory.Turn turn : turns) {
			printUserMessage(transcriptText(turn.user()));
			printBrowserAnswer(turn.assistant());
			printFileChanges(turn.fileChanges(), false);
			if (turn.image() == null) {
				printRequestUsage(turn.usage());
			}
			console.println();
		}
	}

	private void printLatestDiff() {
		List<FileChange> files = chatService.sessionRuns(chatService.activeSessionId()).reversed().stream()
				.map(ChatRun.Snapshot::fileChanges).filter(changes -> !changes.isEmpty()).findFirst()
				.orElseGet(() -> chatService.sessionTurns().reversed().stream().map(SessionHistory.Turn::fileChanges)
						.filter(changes -> !changes.isEmpty()).findFirst().orElse(List.of()));
		if (files.isEmpty()) {
			printInfo("No file changes in this chat.");
		} else {
			printFileChanges(files, true);
		}
		console.println();
	}

	private void printFileChanges(List<FileChange> files, boolean expanded) {
		for (FileChange file : files) {
			printFileChange(file, expanded);
		}
	}

	private void printFileChange(FileChange file, boolean expanded) {
		TerminalDiff diff = new TerminalDiff(file, ansi);
		if (!expanded && console.showDiff(diff)) {
			return;
		}
		console.println(diff.summary().toAnsi());
		if (expanded) {
			diff.patch().forEach(line -> console.println(line.text().toAnsi()));
		}
	}

	private void printBrowserAnswer(String text) {
		MarkdownWriter answer = newAnswerWriter();
		answer.write(transcriptText(text));
		answer.finish();
	}

	private void printSessionUsage() {
		List<SessionHistory.Turn> turns = chatService.sessionTurns();
		if (turns.isEmpty()) {
			printInfo("No requests in this session yet.");
			console.println();
			return;
		}

		List<ModelUsage> usage = turns.stream().flatMap(turn -> turn.usage().stream()).toList();
		long olderRequests = turns.stream().filter(turn -> turn.usage().isEmpty()).count();
		printUsageSummary("Session usage", "", turns.size(), olderRequests, 0, usage);
	}

	private void printArchivedUsage() {
		try {
			SessionHistory.ArchivedUsage archive = chatService.archivedUsage();
			if (archive.sessions() == 0 && archive.unreadableSessions() == 0) {
				printInfo("No saved sessions yet.");
				console.println();
				return;
			}
			String sessions = archive.sessions() + (archive.sessions() == 1 ? " session" : " sessions");
			printUsageSummary("Overall usage", "  ·  " + sessions, archive.requests(),
					archive.requestsWithoutUsage(), archive.unreadableSessions(), archive.usage());
		} catch (IOException exception) {
			printError("Could not read saved usage. " + exception.getMessage());
		}
	}

	private void printUsageSummary(String title, String detail, long requests, long requestsWithoutUsage,
			int unreadableSessions, List<ModelUsage> usage) {
		console.println(RAIL_INDENT + bold + title + reset + detail + "  ·  "
				+ requests + (requests == 1 ? " request" : " requests"));
		boolean incomplete = requestsWithoutUsage > 0 || unreadableSessions > 0;
		printInfo((incomplete ? "Recorded total" : "Total") + "  ·  " + formatUsage(usage));
		usageByModel(usage).forEach((model, counts) -> printInfo(model + "  ·  " + formatUsage(counts)));
		if (requestsWithoutUsage > 0) {
			printInfo(requestsWithoutUsage + (requestsWithoutUsage == 1 ? " request has" : " requests have")
					+ " no recorded usage.");
		}
		if (unreadableSessions > 0) {
			printWarning(unreadableSessions + (unreadableSessions == 1 ? " saved session could" : " saved sessions could")
					+ " not be read.");
		}
		console.println();
	}

	private void printRequestUsage(List<ModelUsage> usage) {
		Map<String, List<ModelUsage>> byModel = usageByModel(usage);
		String label = byModel.size() == 1 ? "Request usage  ·  " + byModel.keySet().iterator().next() : "Request usage";
		printInfo(label + "  ·  " + formatUsage(usage));
		if (byModel.size() > 1) {
			byModel.forEach((model, counts) -> printInfo(model + "  ·  " + formatUsage(counts)));
		}
	}

	private Map<String, List<ModelUsage>> usageByModel(List<ModelUsage> usage) {
		Map<String, List<ModelUsage>> byModel = new TreeMap<>();
		for (ModelUsage stream : usage) {
			byModel.computeIfAbsent(usageModelLabel(stream), key -> new ArrayList<>()).add(stream);
		}
		return byModel;
	}

	private String usageModelLabel(ModelUsage usage) {
		String model = transcriptText(usage.model()).replace('\n', ' ').replace('\t', ' ').strip();
		return model.isEmpty() ? modelLabel(usage.tier()) : model;
	}

	private static String formatUsage(List<ModelUsage> streams) {
		TokenTotals totals = TokenTotals.from(streams);
		if (!totals.hasCounts()) {
			return "token counts unavailable";
		}
		return String.format(Locale.ROOT, "%,d in / %,d out / %,d tokens%s",
				totals.inputTokens(), totals.outputTokens(), totals.totalTokens(), totals.partial() ? " (partial)" : "");
	}

	private static String transcriptText(String text) {
		return text.replaceAll("[\\p{Cc}&&[^\\n\\t]]", "");
	}

	// ------------------------------------------------------------------
	// Chat turn
	// ------------------------------------------------------------------

	/**
	 * Sends one message to the chat model, streams the answer, and reads it aloud
	 * if enabled.
	 */
	private void respond(UUID sessionId, String message, boolean useSubagents, ChatControl control) {
		AtomicReference<Turn> rendering = new AtomicReference<>();
		control.onToolActivity(activity -> rendering.get().onToolActivity(activity));
		control.onApprovalStatus(waiting -> rendering.get().onApprovalStatus(waiting));
		control.onFileChange(change -> {
			Turn turn = rendering.get();
			return turn != null && turn.onFileChange(change);
		});
		UUID chatId = sessionId == null ? chatService.retainActiveSession() : sessionId;
		control.onRunStarted(run -> {
			BrowserTerminalView browser = browserTerminal;
			if (browser == null) {
				activeTurn = new Turn();
			} else {
				browser.startTerminalTurn(chatId);
			}
			rendering.set(activeTurn);
		});
		try {
			ChatService.ChatResult result = chatService.chat(chatId, message, model -> rendering.get().onRoute(model),
					thought -> rendering.get().onThought(thought), token -> rendering.get().onToken(token),
					useSubagents ? progress -> rendering.get().announce("Team", progress) : null, control);

			Turn turn = rendering.get();
			turn.finish(result.response(), result.usage(), result.historyWarning());
			messageCount++;

			if (speakReplies && !turn.detached) {
				speakReply(result.response());
			}

		} catch (Exception exception) {
			Turn turn = rendering.get();
			if (turn != null) {
				turn.abort();
			}
			BrowserTerminalView browser = browserTerminal;
			if (browser != null) {
				browser.reportFailure(chatId, control, exception);
			} else {
				reportFailure(control, exception);
			}
		} finally {
			activeTurn = null;
		}
	}

	private void reportFailure(ChatControl control, Exception exception) {
		if (control.isCancelled()) {
			notice("Generation stopped.");
		} else {
			printError("Request failed. " + transcriptText(describe(exception)));
		}
	}

	private void hideBrowserReply() {
		BrowserTerminalView browser = browserTerminal;
		if (browser != null) {
			browser.hideReply();
		}
	}

	private final class BrowserTerminalView implements ChatService.BrowserView {

		private boolean open = true;
		private BrowserTerminalReply visible;

		@Override
		public synchronized void sessionSelected(UUID id, List<SessionHistory.Turn> turns) {
			showSession(id, turns, turns.isEmpty() ? "New chat selected from the browser."
					: "Browser opened session " + id.toString().substring(0, 8) + ".");
		}

		@Override
		public synchronized void sessionDeleted(UUID replacement) {
			showSession(replacement, List.of(), "Chat deleted. Started a new conversation.");
		}

		private void showSession(UUID id, List<SessionHistory.Turn> turns, String message) {
			if (!open || !chatService.activeSessionId().equals(id)) {
				return;
			}
			hideReply();
			Turn previous = activeTurn;
			if (previous != null) {
				previous.detach();
			}
			console.resetTranscript();
			printHeader(true);
			notice(message);
			printTurns(turns);
		}

		@Override
		public synchronized ChatService.BrowserReply replyStarted(UUID id, String message) {
			if (!open || !chatService.activeSessionId().equals(id)) {
				return null;
			}
			notice("Message from the browser");
			printUserMessage(transcriptText(message));
			var reply = new BrowserTerminalReply(id);
			reply.attach();
			return reply;
		}

		synchronized void hideReply() {
			if (visible != null) {
				visible.turn.abort();
				visible.turn = null;
				visible = null;
			}
		}

		synchronized void startTerminalTurn(UUID id) {
			Turn turn = new Turn();
			if (open && chatService.activeSessionId().equals(id)) {
				hideReply();
			} else {
				turn.detach();
			}
			// Register under the same lock used when switching the displayed chat.
			activeTurn = turn;
		}

		synchronized void reportFailure(UUID id, ChatControl control, Exception exception) {
			if (open && chatService.activeSessionId().equals(id)) {
				TerminalChat.this.reportFailure(control, exception);
			}
		}

		synchronized void close() {
			open = false;
			hideReply();
		}

		private final class BrowserTerminalReply implements ChatService.BrowserReply {
			private final UUID id;
			private Turn turn;

			BrowserTerminalReply(UUID id) {
				this.id = id;
			}

			private void attach() {
				Turn terminalTurn = activeTurn;
				if (turn == null && (terminalTurn == null || terminalTurn.detached) && visible == null) {
					turn = new Turn();
					visible = this;
				}
			}

			@Override
			public void onRoute(ModelType model) {
				synchronized (BrowserTerminalView.this) {
					if (!open || !chatService.activeSessionId().equals(id)) {
						return;
					}
					attach();
					if (turn != null) {
						turn.onRoute(model);
					}
				}
			}

			@Override
			public void onToken(String text) {
				synchronized (BrowserTerminalView.this) {
					if (turn != null) {
						turn.onToken(transcriptText(text));
					}
				}
			}

			@Override
			public void onThinking(String text) {
				synchronized (BrowserTerminalView.this) {
					if (turn != null) {
						turn.onThought(text);
					}
				}
			}

			@Override
			public void onToolActivity(ToolActivity activity) {
				synchronized (BrowserTerminalView.this) {
					if (turn != null) {
						turn.onToolActivity(activity);
					}
				}
			}

			@Override
			public void onApprovalStatus(boolean waiting) {
				synchronized (BrowserTerminalView.this) {
					if (turn != null) {
						turn.onApprovalStatus(waiting);
					}
				}
			}

			@Override
			public boolean onFileChange(FileChange change) {
				synchronized (BrowserTerminalView.this) {
					return turn != null && turn.onFileChange(change);
				}
			}

			@Override
			public void finished(ChatService.ChatResult result) {
				synchronized (BrowserTerminalView.this) {
					if (turn != null) {
						turn.finish(transcriptText(result.response()), result.usage());
						turn = null;
						visible = null;
					} else if (open && chatService.activeSessionId().equals(id)) {
						notice("Browser reply completed.");
						printBrowserAnswer(result.response());
						printFileChanges(result.fileChanges(), false);
					}
					if (open && chatService.activeSessionId().equals(id) && result.historyWarning() != null) {
						printWarning(result.historyWarning());
					}
				}
			}

			@Override
			public void aborted(boolean cancelled, String detail) {
				synchronized (BrowserTerminalView.this) {
					if (turn != null) {
						hideReply();
					}
					if (open && chatService.activeSessionId().equals(id)) {
						if (cancelled) {
							notice("Browser request stopped.");
						} else {
							printError(detail == null ? "Browser request failed."
									: "Browser request failed. " + transcriptText(detail));
						}
					}
				}
			}
		}
	}

	private synchronized void onMemorySaved(String note) {
		Turn turn = activeTurn;
		if (turn != null) {
			turn.announce("Saved", "to memory: " + note);
			return;
		}
		String line = RAIL_INDENT + green + "● " + reset + bold + "Saved" + reset + " to memory: " + note;
		if (waitingForInput && console.printAbove(line)) {
			return;
		}
		if (waitingForInput) {
			console.print(ansi ? CLEAR_LINE : "\n");
			console.println(line);
			console.print(prompt());
			console.flush();
		} else {
			console.println(line);
			console.flush();
		}
	}

	Turn newTurn() {
		return new Turn();
	}

	/** Holds the display state for a single question/answer exchange. */
	final class Turn implements ToolText.OutputListener {

		private final long startedAt = System.nanoTime();
		private final Map<Integer, String> pendingTools = new LinkedHashMap<>();
		private final TerminalToolCalls toolCalls = new TerminalToolCalls();
		private int plainToolCount;
		private BlockWriter thinking;
		private MarkdownWriter answer;

		private Spinner spinner = new Spinner("Routing request…").start();
		private ModelType model;
		private long thinkingStartedAt;
		private volatile boolean detached;
		private boolean answerShown;
		private boolean waitingForApproval;

		synchronized void onRoute(ModelType routed) {
			if (detached) {
				return;
			}
			spinner.stop();
			model = routed;
			console.println(RAIL_INDENT + dim + "→ " + reset + cyan + modelLabel(routed) + reset);
			spinner = new Spinner("Waiting for model…").start();
		}

		synchronized void onThought(String thought) {
			if (detached || thought == null || thought.isEmpty()) {
				return;
			}
			thought = transcriptText(thought);
			if (thinking == null) {
				if (thought.isBlank()) {
					return; // Skip leading blank tokens before actual reasoning begins.
				}
				closeAnswerBlock();
				thinkingStartedAt = System.nanoTime();
				console.println(RAIL_INDENT + dim + "╭─ " + reset + italic + flow("Thinking", 0));
				thinking = new BlockWriter(RAIL_INDENT + dim + "│  " + reset,
						RAIL_INDENT + dim + "│  " + reset, italic, thinkingWrapWidth(), ansi);
			}
			thinking.write(thought);
		}

		synchronized void onToken(String token) {
			if (detached || token == null || token.isEmpty()) {
				return;
			}
			token = transcriptText(token);
			if (answer == null) {
				if (token.isBlank()) {
					return;
				}
				spinner.stop();
				closeThinking();
				console.println();
				answerShown = true;
				answer = newAnswerWriter();
			}
			answer.write(token);
		}

		void finish(String fullResponse) {
			finish(fullResponse, List.of());
		}

		void finish(String fullResponse, List<ModelUsage> usage) {
			finish(fullResponse, usage, null);
		}

		synchronized void finish(String fullResponse, List<ModelUsage> usage, String historyWarning) {
			if (detached) {
				return;
			}
			spinner.stop();

			// Fallback for models that return the whole answer without streaming.
			if (!answerShown && fullResponse != null && !fullResponse.isBlank()) {
				onToken(fullResponse);
			}

			closeThinking();
			closeAnswerBlock();

			printPlainToolCount();
			String footer = RAIL_INDENT + dim + "✓ Completed  ·  " + formatElapsed(System.nanoTime() - startedAt)
					+ (model != null ? "  ·  " + modelLabel(model) : "") + reset;
			console.println(footer);
			if (!usage.isEmpty()) {
				printRequestUsage(usage);
			}
			console.println();
			if (historyWarning != null) {
				printWarning(historyWarning);
			}
		}

		synchronized void abort() {
			if (detached) {
				return;
			}
			spinner.stop();
			closeThinking();
			closeAnswerBlock();
			printPlainToolCount();
		}

		private void printPlainToolCount() {
			if (plainToolCount > 0) {
				console.println(RAIL_INDENT + TerminalToolCalls.countLabel(plainToolCount));
				plainToolCount = 0;
			}
		}

		synchronized void detach() {
			abort();
			detached = true;
		}

		@Override
		public synchronized void announce(String action, String detail) {
			if (detached) {
				return;
			}
			showToolOutput(() -> {
				String suffix = (detail == null || detail.isBlank()) ? "" : " " + detail;
				String title = animate ? flow(action, 1) : action + reset;
				console.println(RAIL_INDENT + green + "● " + reset + bold + title + suffix);
			});
		}

		synchronized boolean onFileChange(FileChange change) {
			if (detached) {
				return false;
			}
			showToolOutput(() -> printFileChange(change, false));
			return true;
		}

		synchronized void onToolActivity(ToolActivity activity) {
			if (detached) {
				return;
			}
			String name = transcriptText(activity.name()).replaceAll("\\s+", " ");
			boolean requested = activity.status() == ToolActivity.Status.REQUESTED;
			if (requested) {
				pendingTools.put(activity.id(), name);
			} else {
				pendingTools.remove(activity.id());
			}
			showToolOutput(() -> {
				if (!console.showTools(toolCalls, activity.id(), name, activity.status())) {
					plainToolCount = Math.max(plainToolCount, activity.id() + 1);
				}
			});
		}

		synchronized void onApprovalStatus(boolean waiting) {
			if (detached) {
				return;
			}
			waitingForApproval = waiting;
			if (waiting) {
				pauseForOutput();
			}
			resumeStatus();
		}

		private void showToolOutput(Runnable print) {
			pauseForOutput();
			print.run();
			console.flush();
			resumeStatus();
		}

		@Override
		public synchronized void beforePrompt() {
			if (detached) {
				return;
			}
			pauseForOutput();
		}

		private void pauseForOutput() {
			spinner.stop();
			if (thinking != null) {
				thinking.breakLine();
			}
			closeAnswerBlock();
		}

		@Override
		public synchronized void afterPrompt() {
			if (!detached) {
				resumeStatus();
			}
		}

		private void resumeStatus() {
			spinner.stop();
			String label = waitingForApproval ? "Waiting for approval…"
					: pendingTools.size() == 1 ? "Running " + pendingTools.values().iterator().next() + "…"
					: pendingTools.isEmpty() ? "Waiting for model…" : "Running " + pendingTools.size() + " tool calls…";
			if (animate || waitingForApproval || !pendingTools.isEmpty() || thinking == null) {
				spinner = new Spinner(label).start();
			}
		}

		private void closeThinking() {
			if (thinking != null) {
				thinking.finish();
				console.println(
						RAIL_INDENT + dim + "╰─ " + formatElapsed(System.nanoTime() - thinkingStartedAt) + reset);
				thinking = null;
			}
		}

		private void closeAnswerBlock() {
			if (answer != null) {
				answer.finish();
				answer = null;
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
					console.println();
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

	private void printHeader(boolean interactive) {
		console.println();
		printBrand();
		console.println();
		String commands = interactive ? "Type / for commands" : "/help for commands";
		console.println(OUTER_MARGIN + dim + commands + "  ·  /exit to quit  ·  Voice "
				+ (speakReplies ? "on" : "off") + reset);
		if (interactive) {
			console.println(OUTER_MARGIN + dim + "Ctrl+C stops generation. Send a correction to redirect or a new request to queue." + reset);
		}
		if (companionPin != null) {
			console.println(OUTER_MARGIN + dim + "Browser  " + reset + cyan + "http://127.0.0.1:" + browserPort + reset
					+ dim + "  (this computer)" + reset);
			console.println(OUTER_MARGIN + dim + "Enter the browser PIN to connect. /browser-connect shows it again."
					+ " /phone opens it on your phone." + reset);
		}
		console.println();
	}

	private void browserConnect(String argument) {
		String refreshCommand = SlashCommand.BROWSER_CONNECT + " refresh";
		if (companionPin == null) {
			printWarning("Start ModelFlow with the remote profile to enable browser sign-in.");
		} else if (!console.hasLineEditor()) {
			printWarning("Open ModelFlow in an interactive terminal to view or refresh the browser PIN.");
		} else if (argument.equalsIgnoreCase("refresh")) {
			showBrowserPin(companionPin.refresh());
		} else if (argument.isBlank()) {
			var code = companionPin.availableCode();
			if (code.isPresent()) {
				printInfo("To generate a new browser PIN, run " + refreshCommand + ".");
				showBrowserPin(code.get());
			} else {
				printInfo("Run " + refreshCommand + " to generate a new browser PIN.");
			}
		} else {
			printWarning("Use " + SlashCommand.BROWSER_CONNECT + " or " + refreshCommand + ".");
		}
	}

	/** {@code /phone} shares the companion over Tailscale; {@code /phone off} stops sharing. */
	private void phone(String argument) {
		if (phoneAccess == null || companionPin == null) {
			printWarning("The browser companion is off. Turn it on with `modelflow config set MODELFLOW_BROWSER true`"
					+ " and restart, or start with `modelflow --browser`.");
			console.println();
			return;
		}
		if (argument.equalsIgnoreCase("off")) {
			printSuccess(phoneAccess.stop() ? "Stopped sharing with other devices." : "Phone access was not on.");
			console.println();
			return;
		}
		if (!argument.isBlank()) {
			printWarning("Use /phone or /phone off.");
			console.println();
			return;
		}
		try {
			printInfo("Starting phone access through Tailscale…");
			String address = phoneAccess.start(this::printWarning);
			printSuccess("Phone access is on. On your phone, open " + bold + address + reset);
			printInfo("Your phone needs the Tailscale app, signed in to the same account. Only your devices can connect.");
			printInfo("Enter the browser PIN shown below. /phone off stops sharing; it also stops when you exit.");
			console.println();
			if (console.hasLineEditor()) {
				showBrowserPin(companionPin.availableCode().orElseGet(companionPin::refresh));
			}
		} catch (IOException exception) {
			printWarning(exception.getMessage());
			console.println();
		} catch (InterruptedException exception) {
			Thread.currentThread().interrupt();
			printWarning("Cancelled.");
			console.println();
		}
	}

	private void showBrowserPin(String code) {
		console.showTemporaryNotice("Browser PIN: " + code, BROWSER_PIN_VISIBILITY);
	}

	private void printBrand() {
		String wordmark = bold + flow("ModelFlow", 2) + reset;
		String description = dim + "Local & cloud AI" + reset;
		if (terminalColumns() >= 36) {
			try (InputStream logo = TerminalChat.class.getResourceAsStream("/terminal-logo.txt")) {
				if (logo != null) {
					List<String> rows = new BufferedReader(new InputStreamReader(logo, StandardCharsets.UTF_8))
							.lines().toList();
					for (int row = 0; row < rows.size(); row++) {
						StringBuilder line = new StringBuilder(OUTER_MARGIN);
						String[] segments = rows.get(row).split("\\|", -1);
						for (int segment = 0; segment < segments.length; segment++) {
							line.append(flowColor(LOGO_PHASES[segment] + row)).append(segments[segment]);
						}
						line.append(reset);
						if (row == 1) {
							line.append("    ").append(wordmark);
						} else if (row == 2) {
							line.append("    ").append(description);
						}
						console.println(line.toString());
					}
					return;
				}
			} catch (IOException | UncheckedIOException exception) {
				// Keep the wordmark available when the logo resource cannot be read.
			}
		}
		console.println(OUTER_MARGIN + wordmark);
	}

	private void printHelp() {
		console.println();
		console.println(RAIL_INDENT + bold + "Commands" + reset);
		console.println(RAIL_INDENT + dim + "─".repeat(Math.min(54, answerWrapWidth())) + reset);
		for (SlashCommand command : SlashCommand.ALL) {
			String description = command.description();
			if (command.name().equals("/speak")) {
				description += "  [" + (speakReplies ? "on" : "off") + "]";
			}
			console.println(commandRow(command.name(), description));
		}
		console.println();
	}

	private String commandRow(String command, String description) {
		return RAIL_INDENT + bold + flow(command, 1)
				+ " ".repeat(Math.max(1, SlashCommand.NAME_COLUMN_WIDTH - command.length())) + dim + description + reset;
	}

	private String prompt() {
		return OUTER_MARGIN + bold + green + "You" + reset + dim + " ❯ " + reset;
	}

	private void printUserMessage(String message) {
		BlockWriter userBlock = new BlockWriter(prompt(), CONTENT_INDENT, "", answerWrapWidth());
		userBlock.write(message);
		userBlock.finish();
	}

	private MarkdownWriter newAnswerWriter() {
		return new MarkdownWriter(new BlockWriter(
				OUTER_MARGIN + bold + "AI " + reset + dim + " ❯ " + reset, CONTENT_INDENT, "",
				answerWrapWidth()));
	}

	private void printGoodbye() {
		String messages = messageCount + (messageCount == 1 ? " message" : " messages");
		console.println();
		console.println(OUTER_MARGIN + dim + "─".repeat(computeBoxWidth() + 2) + reset);
		console.println(OUTER_MARGIN + dim + "Session ended  ·  " + messages + "  ·  "
				+ formatElapsed(System.nanoTime() - sessionStart) + reset);
		console.println();
	}

	private void printSuccess(String message) {
		console.println(RAIL_INDENT + flowColor(1) + "✓ " + reset + message);
	}

	private void printInfo(String message) {
		console.println(RAIL_INDENT + flowColor(1) + "• " + reset + dim + message + reset);
	}

	private void printWarning(String message) {
		console.println(RAIL_INDENT + yellow + "! " + reset + message);
	}

	private void printError(String message) {
		console.println();
		console.println(RAIL_INDENT + red + "✗ " + message + reset);
		console.println();
	}

	// ------------------------------------------------------------------
	// Helpers
	// ------------------------------------------------------------------

	private int terminalColumns() {
		if (console.hasLineEditor()) {
			int width = console.columns();
			return width >= 20 ? width : 80;
		}
		return columnsProvider.getAsInt();
	}

	private int computeBoxWidth() {
		return Math.max(40, terminalColumns() - 6);
	}

	private int answerWrapWidth() {
		return Math.max(20, terminalColumns() - 10);
	}

	private int thinkingWrapWidth() {
		return Math.max(20, terminalColumns() - 11);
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
		String slot = switch (model) {
			case LOCAL -> "local model";
			case CLOUD_FAST -> "fast cloud model";
			case CLOUD_STRONG -> "cloud model";
		};
		String name = chatService == null ? null : chatService.modelName(model);
		return name == null ? slot : name + dim + " (" + ModelSelection.slotName(model) + ")" + reset;
	}

	// ------------------------------------------------------------------
	// Model selection: /models and /model
	// ------------------------------------------------------------------

	private boolean modelsAvailable() {
		if (modelSelection == null || modelDirectory == null) {
			printWarning("Model selection is not available here.");
			console.println();
			return false;
		}
		return true;
	}

	private void printModelSlots() {
		console.println();
		console.println(RAIL_INDENT + bold + "Models" + reset + dim + "  ·  saved in " + modelSelection.settingsFile() + reset);
		for (ModelType slot : ModelType.values()) {
			ModelChoice choice = modelSelection.get(slot);
			String note = "";
			if (choice.provider().isCloud() && !modelSelection.hasKey(choice.provider())) {
				note = yellow + "  no " + choice.provider().displayName() + " key" + reset;
			} else if (slot == ModelType.LOCAL && !chatService.localEnabled()) {
				note = dim + "  off (Ollama not running)" + reset;
			}
			console.println(RAIL_INDENT + bold + String.format("%-7s", ModelSelection.slotName(slot)) + reset
					+ dim + String.format("%-10s", choice.provider().displayName()) + reset + choice.model() + note);
		}
		console.println();
		printInfo("Change with /model <local|fast|strong> <model>. See choices with /models.");
		console.println();
	}

	/** {@code /models}, {@code /models openai|anthropic|ollama} and {@code /models all} (adds dated snapshots). */
	private void listModels(String argument) {
		if (!modelsAvailable()) {
			return;
		}
		String filter = argument.strip();
		boolean all = filter.equalsIgnoreCase("all");
		Provider only = all || filter.isEmpty() ? null : Provider.parse(filter);
		if (!filter.isEmpty() && !all && only == null) {
			printWarning("Use /models, /models all, or /models openai|anthropic|ollama.");
			console.println();
			return;
		}
		List<ModelChoice> numbered = new ArrayList<>();
		console.println();
		for (Provider provider : Provider.values()) {
			if (only != null && provider != only) {
				continue;
			}
			console.println(RAIL_INDENT + bold + provider.displayName() + reset
					+ dim + (provider == Provider.OLLAMA ? "  (downloaded; for the local slot)" : "  (for the fast and strong slots)") + reset);
			if (provider.isCloud() && !modelSelection.hasKey(provider)) {
				printInfo("No API key. Add one with: modelflow config set " + provider.keyVariable() + " <key>, then restart.");
				console.println();
				continue;
			}
			try {
				List<ModelDirectory.ModelInfo> models = modelDirectory.list(provider, all);
				if (models.isEmpty()) {
					printInfo(provider == Provider.OLLAMA ? "No models downloaded yet." : "No chat models available to this key.");
				}
				for (ModelDirectory.ModelInfo info : models) {
					numbered.add(info.choice());
					String used = usedBy(info.choice());
					console.println(RAIL_INDENT + dim + String.format("%4d  ", numbered.size()) + reset + info.choice().model()
							+ (info.detail().isEmpty() ? "" : dim + "  " + info.detail() + reset)
							+ (used.isEmpty() ? "" : green + "  ← " + used + reset));
				}
			} catch (IOException exception) {
				printWarning(exception.getMessage());
			} catch (InterruptedException exception) {
				Thread.currentThread().interrupt();
				return;
			}
			console.println();
		}
		listedModels = List.copyOf(numbered);
		printInfo("Pick with /model <local|fast|strong> <number or name>.");
		printInfo("Any model from https://ollama.com/library works for local, e.g. /model local llama3.2:3b (downloads it).");
		console.println();
	}

	private String usedBy(ModelChoice choice) {
		List<String> slots = new ArrayList<>();
		modelSelection.all().forEach((slot, selected) -> {
			if (selected.equals(choice)) {
				slots.add(ModelSelection.slotName(slot));
			}
		});
		slots.sort(null);
		return String.join(", ", slots);
	}

	/** {@code /model}, {@code /model <slot>} and {@code /model <slot> <number|name|provider:name>}. */
	private void changeModel(String argument) {
		if (!modelsAvailable()) {
			return;
		}
		String[] parts = argument.strip().split("\\s+", 2);
		if (parts[0].isEmpty()) {
			printModelSlots();
			return;
		}
		ModelType slot = ModelSelection.parseSlot(parts[0]);
		if (slot == null) {
			printWarning("Use /model <local|fast|strong> <model>, for example /model strong anthropic:claude-sonnet-5-5.");
			console.println();
			return;
		}
		if (parts.length < 2) {
			printModelSlots();
			return;
		}
		try {
			ModelChoice choice = resolveModel(slot, parts[1].strip());
			if (choice == null) {
				return;
			}
			if (slot == ModelType.LOCAL && !prepareLocal(choice.model())) {
				return;
			}
			modelSelection.set(slot, choice);
			if (slot == ModelType.LOCAL) {
				chatService.setLocalEnabled(true);
			}
			printSuccess(ModelSelection.slotName(slot) + " → " + choice.provider().displayName() + " " + bold
					+ choice.model() + reset + dim + "  (saved)" + reset);
		} catch (IllegalArgumentException | IOException exception) {
			printWarning(exception.getMessage());
		} catch (InterruptedException exception) {
			Thread.currentThread().interrupt();
			printWarning("Cancelled.");
		}
		console.println();
	}

	private ModelChoice resolveModel(ModelType slot, String text) throws IOException, InterruptedException {
		if (text.matches("\\d+")) {
			int index = Integer.parseInt(text);
			if (listedModels.isEmpty()) {
				printWarning("Run /models first, then pick a number from the list.");
				return null;
			}
			if (index < 1 || index > listedModels.size()) {
				printWarning("Pick a number from 1 to " + listedModels.size() + ".");
				return null;
			}
			return listedModels.get(index - 1);
		}
		ModelChoice choice = ModelChoice.parse(text, slot == ModelType.LOCAL ? Provider.OLLAMA : null);
		if (choice == null) {
			// A bare name such as "o4-mini" or a new family: look it up in the providers that have keys.
			for (Provider provider : List.of(Provider.OPENAI, Provider.ANTHROPIC)) {
				if (modelSelection.hasKey(provider) && offers(provider, text)) {
					return new ModelChoice(provider, text);
				}
			}
			printWarning("Could not find " + text + ". Write it as openai:<model> or anthropic:<model>, or run /models.");
			return null;
		}
		if (choice.provider().isCloud()) {
			if (slot == ModelType.LOCAL) {
				printWarning("The local slot runs on this computer. Pick an Ollama model, e.g. /model local llama3.2:3b.");
				return null;
			}
			if (!modelSelection.hasKey(choice.provider())) {
				printWarning("No " + choice.provider().displayName() + " API key. Run: modelflow config set "
						+ choice.provider().keyVariable() + " <key>, then restart ModelFlow.");
				return null;
			}
			try {
				if (!offers(choice.provider(), choice.model())) {
					printWarning(choice.provider().displayName() + " does not offer " + choice.model()
							+ " to your key. Run /models " + choice.provider().id() + " to see the choices.");
					return null;
				}
			} catch (IOException exception) {
				printWarning("Could not check the model list (" + exception.getMessage() + "). Using " + choice.model() + " anyway.");
			}
		} else if (slot != ModelType.LOCAL) {
			printWarning("The fast and strong slots use OpenAI or Anthropic. Use /model local " + choice.model() + " for Ollama models.");
			return null;
		}
		return choice;
	}

	private boolean offers(Provider provider, String model) throws IOException, InterruptedException {
		return modelDirectory.list(provider, true).stream().anyMatch(info -> info.choice().model().equals(model));
	}

	/** Downloads the local model if needed and warns when it cannot use tools. */
	private boolean prepareLocal(String model) throws IOException, InterruptedException {
		if (!modelDirectory.installed(model)) {
			printInfo(model + " is not downloaded yet. Downloading from Ollama…");
			modelDirectory.pull(model, line -> printInfo(line));
		}
		Boolean tools = modelDirectory.supportsTools(model);
		if (Boolean.FALSE.equals(tools)) {
			printWarning(model + " cannot use tools: it can chat, but not read files, search or run commands.");
			printInfo("Models with tools include qwen3, llama3.1 and later, mistral and gpt-oss.");
		}
		return true;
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

	private String flowColor(int phase) {
		return ansi ? "\u001B[38;5;" + FLOW_COLORS[Math.floorMod(phase, FLOW_COLORS.length)] + "m" : "";
	}

	private String flow(String label, int phase) {
		if (!ansi) {
			return label;
		}
		StringBuilder out = new StringBuilder();
		for (int index = 0; index < label.length(); index += 2) {
			out.append(flowColor(phase++));
			out.append(label, index, Math.min(index + 2, label.length()));
		}
		return out.append(reset).toString();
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
		private final boolean flowing;

		private final StringBuilder word = new StringBuilder();
		private boolean started;
		private boolean closed;
		private boolean needsPrefix;
		private int pendingBreaks;
		private int pendingSpaces;
		private int col;
		private int wordIndex;

		BlockWriter(String firstPrefix, String nextPrefix, String textStyle, int maxWidth) {
			this(firstPrefix, nextPrefix, textStyle, maxWidth, false);
		}

		BlockWriter(String firstPrefix, String nextPrefix, String textStyle, int maxWidth, boolean flowing) {
			this.firstPrefix = firstPrefix;
			this.nextPrefix = nextPrefix;
			this.textStyle = textStyle;
			this.maxWidth = maxWidth;
			this.flowing = flowing;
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

			console.flush();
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
				console.println();
				console.flush();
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
				console.println();
				console.flush();
			}
			closed = true;
		}

		private void flushWord() {
			if (word.isEmpty()) {
				return;
			}

			String token = word.toString();
			word.setLength(0);
			boolean gradient = flowing && (textStyle.isEmpty() || textStyle.equals(italic));
			String style = gradient ? textStyle + flowColor(wordIndex++ / 2) : textStyle;

			StringBuilder out = new StringBuilder();

			if (!started) {
				out.append(firstPrefix).append(style);
				started = true;
				pendingBreaks = 0;
				pendingSpaces = 0;
				col = 0;
				needsPrefix = false;
			} else if (needsPrefix) {
				out.append(nextPrefix).append(style);
				needsPrefix = false;
				pendingBreaks = 0;
				pendingSpaces = 0;
				col = 0;
			} else if (pendingBreaks > 0) {
				for (int b = 0; b < pendingBreaks; b++) {
					out.append('\n').append(nextPrefix);
				}
				out.append(style);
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
					out.append('\n').append(nextPrefix).append(style);
					col = 0;
					pendingSpaces = 0;
				} else {
					out.append(style);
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
					out.append(reset).append('\n').append(nextPrefix).append(style);
					col = 0;
					available = maxWidth;
				}
				int take = Math.min(available, token.length() - offset);
				out.append(token, offset, offset + take);
				col += take;
				offset += take;
			}

			out.append(reset);
			console.print(out.toString());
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
					out.setStyle(bold);
					atLineStart = false;
					return;
				}
			} else if ((first == '-' || first == '*') && lineStart.length() == 1 && c == ' ') {
				lineStart.setLength(0);
				out.write("•");
				out.write(" ");
				atLineStart = false;
				return;
			} else if (first == '`' && c == '`' && lineStart.length() < 3) {
				lineStart.append(c);
				if (lineStart.length() == 3) {
					lineStart.setLength(0);
					inCodeBlock = true;
					skippingFenceLine = true;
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
			return inHeading || (inBold && !inCode) ? bold : "";
		}
	}

	/**
	 * Animated "working" indicator shown while waiting for the model. Displays
	 * elapsed seconds after 2s, and falls back to a static line without ANSI.
	 */
	private final class Spinner {

		private final String label;
		private final long startedAt = System.nanoTime();
		private Thread thread;
		private boolean staticStatus;

		Spinner(String label) {
			this.label = label;
		}

		synchronized Spinner start() {
			if (!animate) {
				String line = RAIL_INDENT + flow(label, 1);
				staticStatus = console.setStatus(line);
				if (!staticStatus) {
					console.println(line);
				}
				return this;
			}

			int available = Math.max(1, terminalColumns() - RAIL_INDENT.length() - 2);
			thread = new Thread(() -> {
				for (int frame = 0; drawFrame(frame, available); frame++) {
					try {
						Thread.sleep(80);
					} catch (InterruptedException interrupted) {
						return;
					}
				}
			}, "terminal-spinner");
			thread.setDaemon(true);
			thread.start();
			return this;
		}

		private synchronized boolean drawFrame(int frame, int available) {
			if (thread == null) {
				return false;
			}
			long elapsedSec = (System.nanoTime() - startedAt) / 1_000_000_000L;
			String timer = elapsedSec >= 2 ? "  " + elapsedSec + "s" : "";
			String status = SPINNER_FRAMES[Math.floorMod(frame, SPINNER_FRAMES.length)] + " " + label + timer;
			String line = RAIL_INDENT + flow(status.substring(0, Math.min(status.length(), available)), -frame);
			if (!console.setStatus(line)) {
				console.print(CLEAR_LINE + line);
				console.flush();
			}
			return true;
		}

		synchronized void stop() {
			if (staticStatus) {
				console.setStatus("");
				staticStatus = false;
			}
			if (thread == null) {
				return;
			}
			thread.interrupt();
			thread = null;
			if (!console.setStatus("")) {
				console.print(CLEAR_LINE);
				console.flush();
			}
		}
	}
}
