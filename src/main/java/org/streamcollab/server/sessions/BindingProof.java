package org.streamcollab.server.sessions;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * UDP endpoint binding proof.
 *
 * <pre>
 * proof = base64url( HMAC-SHA256( bind_key, "streamcollab-bind-v1\n" + session_id + "\n" + nonce ) )
 * </pre>
 *
 * {@code bind_key} is a per-session secret delivered only over verified TLS in LOGIN_OK. A source
 * address or a claimed session ID alone is never sufficient to bind (task_assignment.md 5.5).
 * Each nonce may be used once per session, so a captured UDP_BIND cannot be replayed from
 * another endpoint.
 */
public final class BindingProof {
    public static final String CONTEXT = "streamcollab-bind-v1";
    private static final Pattern NONCE = Pattern.compile("[A-Za-z0-9_-]{16,64}");
    private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder B64D = Base64.getUrlDecoder();

    private BindingProof() {
    }

    public static boolean validNonce(String nonce) {
        return nonce != null && NONCE.matcher(nonce).matches();
    }

    /** Computes the proof; used by clients and tests. */
    public static String compute(byte[] bindKey, String sessionId, String nonce) {
        return B64.encodeToString(mac(bindKey, sessionId, nonce));
    }

    /** Constant-time verification. Returns false for any malformed input. */
    public static boolean verify(byte[] bindKey, String sessionId, String nonce, String proof) {
        if (proof == null || proof.length() > 128 || !validNonce(nonce)) {
            return false;
        }
        byte[] given;
        try {
            given = B64D.decode(proof);
        } catch (IllegalArgumentException e) {
            return false;
        }
        return MessageDigest.isEqual(mac(bindKey, sessionId, nonce), given);
    }

    private static byte[] mac(byte[] key, String sessionId, String nonce) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            String input = CONTEXT + "\n" + sessionId + "\n" + nonce;
            return mac.doFinal(input.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        }
    }
}
