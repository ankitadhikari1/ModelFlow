package com.chatbot.remote.push;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import com.chatbot.service.ApprovalService.Approval;
import com.fasterxml.jackson.databind.ObjectMapper;

final class ApprovalNotification {

	static final String REVIEW_CATEGORY = "MODELFLOW_REVIEW_APPROVAL";
	private static final ObjectMapper JSON = new ObjectMapper();
	private static final SecureRandom RANDOM = new SecureRandom();
	private static final int MAX_INLINE_CODE_POINTS = 180;

	private ApprovalNotification() {
	}

	static byte[] payload(Approval approval, String encryptionKey) throws GeneralSecurityException, IOException {
		Map<String, Object> aps = new LinkedHashMap<>();
		aps.put("alert", Map.of("title", "ModelFlow approval", "body", "Open ModelFlow to review the requested action."));
		aps.put("category", REVIEW_CATEGORY);
		aps.put("thread-id", "modelflow-approvals");
		aps.put("sound", "default");
		Map<String, Object> body = new LinkedHashMap<>();
		body.put("aps", aps);
		body.put("approvalId", approval.id().toString());
		body.put("expiresAt", approval.expiresAt().getEpochSecond());

		String action = approval.action();
		if (!action.isBlank() && action.codePointCount(0, action.length()) <= MAX_INLINE_CODE_POINTS
				&& action.codePoints().noneMatch(ApprovalNotification::obscuresPreview)) {
			byte[] nonce = new byte[12];
			RANDOM.nextBytes(nonce);
			Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
			cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(Base64.getDecoder().decode(encryptionKey), "AES"),
					new GCMParameterSpec(128, nonce));
			cipher.updateAAD(approval.id().toString().getBytes(StandardCharsets.UTF_8));
			byte[] ciphertext = cipher.doFinal(action.getBytes(StandardCharsets.UTF_8));
			byte[] sealed = new byte[nonce.length + ciphertext.length];
			System.arraycopy(nonce, 0, sealed, 0, nonce.length);
			System.arraycopy(ciphertext, 0, sealed, nonce.length, ciphertext.length);
			aps.put("mutable-content", 1);
			body.put("sealedAction", Base64.getEncoder().encodeToString(sealed));
		}
		return JSON.writeValueAsBytes(body);
	}

	private static boolean obscuresPreview(int codePoint) {
		int type = Character.getType(codePoint);
		return Character.isISOControl(codePoint) || type == Character.FORMAT || type == Character.LINE_SEPARATOR
				|| type == Character.PARAGRAPH_SEPARATOR;
	}
}
