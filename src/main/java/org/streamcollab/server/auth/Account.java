package org.streamcollab.server.auth;

import java.util.Objects;
import java.util.regex.Pattern;

/**
 * A pre-created local account (decision D09: no registration UI).
 *
 * @param userId       stable login name and account identifier, {@code [a-z0-9_-]{1,32}}
 * @param displayName  name shown to other users, 1..64 printable characters
 * @param passwordHash {@link PasswordHasher} encoded hash; never the plaintext password
 * @param disabled     disabled accounts cannot log in
 */
public record Account(String userId, String displayName, String passwordHash, boolean disabled) {
    public static final Pattern USER_ID = Pattern.compile("[a-z0-9_-]{1,32}");

    public Account {
        Objects.requireNonNull(userId, "userId");
        Objects.requireNonNull(displayName, "displayName");
        Objects.requireNonNull(passwordHash, "passwordHash");
        if (!USER_ID.matcher(userId).matches()) {
            throw new IllegalArgumentException("invalid user_id: " + userId);
        }
        if (!validDisplayName(displayName)) {
            throw new IllegalArgumentException("invalid display_name for " + userId);
        }
        if (!PasswordHasher.isWellFormed(passwordHash)) {
            throw new IllegalArgumentException("malformed password_hash for " + userId);
        }
    }

    public static boolean validDisplayName(String name) {
        if (name == null || name.isBlank() || name.length() > 64) {
            return false;
        }
        return name.codePoints().noneMatch(Character::isISOControl);
    }

    @Override
    public String toString() {
        return "Account{" + userId + ", displayName=" + displayName + ", disabled=" + disabled + "}";
    }
}
