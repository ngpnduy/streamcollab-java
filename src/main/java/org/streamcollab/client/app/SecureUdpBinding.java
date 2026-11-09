package org.streamcollab.client.app;

import org.streamcollab.shared.protocol.*;
import org.streamcollab.shared.security.*;
import org.streamcollab.shared.transport.*;
import org.streamcollab.shared.transport.internal.*;
import java.net.*;
import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicBoolean;

/** Owns one already-verified UDP endpoint and one fresh directional key context.
 * The session provider MUST verify binding before calling fromVerifiedEndpoint.
 */
public final class SecureUdpBinding implements ClientSessionProvider.Binding {
    private final String peer;
    private final UdpTranport transport = new UdpTranport();
    private final DatagramIo io;
    private final UdpSendWorker sender;
    private final UdpSessionCrypto crypto;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final CompletableFuture<Void> stopped = new CompletableFuture<>();

    private SecureUdpBinding(String peer, DatagramSocket socket, InetSocketAddress endpoint,
            int wireSessionId, UdpSessionCrypto crypto, PeerRole role, TransportFeedback feedback) throws Exception {
        this.peer = Objects.requireNonNull(peer);
        this.crypto = crypto;
        io = new DatagramIo(socket, ProtocolLimits.MAX_UDP_PAYLOAD_BYTES);
        sender = new UdpSendWorker(io, 64);
        try {
            var route = transport.bindPeer(peer, wireSessionId, role == PeerRole.CLIENT,
                (header, plaintext) -> {
                    if (header.sessionId() != wireSessionId || Short.toUnsignedInt(header.payLoadLength()) != plaintext.length)
                        throw new IllegalArgumentException("Invalid authenticated header");
                    try {
                        byte[] aad = header.toBytes();
                        return ByteBuffer.allocate(aad.length + plaintext.length + UdpSessionCrypto.GCM_TAG_BYTES)
                            .put(aad).put(crypto.seal(header.packetNumber(), aad, plaintext)).array();
                    } catch (GeneralSecurityException failure) { throw new IllegalStateException("UDP_SEAL_FAILED"); }
                }, wire -> {
                    var header = PacketHeader.fromBytes(wire);
                    if (header.sessionId() != wireSessionId) throw new GeneralSecurityException("Wrong session");
                    return crypto.open(header.packetNumber(), Arrays.copyOf(wire, PacketHeader.HEADER_SIZE),
                        Arrays.copyOfRange(wire, PacketHeader.HEADER_SIZE, wire.length));
                }, sender.createPort(endpoint), Objects.requireNonNull(feedback))
                .toCompletableFuture().get(10, TimeUnit.SECONDS);
            var reader = new UdpReceiveWorker(io,
                (source, session) -> endpoint.equals(source) && session == wireSessionId ? route : null);
            Thread.ofVirtual().name("agent-verified-udp").start(() -> {
                try { reader.run(); }
                catch (Exception failure) { close(); }
            });
        } catch (Exception failure) { close(); throw failure; }
    }

    /** Takes ownership of socket; caller retains and must erase its shared-secret buffer. */
    public static SecureUdpBinding fromVerifiedEndpoint(String peer, DatagramSocket socket,
            InetSocketAddress endpoint, int wireSessionId, String keyContextId, byte[] sharedSecret,
            PeerRole role, TransportFeedback feedback) throws Exception {
        Objects.requireNonNull(socket); Objects.requireNonNull(endpoint);
        if (peer == null || peer.isBlank() || endpoint.isUnresolved()) throw new IllegalArgumentException("Invalid peer");
        UdpSessionCrypto crypto;
        try { crypto = UdpSessionCrypto.install(sharedSecret, keyContextId, role); }
        catch (Exception failure) { socket.close(); throw failure; }
        return new SecureUdpBinding(peer, socket, endpoint, wireSessionId, crypto, role, feedback);
    }

    @Override public String peerId() { return peer; }
    @Override public ReliableTransport transport() { return transport; }
    /** Includes peer-owner shutdown, send-worker termination and crypto cleanup. */
    public CompletionStage<Void> termination() { return stopped.minimalCompletionStage(); }
    @Override public void close() {
        if (!closed.compareAndSet(false, true)) return;
        // Stop owners before their I/O worker; a dispatch already in flight
        // may still seal a packet, so retain keys until the owners finish.
        var owners = transport.shutdown();
        io.close(); sender.close();
        CompletableFuture.allOf(owners.toCompletableFuture(), sender.termination().toCompletableFuture())
            .whenComplete((ok, error) -> {
                crypto.close();
                if (error == null) stopped.complete(null);
                else stopped.completeExceptionally(error);
            });
    }
}
