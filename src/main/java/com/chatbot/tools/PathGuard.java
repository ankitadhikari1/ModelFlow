package com.chatbot.tools;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Decides which paths the file and system tools may touch.
 *
 * Paths are resolved to their real location (symlinks followed), so a link inside an allowed
 * folder cannot be used to reach something outside it. Relative paths are relative to the home
 * folder.
 */
@Component
public class PathGuard {

	/** Folders that are never touched, even inside an allowed root. */
	static final Set<String> PROTECTED_NAMES = Set.of(".ssh", ".gnupg", ".aws", "Keychains", ".azure", ".kube",
			".docker", ".password-store", ".netrc", ".pgpass", ".git-credentials", "Credentials", "Protect");

	/** Case-insensitive, because macOS and Windows file systems are. */
	static boolean isProtected(String name) {
		return PROTECTED_NAMES.stream().anyMatch(name::equalsIgnoreCase);
	}

	private final String home = System.getProperty("user.home");
	private final List<Path> roots;

	public PathGuard(@Value("${agent.tools.allowed-roots:${user.home}}") String rootsSpec) {
		this.roots = Arrays.stream(rootsSpec.split(","))
				.map(String::trim)
				.filter(s -> !s.isEmpty())
				.map(s -> realish(resolve(s)))
				.toList();
	}

	public List<Path> roots() {
		return roots;
	}

	/** Returns the real absolute path if the tools may use it. Throws otherwise. */
	public Path check(String input) {
		if (input == null || input.isBlank()) {
			throw new IllegalArgumentException("No path was given.");
		}
		Path real = realish(resolve(input));
		for (Path root : roots) {
			if (real.startsWith(root)) {
				for (Path part : root.relativize(real)) {
					if (isProtected(part.toString())) {
						throw new IllegalArgumentException("Access to " + real + " is blocked (protected folder).");
					}
				}
				return real;
			}
		}
		throw new IllegalArgumentException("Path is outside the allowed folders: " + real + ". Allowed: " + roots);
	}

	/** Expands "~" and makes the path absolute. Does not check permissions. */
	Path resolve(String input) {
		String s = input.trim();
		if (s.equals("~")) {
			s = home;
		} else if (s.startsWith("~/") || s.startsWith("~\\")) {
			s = Path.of(home, s.substring(2)).toString();
		}
		Path p = Path.of(s);
		return (p.isAbsolute() ? p : Path.of(home).resolve(p)).toAbsolutePath().normalize();
	}

	/**
	 * Resolves symlinks for the part of the path that exists. Missing tail segments (a file about
	 * to be created) are kept as written.
	 */
	static Path realish(Path absolute) {
		Path existing = absolute;
		while (Files.notExists(existing, java.nio.file.LinkOption.NOFOLLOW_LINKS) && existing.getParent() != null) {
			existing = existing.getParent();
		}
		try {
			return existing.toRealPath().resolve(existing.relativize(absolute)).normalize();
		} catch (IOException exception) {
			throw new IllegalArgumentException("Cannot resolve path: " + absolute, exception);
		}
	}
}
