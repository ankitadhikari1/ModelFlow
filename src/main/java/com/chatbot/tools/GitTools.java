package com.chatbot.tools;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

/**
 * Read-only Git queries. Each action maps to a fixed argument list, so no approval is needed, unlike runCommand.
 * Repository settings that can run programs (hooks, fsmonitor, external diff, textconv, pagers) are disabled.
 */
@Component
public class GitTools {

	private static final Duration TIMEOUT = Duration.ofSeconds(20);
	private static final int MAX_OUTPUT_CHARS = 8_000;
	/** Revisions and paths: no leading dash (option injection) and no shell-special characters needed. */
	private static final Pattern SAFE_ARGUMENT = Pattern.compile("[A-Za-z0-9_./~^@{}:+-]{1,200}");
	private static final List<String> HARDENED = List.of("git", "--no-pager", "--no-optional-locks",
			"-c", "core.fsmonitor=false", "-c", "core.hooksPath=/dev/null", "-c", "core.pager=cat",
			"-c", "color.ui=false", "-c", "protocol.allow=never");

	private final PathGuard guard;

	public GitTools(PathGuard guard) {
		this.guard = guard;
	}

	@Tool(description = "Read Git information for a project without approval. Actions: status (branch and changed "
			+ "files), diff (unstaged changes; set staged=true for staged), log (recent commits), branches, "
			+ "show (one commit with its patch). Use it instead of runCommand for these read-only Git checks.")
	public String gitInfo(
			@ToolParam(description = "Folder inside the Git repository, such as '~/Desktop/project'") String folder,
			@ToolParam(description = "One of: status, diff, log, branches, show") String action,
			@ToolParam(description = "For diff: limit to this file path. For show: the commit (default HEAD). "
					+ "For log: limit to this file path.", required = false) String target,
			@ToolParam(description = "For diff: show staged changes instead of unstaged ones.", required = false)
			Boolean staged,
			@ToolParam(description = "For log: number of commits, 1 to 50. Default 15.", required = false) Integer count) {
		try {
			if (ToolText.isBlank(folder) || ToolText.isBlank(action)) {
				return "ERROR: give a repository folder and an action (status, diff, log, branches or show).";
			}
			Path cwd = guard.check(folder);
			if (!Files.isDirectory(cwd)) {
				return "ERROR: not a folder: " + cwd;
			}
			String argument = ToolText.isBlank(target) ? null : target.strip();
			if (argument != null && (!SAFE_ARGUMENT.matcher(argument).matches() || argument.startsWith("-"))) {
				return "ERROR: give a plain commit ID, branch or relative file path.";
			}
			List<String> command = new ArrayList<>(HARDENED);
			switch (action.strip().toLowerCase(Locale.ROOT)) {
				case "status" -> command.addAll(List.of("status", "--short", "--branch"));
				case "diff" -> {
					command.addAll(List.of("diff", "--no-ext-diff", "--no-textconv", "--stat", "--patch"));
					if (Boolean.TRUE.equals(staged)) {
						command.add("--cached");
					}
					if (argument != null) {
						command.addAll(List.of("--", argument));
					}
				}
				case "log" -> {
					int commits = count == null ? 15 : Math.clamp(count, 1, 50);
					command.addAll(List.of("log", "-n", Integer.toString(commits), "--date=short",
							"--pretty=format:%h %ad %an  %s"));
					if (argument != null) {
						command.addAll(List.of("--", argument));
					}
				}
				case "branches" -> command.addAll(List.of("branch", "--all", "--verbose", "--no-abbrev"));
				case "show" -> command.addAll(List.of("show", "--no-ext-diff", "--no-textconv", "--stat", "--patch",
						argument == null ? "HEAD" : argument, "--"));
				default -> {
					return "ERROR: unknown action. Use status, diff, log, branches or show.";
				}
			}
			ToolText.announce("Checked", "git " + action.strip() + " in " + cwd);
			SystemTools.Exec result = SystemTools.run(command, cwd, TIMEOUT, MAX_OUTPUT_CHARS);
			if (result.timedOut()) {
				return "ERROR: git did not finish within 20 seconds.";
			}
			String output = result.output().isBlank() ? emptyMessage(action) : result.output();
			return (result.exitCode() == 0 ? "" : "ERROR: git exited with " + result.exitCode() + "\n")
					+ output;
		} catch (InterruptedException exception) {
			Thread.currentThread().interrupt();
			return "ERROR: interrupted.";
		} catch (Exception exception) {
			return ToolText.error(exception);
		}
	}

	private static String emptyMessage(String action) {
		return switch (action.strip().toLowerCase(Locale.ROOT)) {
			case "diff" -> "No changes.";
			case "log" -> "No commits.";
			default -> "(no output)";
		};
	}
}
