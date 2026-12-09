package com.chatbot.router;

import java.util.Locale;
import java.util.regex.Pattern;

/** A direct model instruction applies to this turn. Keep the original message in the transcript. */
public record TurnModelRequest(ModelType model, String task) {
	private static final String DIRECTIVE = "(?:please +)?(?:use|switch to) +(?:the +|a +)?"
			+ "(?<tier>strong cloud|fast cloud|cloud|local) +model";
	private static final Pattern PREFIX = Pattern.compile("^" + DIRECTIVE
			+ "(?:[.! ]*$|(?: *[:,;] *| +(?:and|to) +)(?<task>.+)$)", Pattern.CASE_INSENSITIVE);
	private static final Pattern SUFFIX = Pattern.compile("^(?<task>.+?)(?<separator> *[,;.!] *| +)" + DIRECTIVE + "[.! ]*$",
			Pattern.CASE_INSENSITIVE);
	private static final Pattern ACTION = Pattern.compile(
			"^(?:please +)?(?:fix|repair|retry|continue|debug|build|create|make|update|change|write|try again|"
			+ "still (?:not|broken|failing)|it(?:'s| is) still)\\b", Pattern.CASE_INSENSITIVE);
	private static final Pattern REPAIR_SHORTHAND = Pattern.compile(
			"(?:still (?:not (?:fix|fixed|working)|broken|failing)|fix (?:it|this|that)|try again|retry|continue)",
			Pattern.CASE_INSENSITIVE);
	private static final Pattern NEGATED = Pattern.compile("\\b(?:never|not|don't|don’t|do not)\\s*$",
			Pattern.CASE_INSENSITIVE);

	public static TurnModelRequest parse(String message) {
		String text = message.strip();
		// Restrict the colloquial suffix form to short action requests, not examples, code, or questions.
		if (text.length() <= 400 && !text.contains("\n") && !text.contains("`") && !text.contains("\"")
				&& !text.contains("?")) {
			var match = PREFIX.matcher(text);
			if (!match.matches()) {
				match = SUFFIX.matcher(text);
				if (!match.matches() || !ACTION.matcher(match.group("task")).find()
						|| (match.group("separator").isBlank() && !REPAIR_SHORTHAND.matcher(match.group("task")).matches())
						|| NEGATED.matcher(match.group("task")).find()) {
					return new TurnModelRequest(null, message);
				}
			}
			ModelType model = switch (match.group("tier").toLowerCase(Locale.ROOT)) {
				case "local" -> ModelType.LOCAL;
				case "fast cloud" -> ModelType.CLOUD_FAST;
				default -> ModelType.CLOUD_STRONG;
			};
			String task = match.group("task");
			return new TurnModelRequest(model, task == null ? "" : task.strip());
		}
		return new TurnModelRequest(null, message);
	}
}
