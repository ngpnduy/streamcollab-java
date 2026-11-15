package org.streamcollab.shared.transport.internal;

import java.util.Objects;

import org.streamcollab.shared.protocol.AckFrame;
import org.streamcollab.shared.protocol.PacketHeader;
import org.streamcollab.shared.protocol.PacketType;
import org.streamcollab.shared.protocol.ProtocolException;
import org.streamcollab.shared.protocol.ProtocolException.ErrorCode;
import org.streamcollab.shared.protocol.ProtocolLimits;
import org.streamcollab.shared.protocol.SegmentCodec;

public final class PeerDispatcher {
    @FunctionalInterface
    public interface PacketSealer {
        byte[] seal(PacketHeader header, byte[] plaintext);
    }

    @FunctionalInterface
    public interface OutboundPort {
        boolean offer(WriteAttempt attempt);
    }

    public record WriteAttempt(
        long packetNumber,
        PendingMessage message,
        int fragmentIndex,
        byte[] datagram
    ) {
        public WriteAttempt {
            Objects.requireNonNull(message, "message");
            Objects.requireNonNull(datagram, "datagram");
            datagram = datagram.clone();
        }

        @Override
        public byte[] datagram() {
            return datagram.clone();
        }

        public int wireBytes() {
            return datagram.length;
        }
    }

    private final PeerState state;
    private final int sessionId;
    private final PacketSealer sealer;

    private WriteAttempt writing;
    private boolean earlyAck;
    private long earlyAckAt;
    private int remoteCredit = 1; // One bootstrap fragment per newly bound session.
    private long newestCreditPacket = -1;
    private long lastCreditRefresh;
    private boolean refreshStarted;
    private boolean closed;
    private AckTracker.AckSnapshot ackWriting;
    private long ackPacketNumber;
    private long lastAckAttempt;
    private boolean attemptedAck;
    private boolean giveDataTurn;
    private static final long ACK_INTERVAL_NANOS =
        java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(20);

    public void dispatchNext(UdpSendWorker.Port port, int dataBudget, long now) {
        if (closed || hasWriteInProgress()) return;

        if (giveDataTurn && tryDispatch(port, dataBudget)) {
            giveDataTurn = false;
            return;
        }

        var tracker = state.getAckTracker();
        // Refresh receipt ranges even after the last stream closes, so a lost terminal ACK recovers.
        if (!refreshStarted || now - lastCreditRefresh >= java.util.concurrent.TimeUnit.SECONDS.toNanos(1)) {
            if ((tracker.getReceiverCredit() > 0 || tracker.trackedPacketCount() > 0) && !tracker.hasPendingAck())
                tracker.requestRefresh();
            lastCreditRefresh = now;
            refreshStarted = true;
        }
        if (tracker.hasPendingAck()
                && (!attemptedAck || now - lastAckAttempt >= ACK_INTERVAL_NANOS)) {
            var snapshot = tracker.snapshot().orElseThrow();
            byte[] plain = snapshot.frame().toBytes();
            long number = state.allocatePacketNumber();
            var header = new PacketHeader((byte) 1, PacketType.ACK.getValue(), (byte) 0,
                sessionId, 0, number, 0, (short) plain.length);
            byte[] wire = sealer.seal(header, plain);
            int expected = PacketHeader.HEADER_SIZE + plain.length + ProtocolLimits.AUTH_TAG_SIZE;
            if (wire == null || wire.length != expected || expected > ProtocolLimits.MAX_UDP_PAYLOAD_BYTES)
                throw new IllegalStateException("Invalid sealed ACK length");

            attemptedAck = true;
            lastAckAttempt = now;
            // Only the peer loop consumes write results, after this method returns.
            if (port.offerOwned(number, wire.clone())) {
                ackWriting = snapshot;
                ackPacketNumber = number;
                giveDataTurn = true;
            }
            return;
        }
        if (!giveDataTurn) tryDispatch(port, dataBudget);
    }

    public PeerDispatcher(
        PeerState state,
        int sessionId,
        PacketSealer sealer
    ) {
        this.state = Objects.requireNonNull(state, "state");
        this.sessionId = sessionId;
        this.sealer = Objects.requireNonNull(sealer, "sealer");
    }

