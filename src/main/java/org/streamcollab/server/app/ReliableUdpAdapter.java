package org.streamcollab.server.app;

import java.io.IOException;
import java.net.*;
import org.streamcollab.shared.congestion.CubicController;
import org.streamcollab.shared.protocol.ProtocolException;
import java.security.GeneralSecurityException;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;

import org.streamcollab.server.routing.*;
import org.streamcollab.server.sessions.*;
import org.streamcollab.shared.models.AppMessage;
import org.streamcollab.shared.models.MessageSchemas.*;
import org.streamcollab.shared.protocol.*;
import org.streamcollab.shared.security.*;
import org.streamcollab.shared.transport.*;
import org.streamcollab.shared.transport.internal.*;

/** Multiplexes verified sessions on the server's single UDP socket. */
public final class ReliableUdpAdapter implements TransportAdapter {
    private final ServerConfig config;
    private final Map<Integer, Peer> peers = new ConcurrentHashMap<>();
    private final DatagramIo.Factory sockets;
    private final java.util.function.Function<String, TransportFeedback> controllers;
    private DatagramIo io;
    private UdpSendWorker sender;
    private InboundHandler handler;
    private Thread reader;
    private volatile boolean closed;

    public ReliableUdpAdapter(ServerConfig config) {
        this(config, DatagramIo::new, peer -> new CubicController());
    }

    public ReliableUdpAdapter(ServerConfig config, DatagramIo.Factory sockets,
                              java.util.function.Function<String, TransportFeedback> controllers) {
        this.config = Objects.requireNonNull(config);
        this.sockets = Objects.requireNonNull(sockets);
        this.controllers = Objects.requireNonNull(controllers);
    }

    @Override public synchronized void start(InboundHandler handler) throws IOException {
        if (io != null || closed) throw new IllegalStateException("Adapter already started or closed");
        this.handler = Objects.requireNonNull(handler);
        var socket = new DatagramSocket(new InetSocketAddress(config.bindAddress(), config.udpPort()));
        try {
            io = sockets.create(socket, ProtocolLimits.MAX_UDP_PAYLOAD_BYTES);
            sender = new UdpSendWorker(io, ProtocolLimits.MAX_QUEUE_PACKETS);
        } catch (RuntimeException failure) {
            socket.close();
            throw failure;
        }
        var receiver = new UdpReceiveWorker(io, (source, wireId) -> {
            var peer = peers.get(wireId);
            return peer != null && source.equals(peer.session.udpEndpoint()) ? peer.route : null;
        });
        reader = Thread.ofVirtual().name("server-udp-reader").start(() -> read(receiver));
    }

    @Override public int localPort(int configuredPort) {
        return ((InetSocketAddress)io.localAddress()).getPort();
    }

    private void read(UdpReceiveWorker receiver) {
        while (!closed) {
            try {
                var input = io.receive();
                byte[] wire = input.data();
                if (wire.length < PacketHeader.HEADER_SIZE + ProtocolLimits.AUTH_TAG_SIZE) continue;
                var header = PacketHeader.fromBytes(wire);
                if (header.packetType() == PacketType.CONTROL.getValue()) {
                    var peer = peers.get(header.sessionId());
                    // Bind off the shared reader: binding waits for the peer loop, and the reader must keep
                    // serving every other session meanwhile (see Peer.bindAsync).
                    if (peer != null) peer.bindAsync(wire, (InetSocketAddress)input.source());
                } else receiver.route(input);
            } catch (IllegalArgumentException | ProtocolException |
                     DatagramIo.OversizedDatagramException rejected) {
                // Drop invalid input without creating session or stream state.
            } catch (IllegalStateException | CompletionException retired) {
                // A session can be retired concurrently with a packet already read.
                if (!closed) System.getLogger(getClass().getName()).log(System.Logger.Level.DEBUG, "UDP session unavailable");
            } catch (IOException error) {
                if (!closed) System.getLogger(getClass().getName()).log(System.Logger.Level.WARNING, "UDP I/O failure", error);
            }
        }
    }

