package com.chatbot.tools;

import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Turns an HTML page into readable plain text for the model. Dependency-free and deliberately simple. */
final class HtmlText {

	private static final Pattern TITLE = Pattern.compile("(?is)<title[^>]*>(.*?)</title>");
	private static final Pattern COMMENTS = Pattern.compile("(?s)<!--.*?-->");
	private static final Pattern INVISIBLE = Pattern.compile(
			"(?is)<(script|style|noscript|svg|template|iframe|head|canvas|form)\\b[^>]*>.*?</\\1\\s*>");
	private static final Pattern PAGE_CHROME = Pattern.compile("(?is)<(nav|footer|aside)\\b[^>]*>.*?</\\1\\s*>");
	private static final Pattern LINK = Pattern.compile("(?is)<a\\b[^>]*?href\\s*=\\s*[\"']([^\"'#][^\"']*)[\"'][^>]*>(.*?)</a\\s*>");
	private static final Pattern HEADING = Pattern.compile("(?is)<h([1-6])\\b[^>]*>(.*?)</h\\1\\s*>");
	private static final Pattern LIST_ITEM = Pattern.compile("(?i)<li\\b[^>]*>");
	private static final Pattern BLOCK = Pattern.compile(
			"(?i)</?(p|div|section|article|main|header|br|tr|table|ul|ol|pre|blockquote|dl|dt|dd|hr|figure|figcaption)\\b[^>]*>");
	private static final Pattern CELL = Pattern.compile("(?i)</t[dh]\\s*>");
	private static final Pattern TAG = Pattern.compile("(?s)<[^>]*>");
	private static final Pattern ENTITY = Pattern.compile("&(#[0-9]{1,7}|#[xX][0-9a-fA-F]{1,6}|[a-zA-Z]{2,8});");
	private static final Pattern SPACES = Pattern.compile("[ \\t\\x0B\\f\\u00A0]+");
	private static final Pattern BLANK_LINES = Pattern.compile("\\n\\s*\\n(\\s*\\n)+");
	private static final Map<String, String> NAMED = Map.ofEntries(Map.entry("amp", "&"), Map.entry("lt", "<"),
			Map.entry("gt", ">"), Map.entry("quot", "\""), Map.entry("apos", "'"), Map.entry("nbsp", " "),
			Map.entry("ndash", "–"), Map.entry("mdash", "—"), Map.entry("hellip", "…"), Map.entry("copy", "©"),
			Map.entry("reg", "®"), Map.entry("trade", "™"), Map.entry("rsquo", "’"), Map.entry("lsquo", "‘"),
			Map.entry("rdquo", "”"), Map.entry("ldquo", "“"), Map.entry("bull", "•"), Map.entry("middot", "·"),
			Map.entry("times", "×"), Map.entry("euro", "€"), Map.entry("pound", "£"), Map.entry("rarr", "→"));

	private HtmlText() {
	}

	static String title(String html) {
		Matcher matcher = TITLE.matcher(html);
		return matcher.find() ? clean(decode(TAG.matcher(matcher.group(1)).replaceAll(""))).strip() : "";
	}

	static String toText(String html) {
		String text = COMMENTS.matcher(html).replaceAll(" ");
		text = INVISIBLE.matcher(text).replaceAll(" ");
		String withoutChrome = PAGE_CHROME.matcher(text).replaceAll(" ");
		// Some pages put everything in <nav>; keep it rather than return nothing.
		if (!TAG.matcher(withoutChrome).replaceAll("").isBlank()) {
			text = withoutChrome;
		}
		text = HEADING.matcher(text).replaceAll(match -> Matcher.quoteReplacement(
				"\n\n" + "#".repeat(Integer.parseInt(match.group(1))) + " " + match.group(2) + "\n"));
		text = LINK.matcher(text).replaceAll(match -> {
			String label = TAG.matcher(match.group(2)).replaceAll("").strip();
			String href = match.group(1).strip();
			boolean useful = !label.isEmpty() && href.startsWith("http") && !label.equals(href);
			return Matcher.quoteReplacement(useful ? label + " (" + href + ")" : label);
		});
		text = LIST_ITEM.matcher(text).replaceAll("\n- ");
		text = CELL.matcher(text).replaceAll(" | ");
		text = BLOCK.matcher(text).replaceAll("\n");
		text = TAG.matcher(text).replaceAll("");
		return clean(decode(text)).strip();
	}

	private static String clean(String text) {
		String compact = SPACES.matcher(text.replace("\r", "")).replaceAll(" ");
		compact = compact.lines().map(String::strip).reduce(new StringBuilder(),
				(out, line) -> out.append(line).append('\n'), StringBuilder::append).toString();
		return BLANK_LINES.matcher(compact).replaceAll("\n\n");
	}

	static String decode(String text) {
		return ENTITY.matcher(text).replaceAll(match -> {
			String entity = match.group(1);
			try {
				if (entity.startsWith("#x") || entity.startsWith("#X")) {
					return Matcher.quoteReplacement(Character.toString(Integer.parseInt(entity.substring(2), 16)));
				}
				if (entity.startsWith("#")) {
					return Matcher.quoteReplacement(Character.toString(Integer.parseInt(entity.substring(1))));
				}
			} catch (IllegalArgumentException invalid) {
				return Matcher.quoteReplacement(match.group());
			}
			return Matcher.quoteReplacement(NAMED.getOrDefault(entity.toLowerCase(java.util.Locale.ROOT), match.group()));
		});
	}
}