    public boolean tryDispatch(
        OutboundPort outbound,
        int allowedDataWireBytes
    ) {
        Objects.requireNonNull(outbound, "outbound");

        if (closed || hasWriteInProgress() || allowedDataWireBytes <= 0) {
            return false;
        }

        var scheduler = state.getSendScheduler();
        boolean canStart = state.outstandingFragments() < remoteCredit;
        java.util.function.Predicate<SendScheduler.ScheduledSegment> eligible =
            item -> state.isManagement(item.message().streamId()) || canStart || item.message().isReserved(item.fragmentIndex());
        var next = scheduler.peekEligible(eligible);

        while (next != null
                && (next.message().isTerminal()
                    || next.message().isAcknowledged(
                        next.fragmentIndex()
                    ))) {
            scheduler.removeHead(next);
            next = scheduler.peekEligible(eligible);
        }

        if (next == null
            || !state.getLossDetector().canTrackAnotherPacket()) {
            return false;
        }

        byte[] plaintext = SegmentCodec.encode(next.segment());

        int expectedWireBytes = PacketHeader.HEADER_SIZE + plaintext.length + ProtocolLimits.AUTH_TAG_SIZE;

        if (expectedWireBytes > allowedDataWireBytes) {
            return false;
        }

        long packetNumber = state.allocatePacketNumber();

        PacketHeader header = new PacketHeader(
            (byte) 1,
            PacketType.DATA.getValue(),
            (byte) 0,
            sessionId,
            next.message().streamId(),
            packetNumber,
            next.segment().streamSequence(),
            (short) plaintext.length
        );

        byte[] datagram = sealer.seal(header, plaintext);

        if (datagram == null
                || datagram.length != expectedWireBytes
                || datagram.length
                    > ProtocolLimits.MAX_UDP_PAYLOAD_BYTES) {
            throw new IllegalStateException(
                "Security module returned an invalid datagram size."
            );
        }

        WriteAttempt attempt = new WriteAttempt(
            packetNumber,
            next.message(),
            next.fragmentIndex(),
            datagram
        );

        writing = attempt;
        earlyAck = false;

        final boolean accepted;

        try {
            accepted = outbound.offer(attempt);
        }
        catch (RuntimeException | Error e) {
            writing = null;
            earlyAck = false;
            throw e;
        }

        if (!accepted) {
            writing = null;
            earlyAck = false;

            return false;
        }

        next.message().reserveFragment(next.fragmentIndex());
        scheduler.removeHead(next);
        return true;
    }

    public void onAuthenticatedAck(long packetNumber, AckFrame ack) {
        onAuthenticatedAck(packetNumber, ack, System.nanoTime());
    }

    void onAuthenticatedAck(long packetNumber, AckFrame ack, long receivedAt) {
        if (closed) return;
        if (packetNumber > newestCreditPacket) {
            newestCreditPacket = packetNumber;
            remoteCredit = ack.receiverCredit();
        }
        // Older snapshots can still acknowledge outstanding transmissions.
        acknowledge(ack, receivedAt);
    }

    public void onAuthenticatedAck(AckFrame ack) {
        acknowledge(ack, System.nanoTime());
    }

    private void acknowledge(AckFrame ack, long receivedAt) {
        Objects.requireNonNull(ack, "ack");

        if (closed) {
            return;
        }

        if (writing != null && contains(ack, writing.packetNumber())) {
            earlyAck = true;
            earlyAckAt = receivedAt;
        }

        state.getLossDetector().receivedAt(receivedAt);
        state.onAuthenticatedAck(ack);
    }

    public void onWriteSucceeded(
        long packetNumber,
        long sentAtNanos
    ) {
        if (closed) {
            return;
        }

        if (ackWriting != null) {
            if (packetNumber != ackPacketNumber) throw new IllegalStateException("Unexpected ACK write result");
            state.getAckTracker().onAckSent(ackWriting);
            ackWriting = null;
            return;
        }
        WriteAttempt attempt = requireWriting(packetNumber);
        boolean wasEarlyAcked = earlyAck;

        writing = null;
        earlyAck = false;

        PendingMessage message = attempt.message();

        if (message.isTerminal() || message.isAcknowledged(attempt.fragmentIndex())) {
            state.getLossDetector().reportDiscardedWrite(packetNumber, attempt.wireBytes(), sentAtNanos);
            return;
        }

        state.getLossDetector().onPacketSent(
            attempt.packetNumber(),
            message,
            attempt.fragmentIndex(),
            attempt.wireBytes(),
            sentAtNanos
        );

        if (wasEarlyAcked) {
            AckFrame deferredAck = new AckFrame(
                java.util.List.of(
                    new AckFrame.AckRange(
                        packetNumber,
                        packetNumber
                    )
                ),
                0
            );

            state.getLossDetector().receivedAt(earlyAckAt);
            state.onAuthenticatedAck(deferredAck);
        }
    }

    public void onWriteFailed(
        long packetNumber,
        Throwable cause
    ) {
        Objects.requireNonNull(cause, "cause");

        if (closed) {
            return;
        }

        if (ackWriting != null) {
            if (packetNumber != ackPacketNumber) throw new IllegalStateException("Unexpected ACK write result");
            // Leave the tracker dirty so a later dispatch can retry the snapshot.
            ackWriting = null;
            return;
        }
        WriteAttempt attempt = requireWriting(packetNumber);

        writing = null;
        earlyAck = false;

        if (!attempt.message().isTerminal()) {
            state.closeStream(
                attempt.message().streamId(),
                new ProtocolException(
                    ErrorCode.IO_ERROR,
                    "UDP send failed.",
                    false,
                    cause
                )
            );
        }
    }

    public boolean hasWriteInProgress() {
        return writing != null || ackWriting != null;
    }

    public void close() {
        closed = true;
        ackWriting = null;
        writing = null;
        earlyAck = false;
    }

    private WriteAttempt requireWriting(long packetNumber) {
        if (writing == null
                || writing.packetNumber() != packetNumber) {
            throw new IllegalStateException(
                "Unexpected or duplicate send-result event."
            );
        }

        return writing;
    }

    private static boolean contains(
        AckFrame ack,
        long packetNumber
    ) {
        for (AckFrame.AckRange range : ack.ackRanges()) {
            if (packetNumber < range.start()) {
                return false;
            }

            if (packetNumber <= range.end()) {
                return true;
            }
        }

        return false;
    }
}