    @Override public synchronized void installSessionKeys(Session session, byte[] keyMaterial) {
        if (closed || io == null || session.state() != SessionState.AWAITING_BIND || peers.containsKey(session.wireSessionId()))
            throw new IllegalStateException("Cannot install UDP session");
        try { peers.put(session.wireSessionId(), new Peer(session, keyMaterial)); }
        catch (GeneralSecurityException e) { throw new IllegalStateException("Could not install UDP keys", e); }
    }

    @Override public CompletionStage<Void> send(Session target, StreamKey stream, Messages.Outbound message) {
        var peer = peers.get(target.wireSessionId());
        if (peer == null || peer.session != target)
            return CompletableFuture.failedFuture(new IllegalStateException("Unknown UDP session"));
        return peer.send(stream, message);
    }

    /** UDP peers with installed keys (sessions not yet released); for tests and operational checks. */
    public int installedPeerCount() {
        return peers.size();
    }

    @Override public void finishStream(Session session, StreamKey key) {
        var peer = peers.get(session.wireSessionId());
        if (peer != null && peer.session == session) peer.finishStream(key);
    }

    @Override public synchronized void closeSession(Session session, EndReason reason) {
        var peer = peers.get(session.wireSessionId());
        if (peer != null && peer.session == session && peers.remove(session.wireSessionId(), peer)) peer.stop();
    }

