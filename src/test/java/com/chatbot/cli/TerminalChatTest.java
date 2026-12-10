package com.chatbot.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.chatbot.remote.CompanionPin;
import com.chatbot.router.ModelType;
import com.chatbot.tools.ActionConfirmer;
import com.chatbot.tools.ToolText;

class TerminalChatTest {

	private static final String ANSI_ESCAPE = "\u001B\\[[;\\d]*[mK]";

	@AfterEach
	void resetListener() {
		ToolText.setOutputListener(null);
	}

	@Test
	void toolAnnouncementDuringThinkingKeepsSubsequentThinkingAligned() {
		String output = captureOutput(() -> {
			TerminalChat chat = new TerminalChat(null, new ConsoleInput(InputStreamStub.empty()), null, null, null, false, true);
			TerminalChat.Turn turn = chat.newTurn();
			ToolText.setOutputListener(turn);

			turn.onRoute(ModelType.LOCAL);
			turn.onThought("Let me check ");
			ToolText.announce("Explored", "'*.pdf' in /tmp");
			turn.onThought(" the results now.");
			turn.onToken("Found one file.");
			turn.finish("Found one file.");
		});

		assertTrue(output.contains("      \u001B[32m● \u001B[0m\u001B[1mExplored\u001B[0m '*.pdf' in /tmp"), output);
		List<String> lines = stripAnsi(output).lines().toList();
		int thinkingHeader = indexOfPrefix(lines, "      ╭─ Thinking");
		assertTrue(thinkingHeader >= 0, output);
		assertEquals("      │  Let me check", lines.get(thinkingHeader + 1));
		assertEquals("      ● Explored '*.pdf' in /tmp", lines.get(thinkingHeader + 2));
		assertEquals("      │  the results now.", lines.get(thinkingHeader + 3));
		assertTrue(lines.get(thinkingHeader + 4).startsWith("      ╰─ "), lines.get(thinkingHeader + 4));
	}

	@Test
	void toolAnnouncementAfterThinkingNewlineDoesNotShareLine() {
		String output = captureOutput(() -> {
			TerminalChat chat = new TerminalChat(null, new ConsoleInput(InputStreamStub.empty()), null, null, null, false);
			TerminalChat.Turn turn = chat.newTurn();
			ToolText.setOutputListener(turn);

			turn.onRoute(ModelType.LOCAL);
			turn.onThought("Step one.\n");
			ToolText.announce("Read", "/tmp/a.txt");
			turn.onThought("Step two.");
			turn.finish("Done.");
		});

		List<String> lines = stripAnsi(output).lines().toList();
		int thinkingHeader = indexOfPrefix(lines, "      ╭─ Thinking");
		assertTrue(thinkingHeader >= 0, output);
		assertEquals("      │  Step one.", lines.get(thinkingHeader + 1));
		assertEquals("      ● Read /tmp/a.txt", lines.get(thinkingHeader + 2));
		assertEquals("      │  Step two.", lines.get(thinkingHeader + 3));
		assertTrue(lines.get(thinkingHeader + 4).startsWith("      ╰─ "), lines.get(thinkingHeader + 4));
	}

	@Test
	void toolAnnouncementDirectlyBeforeAnswerLeavesNoBlankLineInsideThinkingBox() {
		String output = captureOutput(() -> {
			TerminalChat chat = new TerminalChat(null, new ConsoleInput(InputStreamStub.empty()), null, null, null, false);
			TerminalChat.Turn turn = chat.newTurn();
			ToolText.setOutputListener(turn);

			turn.onRoute(ModelType.LOCAL);
			turn.onThought("Checking");
			ToolText.announce("Checked", "system info");
			turn.onToken("All good.");
			turn.finish("All good.");
		});

		List<String> lines = stripAnsi(output).lines().toList();
		int thinkingHeader = indexOfPrefix(lines, "      ╭─ Thinking");
		assertTrue(thinkingHeader >= 0, output);
		assertEquals("      │  Checking", lines.get(thinkingHeader + 1));
		assertEquals("      ● Checked system info", lines.get(thinkingHeader + 2));
		assertTrue(lines.get(thinkingHeader + 3).startsWith("      ╰─ "), lines.get(thinkingHeader + 3));
	}

