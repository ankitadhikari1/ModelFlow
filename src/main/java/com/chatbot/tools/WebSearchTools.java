package com.chatbot.tools;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/** Internet search through the Brave Search API. Read-only, so no user approval is needed. */
@Component
public class WebSearchTools {

	private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
	private final ObjectMapper json = new ObjectMapper();
	private final String apiKey;

	public WebSearchTools(@Value("${agent.web.brave-api-key:}") String apiKey) {
		this.apiKey = apiKey;
	}

	boolean isConfigured() {
		return !ToolText.isBlank(apiKey);
	}

	@Tool(description = "Search the internet for current or outside information: news, prices, recent events, "
			+ "or facts you are not sure of. Returns titles, URLs and snippets. Cite the URLs in your answer.")
	public String webSearch(@ToolParam(description = "Search query, such as 'weather in Pune today'") String query) {
		if (ToolText.isBlank(query)) {
			return "ERROR: give a search query.";
		}
		if (!isConfigured()) {
			return "ERROR: web search is not configured. Set the BRAVE_API_KEY environment variable.";
		}
		ToolText.announce("Searched", "web for \"" + query + "\"");
		try {
			URI uri = URI.create("https://api.search.brave.com/res/v1/web/search?count=5&q="
					+ URLEncoder.encode(query, StandardCharsets.UTF_8));
			HttpRequest request = HttpRequest.newBuilder(uri)
					.timeout(Duration.ofSeconds(15))
					.header("Accept", "application/json")
					.header("X-Subscription-Token", apiKey)
					.GET().build();
			HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
			if (response.statusCode() != 200) {
				return "ERROR: search failed with HTTP " + response.statusCode();
			}
			StringBuilder out = new StringBuilder();
			for (JsonNode result : json.readTree(response.body()).path("web").path("results")) {
				out.append("- ").append(result.path("title").asText()).append('\n')
						.append("  ").append(result.path("url").asText()).append('\n')
						.append("  ").append(result.path("description").asText()).append('\n');
			}
			return out.isEmpty() ? "No results." : ToolText.truncate(out.toString(), ToolText.MAX_OUTPUT_CHARS);
		} catch (Exception exception) {
			return ToolText.error(exception);
		}
	}
}
