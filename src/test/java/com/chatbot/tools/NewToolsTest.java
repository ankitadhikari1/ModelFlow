package com.chatbot.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.chatbot.cli.ConsoleInput;

class NewToolsTest {

	private final MathTools math = new MathTools();

	@Test
	void calculatorEvaluatesExpressionsExactly() {
		assertEquals("0.3", math.calculate("0.1 + 0.2"));
		assertEquals("683", math.calculate("(1200 * 1.18 - 50) / 2"));
		assertEquals("-4", math.calculate("-2^2"));
		assertEquals("512", math.calculate("2^3^2"));
		assertEquals("0.5", math.calculate("2^-1"));
		assertEquals("1", math.calculate("10 % 3"));
		assertEquals("3", math.calculate("sqrt(9)"));
		assertEquals("3.14", math.calculate("round(pi, 2)"));
		assertEquals("5", math.calculate("abs(-5)"));
		assertEquals("2000", math.calculate("2e3"));
		assertEquals("0.3333333333333333333333333333333333", math.calculate("1/3"));
		assertTrue(math.calculate("1/0").startsWith("ERROR"));
		assertTrue(math.calculate("2 +").startsWith("ERROR"));
		assertTrue(math.calculate("foo(2)").startsWith("ERROR"));
		assertTrue(math.calculate("10^100000").startsWith("ERROR"));
		assertTrue(math.calculate("(1").startsWith("ERROR"));
	}

	@Test
	void htmlBecomesReadableText() {
		String html = """
				<html><head><title>Docs &amp; Guide</title><style>p{color:red}</style></head>
				<body><nav>Home | About</nav><script>alert(1)</script>
				<h1>Install</h1><p>Run <code>make</code>&nbsp;now.</p>
				<ul><li>One</li><li>Two</li></ul>
				<a href="https://example.com/more">Read more</a><!-- hidden --></body></html>
				""";
		assertEquals("Docs & Guide", HtmlText.title(html));
		String text = HtmlText.toText(html);
		assertTrue(text.contains("# Install"), text);
		assertTrue(text.contains("Run make now."), text);
		assertTrue(text.contains("- One"), text);
		assertTrue(text.contains("Read more (https://example.com/more)"), text);
		assertFalse(text.contains("alert"), text);
		assertFalse(text.contains("color:red"), text);
		assertFalse(text.contains("Home | About"), text);
		assertFalse(text.contains("hidden"), text);
		assertEquals("é ✓", HtmlText.decode("&#233; &#x2713;"));
	}

	@Test
	void pageReaderRefusesLocalAndPrivateAddresses() throws Exception {
		for (String address : List.of("127.0.0.1", "10.1.2.3", "192.168.1.1", "172.16.0.1", "169.254.169.254",
				"100.100.1.1", "0.0.0.0", "::1", "fd00::1", "::ffff:192.168.1.1")) {
			assertFalse(NetworkTools.isPublic(InetAddress.getByName(address)), address);
		}
		assertTrue(NetworkTools.isPublic(InetAddress.getByName("93.184.216.34")));
		assertTrue(NetworkTools.isPublic(InetAddress.getByName("2606:4700::1111")));

		var asked = new java.util.ArrayList<String>();
		var network = new NetworkTools(new PathGuard(System.getProperty("java.io.tmpdir")),
				new ActionConfirmer(new ConsoleInput()) {
					@Override
					public boolean confirm(String action) {
						asked.add(action);
						return true;
					}
				});
		assertTrue(network.fetchWebPage("http://127.0.0.1:8765/api/sessions", null).contains("local or private"));
		assertTrue(network.fetchWebPage("file:///etc/passwd", null).startsWith("ERROR"));
		assertTrue(asked.isEmpty(), "local addresses are refused before any approval prompt");
		NetworkTools.requirePublicHost(URI.create("https://93.184.216.34/"));
	}

	@Test
	void gitInfoReadsRepositoriesWithoutApproval(@TempDir Path root) throws Exception {
		if (SystemTools.run(List.of("git", "--version"), null, Duration.ofSeconds(10)).exitCode() != 0) {
			return;
		}
		git(root, "init", "-q");
		git(root, "config", "user.email", "test@example.com");
		git(root, "config", "user.name", "Test");
		git(root, "config", "commit.gpgsign", "false");
		Files.writeString(root.resolve("a.txt"), "one\n");
		git(root, "add", "a.txt");
		git(root, "commit", "-q", "-m", "First commit");
		Files.writeString(root.resolve("a.txt"), "two\n");

		var tools = new GitTools(new PathGuard(root.toString()));
		assertTrue(tools.gitInfo(root.toString(), "status", null, null, null).contains("a.txt"));
		String diff = tools.gitInfo(root.toString(), "diff", "a.txt", null, null);
		assertTrue(diff.contains("-one") && diff.contains("+two"), diff);
		assertTrue(tools.gitInfo(root.toString(), "log", null, null, 5).contains("First commit"));
		assertTrue(tools.gitInfo(root.toString(), "show", null, null, null).contains("+one"));
		assertTrue(tools.gitInfo(root.toString(), "show", "--output=/tmp/x", null, null).startsWith("ERROR"));
		assertTrue(tools.gitInfo(root.toString(), "push", null, null, null).startsWith("ERROR"));
		assertTrue(tools.gitInfo("/", "status", null, null, null).startsWith("ERROR"));
	}

	@Test
	void listFolderShowsATreeAndSearchCanIgnoreCase(@TempDir Path root) throws Exception {
		Files.createDirectories(root.resolve("src/main"));
		Files.createDirectories(root.resolve("node_modules/pkg"));
		Files.writeString(root.resolve("src/main/App.java"), "class App { void Start() {} }\n");
		var files = new FileTools(new PathGuard(root.toString()), null, "");

		String flat = files.listFolder(root.toString(), null);
		assertTrue(flat.contains("src/") && !flat.contains("main/"), flat);
		String tree = files.listFolder(root.toString(), 3);
		assertTrue(tree.contains("    App.java"), tree);
		assertFalse(tree.contains("pkg/"), "generated folders are not expanded: " + tree);

		assertTrue(files.searchCode("start()", root.toString(), null, null).startsWith("No matching"));
		assertTrue(files.searchCode("start()", root.toString(), "*.java", true).contains("App.java:1"));
		assertEquals(2, FileTools.indexOfIgnoreCase("aaBC", "bc"));
	}

	@Test
	void openUrlRejectsNonWebLinks() {
		var system = new SystemTools(new PathGuard(System.getProperty("java.io.tmpdir")), null);
		assertTrue(system.openUrl("file:///etc/passwd").startsWith("ERROR"));
		assertTrue(system.openUrl("javascript:alert(1)").startsWith("ERROR"));
		assertTrue(system.openUrl("not a url").startsWith("ERROR"));
	}

	private static void git(Path root, String... arguments) throws Exception {
		var command = new java.util.ArrayList<>(List.of("git"));
		command.addAll(List.of(arguments));
		assertEquals(0, SystemTools.run(command, root, Duration.ofSeconds(20)).exitCode(), String.join(" ", command));
	}
}