	@Test
	void confirmationPromptDuringThinkingKeepsSubsequentThinkingAligned() {
		ConsoleInput input = new ConsoleInput(new ByteArrayInputStream("y\n".getBytes(StandardCharsets.UTF_8)));
		ActionConfirmer confirmer = new ActionConfirmer(input);

		String output = captureOutput(() -> {
			TerminalChat chat = new TerminalChat(null, input, null, null, null, false);
			TerminalChat.Turn turn = chat.newTurn();
			ToolText.setOutputListener(turn);

			turn.onRoute(ModelType.LOCAL);
			turn.onThought("Need to delete");
			assertTrue(confirmer.confirm("Delete /tmp/old.txt?"));
			turn.onThought("Deleted it.");
			turn.finish("Done.");
		});

		List<String> lines = stripAnsi(output).lines().toList();
		int thinkingHeader = indexOfPrefix(lines, "      ╭─ Thinking");
		assertTrue(thinkingHeader >= 0, output);
		assertEquals("      │  Need to delete", lines.get(thinkingHeader + 1));
		assertEquals("      ⚠ Approval needed: Delete /tmp/old.txt?", lines.get(thinkingHeader + 3));
		assertEquals("      Allow? [y/N] ", lines.get(thinkingHeader + 4));
		assertEquals("      │  Deleted it.", lines.get(thinkingHeader + 5));
	}

	@Test
	void responseFormatsMarkdownHeadingsBulletsBoldAndCode() {
		String output = markdownResponse(true);

		String plain = stripAnsi(output);
		assertTrue(plain.contains("Summary"), plain);
		assertTrue(plain.contains("• Updated pom.xml"), plain);
		assertTrue(plain.contains("int x = 1;"), plain);
		assertTrue(!plain.contains("###"), plain);
		assertTrue(!plain.contains("**"), plain);
		assertTrue(!plain.contains("```"), plain);
		assertTrue(output.contains("\u001B[1m Updated\u001B[0m"), output);
		assertTrue(output.contains(" pom.xml\u001B[0m"), output);
	}

	@Test
	void plainMarkdownResponseUsesNoAnsiStyles() {
		String output = markdownResponse(false);

		assertEquals(stripAnsi(output), output);
		assertTrue(output.contains("• Updated pom.xml"), output);
	}

	private static String markdownResponse(boolean ansi) {
		return captureOutput(() -> {
			TerminalChat chat = new TerminalChat(null, new ConsoleInput(InputStreamStub.empty()), null, null, null, false, ansi);
			TerminalChat.Turn turn = chat.newTurn();

			turn.onRoute(ModelType.CLOUD_STRONG);
			turn.onToken("### Summary\n- **Updated** `pom.xml`\n```java\nint x = 1;\n```");
			turn.finish(null);
		});
	}

	@Test
	void onlyReasoningUsesGradientColors() {
		String prose = "Cyan fades slowly through sky blue and finally violet";
		String output = captureOutput(() -> {
			TerminalChat chat = new TerminalChat(null, new ConsoleInput(InputStreamStub.empty()), null, null, null, false, true);
			TerminalChat.Turn turn = chat.newTurn();

			turn.onRoute(ModelType.LOCAL);
			turn.onThought(prose);
			turn.onToken(prose);
			turn.finish(null);
		});

		List<String> rendered = output.lines().filter(line -> stripAnsi(line).contains(prose)).toList();
		assertEquals(2, rendered.size(), output);
		var gradient = java.util.regex.Pattern.compile("\\x1B\\[38;5;([0-9]+)m");
		assertTrue(gradient.matcher(rendered.getFirst()).results()
				.map(match -> match.group(1)).distinct().count() >= 3, rendered.getFirst());
		assertTrue(!gradient.matcher(rendered.getLast()).find(), rendered.getLast());
	}

	@Test
	void startupLogoFitsWideAndNarrowTerminalsWithoutColor() {
		String wide = runStartup(80);
		String narrow = runStartup(28);

		assertTrue(wide.contains("██▛█▄   ▄█▜██    ModelFlow"), wide);
		assertTrue(wide.contains("Local & cloud AI"), wide);
		assertTrue(narrow.contains("ModelFlow"), narrow);
		assertTrue(!narrow.contains("██▛█▄"), narrow);
		assertEquals(stripAnsi(wide), wide);
	}

