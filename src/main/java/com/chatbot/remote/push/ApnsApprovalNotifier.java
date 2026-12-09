package com.chatbot.remote.push;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import com.chatbot.remote.push.PushDevices.Device;
import com.chatbot.service.ApprovalService;
import com.chatbot.service.ApprovalService.Approval;
import com.chatbot.service.ApprovalService.ApprovalRequested;

import jakarta.annotation.PreDestroy;

@Component
@Profile("remote")
@ConditionalOnProperty(prefix = "chatbot.remote.apns", name = "enabled", havingValue = "true")
class ApnsApprovalNotifier {

	private static final Logger log = LoggerFactory.getLogger(ApnsApprovalNotifier.class);
	private final ApprovalService approvals;
	private final PushDevices devices;
	private final HttpClient client;
	private final ApnsCredentials credentials;
	private final String endpoint;
	private final String topic;

	@Autowired
	ApnsApprovalNotifier(ApprovalService approvals, PushDevices devices,
			@Value("${chatbot.remote.apns.team-id}") String teamId,
			@Value("${chatbot.remote.apns.key-id}") String keyId,
			@Value("${chatbot.remote.apns.key-file}") String keyFile,
			@Value("${chatbot.remote.apns.topic}") String topic,
			@Value("${chatbot.remote.apns.environment}") String environment) throws IOException, GeneralSecurityException {
		this(approvals, devices, credentials(teamId, keyId, keyFile), topic, environment,
				HttpClient.newBuilder().version(HttpClient.Version.HTTP_2).connectTimeout(Duration.ofSeconds(5)).build());
	}

	ApnsApprovalNotifier(ApprovalService approvals, PushDevices devices, ApnsCredentials credentials, String topic,
			String environment, HttpClient client) {
		if (!topic.matches("[A-Za-z0-9.-]{1,255}")) {
			throw new IllegalArgumentException("Set the APNs topic to the app bundle ID");
		}
		this.endpoint = switch (environment) {
			case "sandbox" -> "https://api.sandbox.push.apple.com";
			case "production" -> "https://api.push.apple.com";
			default -> throw new IllegalArgumentException("APNs environment must be sandbox or production");
		};
		this.approvals = approvals;
		this.devices = devices;
		this.topic = topic;
		this.credentials = credentials;
		this.client = client;
	}

	private static ApnsCredentials credentials(String teamId, String keyId, String keyFile)
			throws IOException, GeneralSecurityException {
		if (keyFile.isBlank()) {
			throw new IllegalArgumentException("Set the APNs .p8 key file");
		}
		return new ApnsCredentials(teamId, keyId, Path.of(keyFile));
	}

	@EventListener
	void approvalRequested(ApprovalRequested event) {
		Thread.startVirtualThread(() -> {
			for (Device device : devices.list()) {
				send(event.approval(), device, true);
			}
		});
	}

	private void send(Approval approval, Device device, boolean retry) {
		if (!approvals.isPending(approval.id())) {
			return;
		}
		try {
			HttpRequest request = HttpRequest.newBuilder(URI.create(endpoint + "/3/device/" + device.token()))
					.timeout(Duration.ofSeconds(10))
					.header("authorization", "bearer " + credentials.token(Instant.now()))
					.header("content-type", "application/json")
					.header("apns-topic", topic)
					.header("apns-push-type", "alert")
					.header("apns-priority", "10")
					.header("apns-expiration", Long.toString(approval.expiresAt().getEpochSecond()))
					.header("apns-collapse-id", approval.id().toString())
					.POST(HttpRequest.BodyPublishers.ofByteArray(ApprovalNotification.payload(approval, device.encryptionKey())))
					.build();
			client.sendAsync(request, HttpResponse.BodyHandlers.discarding()).whenComplete((response, error) -> {
				if (error != null || response.statusCode() == 500 || response.statusCode() == 503) {
					if (retry) {
						CompletableFuture.delayedExecutor(1, TimeUnit.SECONDS).execute(() -> send(approval, device, false));
					} else {
						log.warn("Could not deliver ModelFlow approval {} through APNs", approval.id());
					}
				} else if (response.statusCode() == 410) {
					removeExpiredDevice(device);
				} else if (response.statusCode() != 200) {
					log.warn("APNs returned HTTP {} for ModelFlow approval {}", response.statusCode(), approval.id());
				}
			});
		} catch (IOException | GeneralSecurityException | RuntimeException exception) {
			log.warn("Could not prepare the APNs notification for approval {}", approval.id());
		}
	}

	private void removeExpiredDevice(Device device) {
		try {
			devices.removeIfCurrent(device);
		} catch (IOException exception) {
			log.warn("Could not remove an inactive APNs device");
		}
	}

	@PreDestroy
	void close() {
		client.shutdownNow();
	}
}
