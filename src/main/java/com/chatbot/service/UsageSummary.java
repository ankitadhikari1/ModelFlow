package com.chatbot.service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.chatbot.router.ModelType;

public record UsageSummary(int sessions, long requests, long requestsWithoutUsage, int unreadableSessions,
		TokenTotals totals, List<ModelBreakdown> models) {

	static UsageSummary of(int sessions, long requests, long requestsWithoutUsage, int unreadableSessions,
			List<ModelUsage> usage) {
		Map<ModelKey, List<ModelUsage>> byModel = new LinkedHashMap<>();
		for (ModelUsage stream : usage) {
			String name = stream.model() == null ? "" : stream.model().strip();
			byModel.computeIfAbsent(new ModelKey(stream.tier(), name), key -> new ArrayList<>()).add(stream);
		}
		List<ModelBreakdown> models = byModel.entrySet().stream()
				.map(entry -> new ModelBreakdown(entry.getKey().tier(), entry.getKey().name(),
						TokenTotals.from(entry.getValue())))
				.sorted(Comparator.<ModelBreakdown>comparingLong(model -> model.totals().totalTokens()).reversed()
						.thenComparing(ModelBreakdown::model).thenComparing(ModelBreakdown::tier))
				.toList();
		return new UsageSummary(sessions, requests, requestsWithoutUsage, unreadableSessions,
				TokenTotals.from(usage), models);
	}

	private record ModelKey(ModelType tier, String name) {
	}

	public record ModelBreakdown(ModelType tier, String model, TokenTotals totals) {
	}

	public record TokenTotals(long inputTokens, long outputTokens, long totalTokens,
			int streams, int streamsWithoutCounts, int incompleteStreams) {

		public static TokenTotals from(List<ModelUsage> usage) {
			long input = 0;
			long output = 0;
			long total = 0;
			int missing = 0;
			int incomplete = 0;
			for (ModelUsage stream : usage) {
				input += stream.inputTokens();
				output += stream.outputTokens();
				total += stream.totalTokens();
				if (!stream.hasCounts()) {
					missing++;
				}
				if (!stream.completed()) {
					incomplete++;
				}
			}
			return new TokenTotals(input, output, total, usage.size(), missing, incomplete);
		}

		public boolean hasCounts() {
			return streams > streamsWithoutCounts;
		}

		public boolean partial() {
			return incompleteStreams > 0 || streamsWithoutCounts > 0;
		}
	}
}
