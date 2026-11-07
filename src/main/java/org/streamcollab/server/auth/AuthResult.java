package org.streamcollab.server.auth;

/** Successful credential check. Session creation is done by the caller. */
public record AuthResult(String userId, String displayName) {
}
