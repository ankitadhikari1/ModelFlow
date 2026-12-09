package com.chatbot.cli;

import java.util.List;
import java.util.Locale;

record SlashCommand(String name, String description, boolean takesArgument) {

	static final int NAME_COLUMN_WIDTH = 12;
	static final List<SlashCommand> ALL = List.of(
			new SlashCommand("/help", "Show the command list"),
			new SlashCommand("/listen", "Speak a message (press Enter to stop)"),
			new SlashCommand("/speak", "Toggle voice read-aloud"),
			new SlashCommand("/local", "Pin routing to the local model"),
			new SlashCommand("/fast", "Pin routing to the fast cloud model"),
			new SlashCommand("/cloud", "Pin routing to the strong cloud model"),
			new SlashCommand("/auto", "Restore automatic model routing"),
			new SlashCommand("/team", "Split a task across parallel subagents", true),
			new SlashCommand("/usage", "Show session token usage by model"),
			new SlashCommand("/usage all", "Show token usage across saved sessions"),
			new SlashCommand("/history", "List saved sessions"),
			new SlashCommand("/resume", "Open a saved session by ID", true),
			new SlashCommand("/new", "Start a new conversation"),
			new SlashCommand("/clear", "Start a new conversation"),
			new SlashCommand("/exit", "End the session"),
			new SlashCommand("/quit", "End the session"));

	private SlashCommand(String name, String description) {
		this(name, description, false);
	}

	static boolean isKnown(String name) {
		return ALL.stream().anyMatch(command -> command.name().equalsIgnoreCase(name));
	}

	static boolean acceptsArgument(String name) {
		String normalized = name.toLowerCase(Locale.ROOT);
		return ALL.stream().anyMatch(command -> command.name().startsWith(normalized + " ")
				|| (command.takesArgument() && command.name().equals(normalized)));
	}
}
