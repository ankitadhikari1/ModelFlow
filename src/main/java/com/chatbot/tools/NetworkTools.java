package com.chatbot.tools;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.Inet6Address;
import java.net.InetAddress;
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
import java.util.concurrent.ConcurrentHashMap;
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
	private static final int MAX_PAGE_BYTES = 1024 * 1024;
	private static final int MAX_PAGE_CHARS = 10_000;
	private static final int MAX_REDIRECTS = 5;
	private static final Set<String> METHODS = Set.of("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS");

	private final PathGuard guard;
	private final ActionConfirmer confirmer;
	private final Set<String> approvedHosts = ConcurrentHashMap.newKeySet();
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

	@Tool(description = "Read a public web page and return its title and readable text (HTML is converted to text). "
			+ "Use it after webSearch to read a result, or for a URL the user gives. The first page from each site "
			+ "needs approval. Long pages are returned in parts: pass startChar to continue.")
	public String fetchWebPage(
			@ToolParam(description = "Absolute http or https URL") String url,
			@ToolParam(description = "Character offset to continue from, as given by a previous call. Default 0.",
					required = false) Integer startChar) {
		try {
			URI uri = httpUri(url == null ? "" : url.strip());
			int offset = startChar == null ? 0 : Math.max(0, startChar);
			HttpResponse<Void> response = null;
			var body = new ByteArrayOutputStream();
			for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
				requirePublicHost(uri);
				if (!approvedHosts.contains(siteOf(uri)) && !confirmer.confirm("Allow reading web pages from "
						+ siteOf(uri) + " (" + uri + ")? Approval lasts until ModelFlow restarts.")) {
					return "Cancelled by the user. " + uri + " was not read.";
				}
				approvedHosts.add(siteOf(uri));
				body.reset();
				HttpRequest request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(30))
						.header("Accept", "text/html,application/xhtml+xml,text/plain,application/json;q=0.9,*/*;q=0.5")
						.header("User-Agent", "ModelFlow/1.0 (+page reader)").GET().build();
				response = exchange(request, body, MAX_PAGE_BYTES, false, true);
				int status = response.statusCode();
				var location = response.headers().firstValue("Location");
				if (status / 100 == 3 && location.isPresent()) {
					uri = httpUri(uri.resolve(location.get().strip()).toString());
					continue;
				}
				break;
			}
			if (response == null || response.statusCode() / 100 == 3) {
				return "ERROR: too many redirects.";
			}
			if (response.statusCode() / 100 != 2) {
				return "ERROR: " + uri + " returned HTTP " + response.statusCode() + ".";
			}
			String type = response.headers().firstValue("Content-Type").orElse("text/html").toLowerCase(Locale.ROOT);
			if (!(type.startsWith("text/") || type.contains("json") || type.contains("xml"))) {
				return "ERROR: " + uri + " is not a text page (" + type + "). Use downloadFile to save it.";
			}
			String raw = body.toString(StandardCharsets.UTF_8);
			boolean html = type.contains("html") || (!type.contains("json") && raw.stripLeading().startsWith("<"));
			String title = html ? HtmlText.title(raw) : "";
			String text = html ? HtmlText.toText(raw) : raw.strip();
			ToolText.announce("Read", uri.toString());
			if (offset >= text.length()) {
				return offset == 0 ? "The page at " + uri + " has no readable text." : "No more text: the page has "
						+ text.length() + " characters.";
			}
			int end = Math.min(text.length(), offset + MAX_PAGE_CHARS);
			StringBuilder out = new StringBuilder("URL: ").append(uri).append('\n');
			if (!title.isEmpty()) {
				out.append("Title: ").append(title).append('\n');
			}
			out.append('\n').append(text, offset, end);
			if (end < text.length()) {
				out.append("\n\n[Showing characters ").append(offset).append('-').append(end).append(" of ")
						.append(text.length()).append(". Call fetchWebPage with startChar=").append(end)
						.append(" for more.]");
			}
			return out.toString();
		} catch (InterruptedException exception) {
			Thread.currentThread().interrupt();
			return "ERROR: page request interrupted.";
		} catch (Exception exception) {
			return ToolText.error(exception);
		}
	}

	/** Host plus port, so approval for one site does not cover another port on it. */
	private static String siteOf(URI uri) {
		return uri.getHost().toLowerCase(Locale.ROOT) + (uri.getPort() == -1 ? "" : ":" + uri.getPort());
	}

	/** Page reading needs no per-request approval, so it must not reach this machine or the local network. */
	static void requirePublicHost(URI uri) throws IOException {
		for (InetAddress address : InetAddress.getAllByName(uri.getHost())) {
			if (!isPublic(address)) {
				throw new IOException("fetchWebPage only reads public internet sites; " + uri.getHost()
						+ " is a local or private address. Use sendRequest for local services.");
			}
		}
	}

	static boolean isPublic(InetAddress address) {
		if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
				|| address.isSiteLocalAddress() || address.isMulticastAddress()) {
			return false;
		}
		byte[] bytes = address.getAddress();
		if (bytes.length == 4) {
			int first = bytes[0] & 0xff;
			int second = bytes[1] & 0xff;
			// 0/8, 100.64/10 (carrier-grade NAT, Tailscale), 198.18/15 (benchmarking), 240/4 (reserved).
			return first != 0 && !(first == 100 && second >= 64 && second < 128)
					&& !(first == 198 && (second == 18 || second == 19)) && first < 240;
		}
		// IPv6 unique local addresses fc00::/7, and IPv4-mapped forms of private addresses.
		if ((bytes[0] & 0xfe) == 0xfc) {
			return false;
		}
		if (address instanceof Inet6Address && isMappedIpv4(bytes)) {
			try {
				return isPublic(InetAddress.getByAddress(java.util.Arrays.copyOfRange(bytes, 12, 16)));
			} catch (IOException exception) {
				return false;
			}
		}
		return true;
	}

	private static boolean isMappedIpv4(byte[] bytes) {
		for (int i = 0; i < 10; i++) {
			if (bytes[i] != 0) {
				return false;
			}
		}
		return (bytes[10] & 0xff) == 0xff && (bytes[11] & 0xff) == 0xff;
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
		return exchange(request, output, limit, download, false);
	}

	/** With {@code truncate}, bytes past the limit are dropped instead of failing the request. */
	private HttpResponse<Void> exchange(HttpRequest request, OutputStream output, int limit, boolean download,
			boolean truncate) throws IOException, InterruptedException {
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
							if (!truncate) {
								throw new IOException("HTTP response exceeds " + limit + " bytes.");
							}
							bytes = java.util.Arrays.copyOf(bytes, remaining);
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
