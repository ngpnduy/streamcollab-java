package org.streamcollab.client.connection;

/** Binds the UDP endpoint to the authenticated session. */
@FunctionalInterface
public interface UdpBinder {
    BoundUdpSession bind(VerifiedControlChannel channel, AuthenticatedSession session)
            throws Exception;
}