	@Test
	void browserConnectShowsTheCurrentPinAndCanRefreshIt() {
		ConsoleInput console = mock(ConsoleInput.class);
		when(console.openInteractive()).thenReturn(true);
		when(console.hasLineEditor()).thenReturn(true);
		when(console.readChatLine(anyString())).thenReturn("/borwser-connect", "/borwser-connect refresh", "/exit");
		CompanionPin pin = new CompanionPin();
		String original = pin.availableCode().orElseThrow();
		TerminalChat terminal = new TerminalChat(null, console, null, null, null, false);
		terminal.setCompanionPin(pin);

		terminal.run();

		String refreshed = pin.availableCode().orElseThrow();
		assertNotEquals(original, refreshed);
		var ordered = inOrder(console);
		ordered.verify(console).openInteractive();
		ordered.verify(console).showTemporaryNotice("Browser PIN: " + original, Duration.ofSeconds(30));
		ordered.verify(console).readChatLine(anyString());
		ordered.verify(console).showTemporaryNotice("Browser PIN: " + original, Duration.ofSeconds(30));
		ordered.verify(console).readChatLine(anyString());
		ordered.verify(console).showTemporaryNotice("Browser PIN: " + refreshed, Duration.ofSeconds(30));
	}

	private static String runStartup(int columns) {
		return captureOutput(() -> {
			ConsoleInput input = new ConsoleInput(new ByteArrayInputStream("/exit\n".getBytes(StandardCharsets.UTF_8)));
			TerminalChat terminal = new TerminalChat(null, input, null, null, null, false, () -> columns);
			terminal.run();
		});
	}

	@Test
	void wideTerminalUsesFullWidthAndAdaptsAcrossTurns() {
		AtomicInteger columns = new AtomicInteger(165);
		String longSentence = "This is a long sentence that previously wrapped around seventy characters even on a very wide terminal window and should now fit comfortably on one line.";
		// length is 152 chars; fits in 165-11 = 154 (thinking) and 165-10 = 155 (answer)

		TerminalChat chat = new TerminalChat(null, new ConsoleInput(InputStreamStub.empty()), null, null, null, false,
				columns::get);

		String wideOutput = captureOutput(() -> {
			TerminalChat.Turn turn = chat.newTurn();
			turn.onRoute(ModelType.LOCAL);
			turn.onThought(longSentence);
			turn.onToken(longSentence);
			turn.finish(longSentence);
		});

		List<String> wideLines = stripAnsi(wideOutput).lines().toList();
		int wideThinkingHeader = indexOfPrefix(wideLines, "      ╭─ Thinking");
		assertTrue(wideThinkingHeader >= 0, wideOutput);
		assertEquals("      │  " + longSentence, wideLines.get(wideThinkingHeader + 1));
		int wideAnswerLine = indexOfPrefix(wideLines, "  AI  ❯ ");
		assertTrue(wideAnswerLine >= 0, wideOutput);
		assertEquals("  AI  ❯ " + longSentence, wideLines.get(wideAnswerLine));

		columns.set(80);
		String narrowOutput = captureOutput(() -> {
			TerminalChat.Turn turn = chat.newTurn();
			turn.onRoute(ModelType.LOCAL);
			turn.onThought(longSentence);
			turn.onToken(longSentence);
			turn.finish(longSentence);
		});

		List<String> narrowLines = stripAnsi(narrowOutput).lines().toList();
		int narrowThinkingHeader = indexOfPrefix(narrowLines, "      ╭─ Thinking");
		assertTrue(narrowThinkingHeader >= 0, narrowOutput);
		assertTrue(narrowLines.get(narrowThinkingHeader + 1).length() <= 80, narrowOutput);
		assertTrue(narrowLines.get(narrowThinkingHeader + 2).startsWith("      │  "), narrowOutput);
	}

	@Test
	void detectTerminalColumnsFallsBackToColumnsEnvAndDefault() {
		assertEquals(165, TerminalChat.detectTerminalColumns(false, "165"));
		assertEquals(80, TerminalChat.detectTerminalColumns(false, null));
		assertEquals(80, TerminalChat.detectTerminalColumns(false, "invalid"));
		assertEquals(80, TerminalChat.detectTerminalColumns(false, "10"));
	}

	private static String captureOutput(Runnable action) {
		PrintStream originalOut = System.out;
		ByteArrayOutputStream buffer = new ByteArrayOutputStream();
		try (PrintStream capture = new PrintStream(buffer, true, StandardCharsets.UTF_8)) {
			System.setOut(capture);
			action.run();
		} finally {
			System.setOut(originalOut);
		}
		return buffer.toString(StandardCharsets.UTF_8);
	}

	private static String stripAnsi(String text) {
		return text.replaceAll(ANSI_ESCAPE, "").replace("\r", "");
	}

	private static int indexOfPrefix(List<String> lines, String prefix) {
		for (int i = 0; i < lines.size(); i++) {
			if (lines.get(i).startsWith(prefix)) {
				return i;
			}
		}
		return -1;
	}

	private static final class InputStreamStub {
		static ByteArrayInputStream empty() {
			return new ByteArrayInputStream(new byte[0]);
		}
	}
}
