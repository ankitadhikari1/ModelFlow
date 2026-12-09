package com.chatbot.cli;

import java.io.InputStream;
import java.util.Scanner;

import org.springframework.stereotype.Component;

/**
 * The one reader for standard input. The chat loop and the approval prompts both use it, so
 * they never compete for buffered input.
 */
@Component
public class ConsoleInput {

	private final Scanner scanner;

	public ConsoleInput() {
		this(System.in);
	}

	public ConsoleInput(InputStream in) {
		this.scanner = new Scanner(in);
	}

	public boolean hasNextLine() {
		return scanner.hasNextLine();
	}

	public String nextLine() {
		return scanner.nextLine();
	}

	/** Prints a prompt and reads one line. Returns null at end of input. */
	public String readLine(String prompt) {
		System.out.print(prompt);
		System.out.flush();
		return hasNextLine() ? nextLine() : null;
	}
}
