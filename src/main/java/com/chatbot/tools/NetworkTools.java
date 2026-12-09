package com.chatbot.tools;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

import com.chatbot.service.FileChange.Kind;

@Component
public final class NetworkTools {

	private static final int MAX_REQUEST_BYTES = 64 * 1024;
	private static final int MAX_RESPONSE_BYTES = 128 * 1024;
	private static final int MAX_DOWNLOAD_BYTES = 50 * 1024 * 1024;
	private static final Set<String> METHODS = Set.of("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS");

	private final PathGuard guard;
	private final ActionConfirmer confirmer;
	private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
			.followRedirects(HttpClient.Redirect.NEVER).build();

	public NetworkTools(PathGuard guard, ActionConfirmer confirmer) {
		this.guard = guard;
		this.confirmer = confirmer;
	}

	@Tool(description = "Send an HTTP or HTTPS API request after approval. Returns status and a bounded UTF-8 response.")
	public String sendRequest(
			@ToolParam(description = "HTTP method such as GET or POST") String method,
			@ToolParam(description = "Absolute HTTP or HTTPS URL") String url,
			@ToolParam(description = "Request headers", required = false) Map<String, String> headers,
			@ToolParam(description = "Optional UTF-8 request body", required = false) String body) {
		try {
			String verb = method.strip().toUpperCase(Locale.ROOT);
			if (!METHODS.contains(verb)) {
				return "ERROR: unsupported HTTP method.";
			}
			byte[] payload = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
			if (payload.length > MAX_REQUEST_BYTES) {
				return "ERROR: request body exceeds 64 KiB.";
			}
			var builder = HttpRequest.newBuilder(httpUri(url)).method(verb, payload.length == 0
					? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(payload));
			if (headers != null) {
				headers.forEach(builder::header);
			}
			HttpRequest request = builder.build();
			String details = headers == null || headers.isEmpty() ? "" : " with headers " + headers.keySet();
			if (!confirmer.confirm("Send " + verb + " to " + request.uri() + details
					+ (payload.length == 0 ? "" : " and a " + payload.length + "-byte body: "
							+ ToolText.truncate(body, 500)))) {
				return "Cancelled by the user. The request was not sent.";
			}
			var output = new ByteArrayOutputStream();
			var response = exchange(request, output, MAX_RESPONSE_BYTES, false);
			String location = response.headers().firstValue("Location").map(value -> "\nLocation: " + value).orElse("");
			return ToolText.truncate("HTTP " + response.statusCode() + location + "\n"
					+ output.toString(StandardCharsets.UTF_8), ToolText.MAX_OUTPUT_CHARS);
		} catch (InterruptedException exception) {
			Thread.currentThread().interrupt();
			return "ERROR: HTTP request interrupted.";
		} catch (Exception exception) {
			return ToolText.error(exception);
		}
	}

	@Tool(description = "Download a file over HTTP(S) to a new allowed path after approval. Maximum size is 50 MiB.")
	public String downloadFile(
			@ToolParam(description = "Absolute HTTP or HTTPS download URL") String url,
			@ToolParam(description = "Destination file path, including file name") String destination) {
		Path temporary = null;
		try {
			HttpRequest request = HttpRequest.newBuilder(httpUri(url)).GET().build();
			Path target = guard.check(destination);
			if (Files.exists(guard.resolve(destination), LinkOption.NOFOLLOW_LINKS) || Files.exists(target)) {
				return "ERROR: destination already exists: " + target;
			}
			if (!confirmer.confirm("Download " + request.uri() + " to " + target + "?")) {
				return "Cancelled by the user. The download was not started.";
			}
			Files.createDirectories(target.getParent());
			temporary = Files.createTempFile(target.getParent(), ".download-", ".part");
			try (var output = Files.newOutputStream(temporary)) {
				var response = exchange(request, output, MAX_DOWNLOAD_BYTES, true);
				if (response.statusCode() / 100 != 2 || response.statusCode() == 206) {
					return "ERROR: download returned HTTP " + response.statusCode()
							+ response.headers().firstValue("Location").map(value -> " (Location: " + value + ")").orElse("") + ".";
				}
			}
			if (Thread.currentThread().isInterrupted()) {
				return "ERROR: download interrupted.";
			}
			long size = Files.size(temporary);
			Files.move(temporary, target);
			temporary = null;
			FileChanges.record(target, Kind.CREATED, "", FileChanges.readForDiff(target));
			return "Downloaded " + size + " bytes to " + target + ".";
		} catch (InterruptedException exception) {
			Thread.currentThread().interrupt();
			return "ERROR: download interrupted.";
		} catch (Exception exception) {
			return ToolText.error(exception);
		} finally {
			if (temporary != null) {
				try {
					Files.deleteIfExists(temporary);
				} catch (IOException exception) {
					temporary.toFile().deleteOnExit();
				}
			}
		}
	}

	private HttpResponse<Void> exchange(HttpRequest request, OutputStream output, int limit, boolean download)
			throws IOException, InterruptedException {
		var pending = client.sendAsync(request, response -> {
			int status = response.statusCode();
			if (download && (status / 100 != 2 || status == 206)) {
				return HttpResponse.BodySubscribers.discarding();
			}
			return HttpResponse.BodySubscribers.ofByteArrayConsumer(new Consumer<>() {
				private int remaining = limit;

				@Override
				public void accept(Optional<byte[]> chunk) {
					if (chunk.isEmpty()) {
						return;
					}
					byte[] bytes = chunk.get();
					try {
						if (bytes.length > remaining) {
							throw new IOException("HTTP response exceeds " + limit + " bytes.");
						}
						output.write(bytes);
						remaining -= bytes.length;
					} catch (IOException exception) {
						throw new UncheckedIOException(exception);
					}
				}
			});
		});
		try {
			return pending.get(download ? 120 : 30, TimeUnit.SECONDS);
		} catch (TimeoutException exception) {
			pending.cancel(true);
			throw new IOException("HTTP operation timed out.", exception);
		} catch (InterruptedException exception) {
			pending.cancel(true);
			throw exception;
		} catch (ExecutionException exception) {
			throw new IOException(exception.getCause().getMessage(), exception.getCause());
		}
	}

	private static URI httpUri(String url) {
		URI uri = URI.create(url);
		if (!("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))
				|| uri.getHost() == null || uri.getUserInfo() != null || uri.getFragment() != null) {
			throw new IllegalArgumentException("Give an absolute HTTP(S) URL without user credentials or a fragment.");
		}
		return uri;
	}
}
