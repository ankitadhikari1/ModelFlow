package com.chatbot.cli;

import java.util.List;
import java.util.Locale;

import com.chatbot.router.ModelType;

public record SlashCommand(String name, String description, boolean takesArgument) {

	static final int NAME_COLUMN_WIDTH = 12;
	public static final String BROWSER_CONNECT = "/browser-connect";
	public static final List<SlashCommand> ALL = List.of(
			new SlashCommand("/help", "Show the command list"),
			new SlashCommand("/listen", "Speak a message (press Enter to stop)"),
			new SlashCommand("/speak", "Toggle voice read-aloud"),
			new SlashCommand("/local", "Pin routing to the local model"),
			new SlashCommand("/fast", "Pin routing to the fast cloud model"),
			new SlashCommand("/cloud", "Pin routing to the strong cloud model"),
			new SlashCommand("/auto", "Restore automatic model routing"),
			new SlashCommand("/model", "Show which model each slot uses"),
			new SlashCommand("/models", "List the models you can use from each provider"),
			new SlashCommand("/models all", "Also list dated model versions"),
			new SlashCommand("/model strong", "Choose the strong model: a number from /models or a name", true),
			new SlashCommand("/model fast", "Choose the fast model", true),
			new SlashCommand("/model local", "Choose or download a local Ollama model", true),
			new SlashCommand("/team", "Split a task across parallel subagents", true),
			new SlashCommand("/image", "Generate and save a PNG image", true),
			new SlashCommand("/diff", "Show the latest file changes"),
			new SlashCommand("/usage", "Show session token usage by model"),
			new SlashCommand("/usage all", "Show token usage across saved sessions"),
			new SlashCommand("/private", "Exclude upcoming exchanges from shared session context"),
			new SlashCommand("/public", "Resume sharing upcoming exchanges across models"),
			new SlashCommand("/privacy", "Exclude the last exchange or send /privacy <message>", true),
			new SlashCommand("/history", "List saved sessions"),
			new SlashCommand("/resume", "Open a saved session by ID", true),
			new SlashCommand("/delete", "Delete this chat or use /delete <id>", true),
			new SlashCommand("/new", "Start a new conversation"),
			new SlashCommand("/clear", "Start a new conversation"),
			new SlashCommand("/phone", "Open ModelFlow on your phone (private, via Tailscale)"),
			new SlashCommand("/phone off", "Stop sharing with your phone"),
			new SlashCommand(BROWSER_CONNECT, "Show the browser PIN"),
			new SlashCommand(BROWSER_CONNECT + " refresh", "Generate a new browser PIN"),
			new SlashCommand("/exit", "End the session"),
			new SlashCommand("/quit", "End the session"));

	private SlashCommand(String name, String description) {
		this(name, description, false);
	}

	public boolean terminalOnly() {
		return name.equals(BROWSER_CONNECT) || name.equals(BROWSER_CONNECT + " refresh")
				|| name.equals("/model") || name.startsWith("/model ") || name.startsWith("/models")
				|| name.startsWith("/phone");
	}

	public static Invocation parse(String text) {
		String[] parts = text.strip().split("\\s+", 2);
		return new Invocation(parts[0], parts.length == 2 ? parts[1] : "");
	}

	public static String privacyModeMessage(boolean enabled) {
		return enabled ? "Private mode is on. New exchanges stay out of future model context. Use /public to resume sharing."
				: "Private mode is off. New exchanges are shared across models in this session.";
	}

	public record Invocation(String enteredName, String argument) {

		public String name() {
			return enteredName.toLowerCase(Locale.ROOT);
		}

		public boolean known() {
			return ALL.stream().anyMatch(command -> command.name().equalsIgnoreCase(enteredName));
		}

		public String argumentError() {
			if (argument.isBlank()) {
				return null;
			}
			String name = name();
			boolean acceptsArgument = ALL.stream().anyMatch(command -> command.name().startsWith(name + " ")
					|| (command.takesArgument() && command.name().equals(name)));
			return acceptsArgument ? null : enteredName + " does not take arguments. Use " + enteredName + ".";
		}

		public ModelType routingOverride() {
			return switch (name()) {
				case "/local" -> ModelType.LOCAL;
				case "/fast" -> ModelType.CLOUD_FAST;
				case "/cloud" -> ModelType.CLOUD_STRONG;
				case "/auto" -> null;
				default -> throw new IllegalArgumentException("Not a routing command: " + enteredName);
			};
		}

		public String routingMessage() {
			return switch (routingOverride()) {
				case LOCAL -> "Routing mode: pinned to local model";
				case CLOUD_FAST -> "Routing mode: pinned to fast cloud model";
				case CLOUD_STRONG -> "Routing mode: pinned to strong cloud model";
				case null -> "Routing mode: automatic";
			};
		}
	}
}
