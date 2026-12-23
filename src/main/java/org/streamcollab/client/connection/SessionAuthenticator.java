package org.streamcollab.client.connection;

/**
 * Exchanges login frames over the verified control channel.
 * Implementations must validate server acceptance and return a FRESH session.
 */
@FunctionalInterface
public interface SessionAuthenticator {
    AuthenticatedSession authenticate(VerifiedControlChannel channel, LoginCredentials credentials)
            throws Exception;
}