    @Override public void close() {
        List<Peer> retired;
        synchronized (this) {
            if (closed) return;
            closed = true;
            retired = List.copyOf(peers.values());
            peers.clear();
        }
        var stopping = retired.stream().map(Peer::stop).toArray(CompletableFuture<?>[]::new);
        if (sender != null) sender.close();
        // Bounded: server shutdown must finish even if a peer owner does not terminate (observed once in a
        // full-suite run with 20 peers). sender.close() has already closed the socket, so the reader exits.
        awaitBounded(CompletableFuture.allOf(stopping), "peer shutdown");
        if (sender != null) awaitBounded(sender.termination().toCompletableFuture(), "UDP send worker");
        if (reader != null) {
            try { reader.join(); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
    }

    private static void awaitBounded(CompletableFuture<?> stage, String what) {
        try {
            stage.handle((v, e) -> null).get(5, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            System.getLogger(ReliableUdpAdapter.class.getName())
                    .log(System.Logger.Level.WARNING, "{0} did not finish within 5 s; continuing shutdown", what);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException e) {
            // handled above
        }
    }

    private final class Peer {
        final Session session;
        final AuthenticatedDatagrams packets, bootstrap;
        final UdpTransport transport = new UdpTransport();
        final CompletableFuture<Void> ready = new CompletableFuture<>();
        final Map<StreamKey, OutboundStream> streams = new HashMap<>();
        private final class OutboundStream {
            final CompletableFuture<Integer> id;
            CompletableFuture<Void> tail = CompletableFuture.completedFuture(null);
            boolean terminal;
            OutboundStream(StreamKey key) {
                id = ready.thenCompose(v -> transport.openStream(session.sessionId(),
                        ReliableTransport.StreamPurpose.valueOf(key.purpose().name())));
            }
        }
        volatile UdpReceiveWorker.Route route;
        static final int MAX_PENDING_BINDS = 8;
        final ExecutorService bindWorker = Executors.newSingleThreadExecutor(
                Thread.ofVirtual().name("server-udp-bind").factory());
        final java.util.concurrent.atomic.AtomicInteger pendingBinds = new java.util.concurrent.atomic.AtomicInteger();
        UdpSendWorker.Port port;
        byte[] lastRequest, lastReply;
        long replyNumber;
        volatile boolean stopping;

        Peer(Session session, byte[] secret) throws GeneralSecurityException {
            this.session = session;
            int wireId = session.wireSessionId();
            packets = new AuthenticatedDatagrams(wireId, UdpSessionCrypto.install(secret, session.sessionId(), PeerRole.SERVER));
            try { bootstrap = new AuthenticatedDatagrams(wireId,
                    UdpSessionCrypto.install(secret, "bind:" + session.sessionId(), PeerRole.SERVER)); }
            catch (GeneralSecurityException | RuntimeException e) { packets.crypto().close(); throw e; }
        }

        /**
         * Handles a UDP_BIND on its own virtual thread. Binding waits for the peer loop to attach; doing that on
         * the shared reader thread while holding this monitor pinned the carrier thread and stalled UDP input for
         * every session (deadlock on 2-core machines). Binds of one peer run in arrival order on a single
         * per-peer virtual thread; at most {@code MAX_PENDING_BINDS} wait.
         */
        void bindAsync(byte[] wire, InetSocketAddress source) {
            if (stopping) return;
            if (pendingBinds.incrementAndGet() > MAX_PENDING_BINDS) {
                pendingBinds.decrementAndGet(); // bounded: a flood of bootstrap packets is dropped
                return;
            }
            try {
                bindWorker.execute(() -> {
                    try {
                        bind(wire, source);
                    } catch (GeneralSecurityException | IllegalArgumentException | ProtocolException rejected) {
                        // Invalid bootstrap packet: drop without state change.
                    } catch (IOException | RuntimeException failure) {
                        if (!stopping) System.getLogger(ReliableUdpAdapter.class.getName())
                                .log(System.Logger.Level.DEBUG, "UDP bind failed: {0}", failure.toString());
                    } finally {
                        pendingBinds.decrementAndGet();
                    }
                });
            } catch (RejectedExecutionException stopped) {
                pendingBinds.decrementAndGet();
            }
        }

        /** Runs on the peer's bind worker; never blocks while holding this peer's monitor. */
        private void bind(byte[] wire, InetSocketAddress source) throws IOException, GeneralSecurityException {
            if (stopping || session.state() == SessionState.ENDED) return;
            synchronized (this) {
                if (source.equals(session.udpEndpoint()) && Arrays.equals(lastRequest, wire)) {
                    io.send(lastReply, source);
                    return;
                }
            }
            var msg = MessageCodec.decodeMessage(bootstrap.openBinding(wire));
            if (!(msg.body() instanceof BindBody b) || !session.sessionId().equals(b.sessionId())) return;
            var result = handler.onBind(b.sessionId(), source, b.nonce(), b.proof());
            if (!result.ok()) return;
            CompletableFuture<UdpReceiveWorker.Route> attaching = null;
            synchronized (this) {
                if (stopping) return;
                if (route == null) {
                    transport.consumeStreams(this::deliver).whenCompleteAsync((v,e) -> {
                        if (e != null && !stopping) handler.onPeerTimedOut(session.sessionId());
                    });
                    port = sender.createPort(source);
                    attaching = transport.bindPeer(session.sessionId(), session.wireSessionId(), false, packets::seal,
                            packets::open, port, controllers.apply(session.sessionId())).toCompletableFuture();
                } else port.rebind(source);
            }
            if (attaching != null) {
                UdpReceiveWorker.Route attached;
                try {
                    attached = attaching.get(5, TimeUnit.SECONDS); // outside the monitor: no carrier pinning
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                } catch (ExecutionException | TimeoutException e) {
                    if (!stopping) handler.onPeerTimedOut(session.sessionId());
                    return;
                }
                synchronized (this) {
                    if (stopping) return;
                    route = attached;
                }
                attached.loop().termination().whenCompleteAsync((v,e) -> {
                    if (!stopping) handler.onPeerTimedOut(session.sessionId());
                });
            }
            synchronized (this) {
                if (stopping) return;
                var ok = new AppMessage(AppMessage.MessageType.UDP_BIND_OK, null,
                        new BindOkBody(session.sessionId(), session.userId()));
                lastReply = bootstrap.sealBinding(replyNumber++, MessageCodec.encodeMessage(ok));
                lastRequest = wire;
                ready.complete(null);
                io.send(lastReply, source);
            }
        }

        CompletionStage<Void> deliver(TransportEvent event) {
            if (event instanceof TransportEvent.StreamClosed c) {
                synchronized (this) {
                    streams.values().removeIf(s -> !s.id.isCompletedExceptionally() && s.id.getNow(-1) == c.streamId());
                }
            } else if (event instanceof TransportEvent.MessageReceived m && session.isActive()) {
                Messages.Inbound inbound;
                byte[] bytes = m.payload();
                if (m.purpose() == ReliableTransport.StreamPurpose.FILE && bytes.length > 0 && bytes[0] == 1)
                    inbound = WireMapping.fromChunk(bytes);
                else {
                    var app = MessageCodec.decodeMessage(bytes);
                    inbound = WireMapping.fromShared(app);
                }
                return handler.onMessage(session.sessionId(), session.udpEndpoint(), Integer.toString(m.streamId()), inbound);
            }
            return CompletableFuture.completedFuture(null);
        }

        synchronized CompletionStage<Void> send(StreamKey key, Messages.Outbound msg) {
            if (stopping) return CompletableFuture.failedFuture(new IllegalStateException("Session ended"));
            byte[] payload = switch (WireMapping.encode(msg, session.userId())) {
                case WireMapping.Shared s -> MessageCodec.encodeMessage(s.message());
                case WireMapping.Chunk c -> c.payload();
            };
            var stream = streams.computeIfAbsent(key, OutboundStream::new);
            if (stream.terminal) return CompletableFuture.failedFuture(new IllegalStateException("Stream is closing"));
            boolean terminal = msg instanceof Messages.FileReject || msg instanceof Messages.FileCancel ||
                    msg instanceof Messages.FileComplete;
            stream.terminal = terminal;
            var deadline = Instant.now().plusSeconds(15);
            String id = UUID.randomUUID().toString();
            var sent = stream.tail.thenCompose(v -> stream.id)
                    .thenCompose(number -> transmit(number, id, payload, deadline));
            stream.tail = sent;
            sent.whenCompleteAsync((v,error) -> {
                if (terminal || error != null) {
                    synchronized (this) { if (!streams.remove(key, stream)) return; }
                    stream.id.thenAccept(number -> transport.closeStream(session.sessionId(), number));
                }
            });
            return sent;
        }

        synchronized void finishStream(StreamKey key) {
            var stream = streams.get(key);
            if (stream == null || stream.terminal) return;
            stream.terminal = true;
            stream.tail.whenCompleteAsync((v, error) -> {
                synchronized (this) { if (!streams.remove(key, stream)) return; }
                stream.id.thenAccept(id -> transport.closeStream(session.sessionId(), id));
            });
        }

        CompletableFuture<Void> transmit(int number, String id, byte[] payload, Instant deadline) {
            return transport.send(session.sessionId(), number, id, payload, deadline)
                    .thenAccept(receipt -> {}).toCompletableFuture().exceptionallyCompose(error -> {
                        Throwable cause = error instanceof CompletionException ? error.getCause() : error;
                        if (!stopping && cause instanceof ProtocolException p &&
                                p.getCode() == ProtocolException.ErrorCode.BACKPRESSURE && Instant.now().isBefore(deadline))
                            return CompletableFuture.runAsync(() -> {}, CompletableFuture.delayedExecutor(20, TimeUnit.MILLISECONDS))
                                    .thenCompose(v -> transmit(number, id, payload, deadline));
                        return CompletableFuture.failedFuture(cause);
                    });
        }

        synchronized CompletableFuture<Void> stop() {
            stopping = true;
            bindWorker.shutdown();
            ready.completeExceptionally(new IllegalStateException("Session ended"));
            return transport.shutdown().toCompletableFuture().whenComplete((v,e) -> {
                packets.crypto().close();
                bootstrap.crypto().close();
            });
        }
    }
}
