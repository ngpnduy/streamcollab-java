package org.streamcollab.unit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.streamcollab.server.auth.Account;
import org.streamcollab.server.auth.AccountStore;
import org.streamcollab.server.auth.AuthResult;
import org.streamcollab.server.auth.Authenticator;
import org.streamcollab.server.auth.PasswordHasher;
import org.streamcollab.server.sessions.ErrorCode;
import org.streamcollab.server.sessions.ServerException;
import org.streamcollab.unit.ServerTestSupport.ManualClock;

class ServerAuthTest {
    private static final int FAST = PasswordHasher.MIN_ITERATIONS;
    private final PasswordHasher hasher = new PasswordHasher(new SecureRandom());

    @Test
    void hashIsSaltedAndVerifies() {
        String h1 = hasher.hash("secret".toCharArray(), FAST);
        String h2 = hasher.hash("secret".toCharArray(), FAST);
        assertNotEquals(h1, h2, "per-account random salt");
        assertTrue(h1.startsWith("pbkdf2-sha256$1000$"));
        assertTrue(hasher.verify("secret".toCharArray(), h1));
        assertFalse(hasher.verify("Secret".toCharArray(), h1));
        assertFalse(hasher.verify("secret".toCharArray(), "plain:secret"));
        assertFalse(hasher.verify("secret".toCharArray(), "pbkdf2-sha256$1$AAAA$AAAA"));
    }

    @Test
    void accountFileRoundTripsAndRejectsMalformedEntries() throws Exception {
        Path dir = Files.createTempDirectory("accounts");
        Path file = dir.resolve("accounts.properties");
        Account a = new Account("alice", "Alice O’Connor", hasher.hash("pw".toCharArray(), FAST), false);
        Account b = new Account("bob", "Bob", hasher.hash("pw2".toCharArray(), FAST), true);
        AccountStore.save(file, List.of(a, b));
        AccountStore loaded = AccountStore.load(file);
        assertEquals(2, loaded.size());
        assertEquals("Alice O’Connor", loaded.find("alice").orElseThrow().displayName());
        assertTrue(loaded.find("bob").orElseThrow().disabled());
        assertFalse(Files.readString(file).contains("pw2"), "no plaintext passwords on disk");

        Files.writeString(file, "account.eve.password_hash=not-a-hash\n");
        assertThrows(java.io.IOException.class, () -> AccountStore.load(file));
        Files.writeString(file, "account.Eve!.password_hash=" + a.passwordHash() + "\n");
        assertThrows(java.io.IOException.class, () -> AccountStore.load(file));
    }

    private Authenticator authenticator(ManualClock clock) {
        AccountStore store = new AccountStore(List.of(
                new Account("alice", "Alice", hasher.hash("right".toCharArray(), FAST), false),
                new Account("mallory", "Mallory", hasher.hash("right".toCharArray(), FAST), true)));
        return new Authenticator(store, hasher, clock, new Authenticator.Limits(3, 60_000, 2));
    }

    @Test
    void validAndInvalidCredentials() throws Exception {
        Authenticator auth = authenticator(new ManualClock());
        InetAddress ip = InetAddress.getLoopbackAddress();
        AuthResult ok = auth.authenticate("alice", "right".toCharArray(), ip);
        assertEquals("alice", ok.userId());

        ServerException wrong = assertThrows(ServerException.class,
                () -> auth.authenticate("alice", "wrong".toCharArray(), ip));
        ServerException unknown = assertThrows(ServerException.class,
                () -> auth.authenticate("nobody", "right".toCharArray(), ip));
        ServerException disabled = assertThrows(ServerException.class,
                () -> auth.authenticate("mallory", "right".toCharArray(), ip));
        assertEquals(ErrorCode.AUTH_FAILED, wrong.code());
        // Same message for all three: no user enumeration.
        assertEquals(wrong.getMessage(), unknown.getMessage());
        assertEquals(wrong.getMessage(), disabled.getMessage());
    }

    @Test
    void repeatedFailuresAreRateLimitedThenRecover() throws Exception {
        ManualClock clock = new ManualClock();
        Authenticator auth = authenticator(clock);
        InetAddress ip = InetAddress.getByName("10.0.0.7");
        for (int i = 0; i < 3; i++) {
            assertThrows(ServerException.class, () -> auth.authenticate("alice", "bad".toCharArray(), ip));
        }
        ServerException limited = assertThrows(ServerException.class,
                () -> auth.authenticate("alice", "right".toCharArray(), ip));
        assertTrue(limited.retryable(), "rate limit is retryable later");
        clock.advanceMs(61_000);
        assertEquals("alice", auth.authenticate("alice", "right".toCharArray(), ip).userId());
    }
}
