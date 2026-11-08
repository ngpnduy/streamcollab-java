package org.streamcollab.server.auth;

import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

/**
 * Salted password hashing with the JDK's PBKDF2-HMAC-SHA256 (decision D09).
 *
 * <p>Encoded form: {@code pbkdf2-sha256$<iterations>$<salt b64url>$<hash b64url>}, with a 16-byte
 * random salt per account and a 32-byte derived key. The iteration count is stored with each hash
 * so it can be raised later without invalidating existing accounts.
 */
public final class PasswordHasher {
    public static final String SCHEME = "pbkdf2-sha256";
    /** OWASP 2023 recommendation for PBKDF2-HMAC-SHA256. */
    public static final int DEFAULT_ITERATIONS = 210_000;
    /** Lower bound accepted when reading hashes (tests use small counts for speed). */
    public static final int MIN_ITERATIONS = 1_000;
    public static final int MAX_ITERATIONS = 5_000_000;
    private static final int SALT_BYTES = 16;
    private static final int KEY_BITS = 256;
    private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder B64D = Base64.getUrlDecoder();

    private final SecureRandom random;
    private final String dummyHash;

    public PasswordHasher(SecureRandom random) {
        this.random = random;
        // Used to spend comparable time when the user does not exist (reduces user enumeration).
        this.dummyHash = hash("dummy-password-not-used".toCharArray(), DEFAULT_ITERATIONS);
    }

    public String hash(char[] password) {
        return hash(password, DEFAULT_ITERATIONS);
    }

    public String hash(char[] password, int iterations) {
        if (iterations < MIN_ITERATIONS || iterations > MAX_ITERATIONS) {
            throw new IllegalArgumentException("iterations out of range");
        }
        byte[] salt = new byte[SALT_BYTES];
        random.nextBytes(salt);
        byte[] dk = derive(password, salt, iterations);
        try {
            return SCHEME + "$" + iterations + "$" + B64.encodeToString(salt) + "$" + B64.encodeToString(dk);
        } finally {
            Arrays.fill(dk, (byte) 0);
        }
    }

    /** Constant-time verification; false for malformed encodings. */
    public boolean verify(char[] password, String encoded) {
        Parsed p = parse(encoded);
        if (p == null) {
            return false;
        }
        byte[] dk = derive(password, p.salt, p.iterations);
        try {
            return MessageDigest.isEqual(dk, p.hash);
        } finally {
            Arrays.fill(dk, (byte) 0);
        }
    }

    /** Performs a verification against a fixed dummy hash and always returns false. */
    public boolean verifyDummy(char[] password) {
        verify(password, dummyHash);
        return false;
    }

    /** True if {@code encoded} is a well-formed hash this class can verify. */
    public static boolean isWellFormed(String encoded) {
        return parse(encoded) != null;
    }

    private record Parsed(int iterations, byte[] salt, byte[] hash) {
    }

    private static Parsed parse(String encoded) {
        if (encoded == null || encoded.length() > 256) {
            return null;
        }
        String[] parts = encoded.split("\\$", -1);
        if (parts.length != 4 || !SCHEME.equals(parts[0])) {
            return null;
        }
        try {
            int iterations = Integer.parseInt(parts[1]);
            if (iterations < MIN_ITERATIONS || iterations > MAX_ITERATIONS) {
                return null;
            }
            byte[] salt = B64D.decode(parts[2]);
            byte[] hash = B64D.decode(parts[3]);
            if (salt.length < 16 || hash.length != KEY_BITS / 8) {
                return null;
            }
            return new Parsed(iterations, salt, hash);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static byte[] derive(char[] password, byte[] salt, int iterations) {
        PBEKeySpec spec = new PBEKeySpec(password, salt, iterations, KEY_BITS);
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("PBKDF2WithHmacSHA256 unavailable", e);
        } finally {
            spec.clearPassword();
        }
    }
}
