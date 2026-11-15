package org.streamcollab.shared.transport.internal;

import java.util.List;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import org.streamcollab.shared.protocol.AckFrame;
import org.streamcollab.shared.protocol.ProtocolException;
import org.streamcollab.shared.protocol.ProtocolException.ErrorCode;
import org.streamcollab.shared.protocol.ProtocolLimits;
import org.streamcollab.shared.transport.ReliableTransport.SendReceipt;
import org.streamcollab.shared.transport.ReliableTransport.StreamPurpose;

public final class PeerState {
    private static final int MAX_STREAMS = 64;
    private static final int MAX_PENDING_MESSAGES = 32;
    private static final long MAX_PENDING_BYTES = 1024L * 1024;
    private static final int MAX_QUEUED_SEGMENTS = 1024;

    private record MessageKey(int streamId, String messageId) {}

    private record SegmentKey(PendingMessage message, int fragmentIndex) {}

    private final Map<Integer, StreamState> streams = new HashMap<>();

    private final Map<MessageKey, PendingMessage> pendingMessages = new LinkedHashMap<>();

    private final AckTracker ackTracker = new AckTracker();
    private final LossDetector lossDetector = new LossDetector();

    private final SendScheduler sendScheduler = new SendScheduler(MAX_QUEUED_SEGMENTS);

    private final Set<SegmentKey> waitingRetries = new java.util.LinkedHashSet<>();

    private final Map<SegmentKey, Integer> retrySchedules = new HashMap<>();

    private final PacketNumberAllocator packetNumbers = new PacketNumberAllocator();

    private long pendingBytes;
    private int nextStreamId = 1;
    private boolean closed;
    private boolean managed;
    private int localParity;
    private int highestRemote;
    java.util.function.BiConsumer<Integer, Throwable> onStreamFailure = (id, cause) -> {};

    void configureStreams(boolean client) {
        if (!streams.isEmpty() || managed) throw new IllegalStateException("Bind before opening streams");
        managed = true;
        nextStreamId = client ? 3 : 2;
        localParity = nextStreamId % 2;
        streams.put(1, new StreamState(1, StreamPurpose.CONTROL));
    }

    boolean isManagement(int id) { return managed && id == 1; }
    boolean managed() { return managed; }

    boolean acceptOpen(int id, StreamPurpose purpose) {
        if (id <= 1 || id <= highestRemote || id % 2 == localParity || streams.size() >= MAX_STREAMS
                || streams.keySet().stream().filter(key -> key > 1 && key % 2 != localParity).count() >= 31)
            return false;
        streams.put(id, new StreamState(id, purpose));
        highestRemote = id;
        return true;
    }

    public PeerState(String peerId) {
        Objects.requireNonNull(peerId, "peerId");
    }

    public int openNewStream(StreamPurpose purpose) {
        requireOpen();
        Objects.requireNonNull(purpose, "purpose");

        if (streams.size() >= MAX_STREAMS || (managed && streams.keySet().stream()
                .filter(id -> id > 1 && id % 2 == localParity).count() >= 31)) {
            throw error(
                ErrorCode.BACKPRESSURE,
                "Too many active streams.",
                true
            );
        }

        if (nextStreamId >= Integer.MAX_VALUE - 1) {
            throw error(
                ErrorCode.PROTOCOL_ERROR,
                "Stream ID space exhausted.",
                false
            );
        }

        int id = nextStreamId;
        nextStreamId += managed ? 2 : 1;
        streams.put(id, new StreamState(id, purpose));
        return id;
    }

    // startedAtNanos is captured at the API boundary, before entering the queue.
    // As a result, the time spent waiting for a command is also factored into the deadline.
    public void admitSend(
        int streamId,
        String messageId,
        byte[] payload,
        long startedAtNanos,
        long timeoutNanos,
        long nowNanos,
        CompletableFuture<SendReceipt> result
    ) {
        requireOpen();
        Objects.requireNonNull(messageId, "messageId");
        Objects.requireNonNull(payload, "payload");
        Objects.requireNonNull(result, "result");

        if (timeoutNanos <= 0
                || nowNanos - startedAtNanos >= timeoutNanos) {
            throw error(
                ErrorCode.TIMEOUT,
                "Send deadline expired before admission.",
                false
            );
        }

        StreamState stream = streams.get(streamId);

        if (stream == null) {
            throw error(
                ErrorCode.INVALID_REQUEST,
                "Stream does not exist or is closed.",
                false
            );
        }

        if (payload.length > ProtocolLimits.MAX_APP_MESSAGE_BYTES) {
            throw error(
                ErrorCode.INVALID_REQUEST,
                "Message is too large.",
                false
            );
        }

        MessageKey key = new MessageKey(streamId, messageId);

        if (pendingMessages.containsKey(key)) {
            throw error(
                ErrorCode.INVALID_REQUEST,
                "Message ID is already pending in this stream.",
                false
            );
        }

        int chunkSize = ProtocolLimits.MAX_SEGMENT_DATA_BYTES;

        int segmentCount = Math.max(
            1,
            (payload.length + chunkSize - 1) / chunkSize
        );

        // every capacity() check must happen before prepareMessage()
        // because prepareMessage() increase nextSendSequence
        if (pendingMessages.size() >= MAX_PENDING_MESSAGES
                || payload.length > MAX_PENDING_BYTES - pendingBytes
                || !sendScheduler.canEnqueue(segmentCount)) {
            throw error(
                ErrorCode.BACKPRESSURE,
                "Peer send capacity is exhausted.",
                true
            );
        }

        var segments = stream.prepareMessage(messageId, payload);

        PendingMessage pending = new PendingMessage(
            streamId,
            segments,
            startedAtNanos,
            timeoutNanos,
            result
        );

        pendingMessages.put(key, pending);
        pendingBytes += payload.length;

        sendScheduler.enqueueMessage(pending, stream.getPurpose());
    }

    public void onSegmentAcknowledged(
        PendingMessage message,
        int fragmentIndex
    ) {
        MessageKey key = new MessageKey(message.streamId(), message.messageId());

        if (pendingMessages.get(key) != message) {
            return;
        }

        message.acknowledge(fragmentIndex);

        waitingRetries.remove(new SegmentKey(message, fragmentIndex));

        sendScheduler.removeSegment(message, fragmentIndex);

        if (message.allAcknowledged()) {
            pendingMessages.remove(key);
            pendingBytes -= messageBytes(message);

            sendScheduler.removeMessage(message);
            removeRetryState(message);
            lossDetector.discardMessage(message);

            message.succeed();
        }
    }

    public void expireMessages(long nowNanos) {
        Set<Integer> expiredStreams = new HashSet<>();

        for (PendingMessage message : pendingMessages.values()) {
            if (message.isExpired(nowNanos)) {
                expiredStreams.add(message.streamId());
            }
        }

        // for simplicity: one message timeout -> close that stream 
        for (int streamId : expiredStreams) {
            closeStream(
                streamId,
                error(
                    ErrorCode.TIMEOUT,
                    "Stream closed because a send deadline expired.",
                    false
                )
            );
        }
    }

    public List<LossDetector.SentPacket> onTimer(
        long nowNanos,
        long rtoNanos,
        int maxRetrySchedules
    ) {
        if (rtoNanos <= 0 || maxRetrySchedules < 0) {
            throw new IllegalArgumentException("Invalid retry timer configuration.");
        }

        expireMessages(nowNanos);

        List<LossDetector.SentPacket> newlyLost = lossDetector.detectTimeouts(nowNanos, rtoNanos);

        for (LossDetector.SentPacket packet : newlyLost) {
            PendingMessage message = packet.message();

            if (isActive(message)
                && !message.isAcknowledged(packet.fragmentIndex())) {
                waitingRetries.add(new SegmentKey(message, packet.fragmentIndex()));
            }
        }

        enqueueWaitingRetries(maxRetrySchedules);

        return newlyLost;
    }

    private void enqueueWaitingRetries(int maxRetrySchedules) {
        Set<Integer> exhaustedStreams = new HashSet<>();

        var iterator = waitingRetries.iterator();

        while (iterator.hasNext()) {
            SegmentKey key = iterator.next();
            PendingMessage message = key.message();
            int fragmentIndex = key.fragmentIndex();

            if (!isActive(message)
                || message.isAcknowledged(fragmentIndex)) {
                iterator.remove();
                continue;
            }

            if (sendScheduler.contains(message, fragmentIndex)) {
                iterator.remove();
                continue;
            }

            int scheduledCount = retrySchedules.getOrDefault(key, 0);

            if (scheduledCount >= maxRetrySchedules) {
                exhaustedStreams.add(message.streamId());
                iterator.remove();
                continue;
            }

            StreamState stream = streams.get(message.streamId());

            if (stream == null) {
                iterator.remove();
                continue;
            }

            boolean accepted = sendScheduler.tryEnqueueRetry(message, fragmentIndex, stream.getPurpose());

            if (accepted) {
                retrySchedules.put(key, scheduledCount + 1);
                iterator.remove();
            }
        }

        for (int streamId : exhaustedStreams) {
            closeStream(streamId, error(
                ErrorCode.TIMEOUT,
                "Retry scheduling limit reached.",
                false
            ));
        }
    }

    private boolean isActive(PendingMessage message) {
        MessageKey key = new MessageKey(message.streamId(), message.messageId());

        return pendingMessages.get(key) == message && !message.isTerminal();
    }

    private void removeRetryState(PendingMessage message) {
        waitingRetries.removeIf(key -> key.message() == message);

        retrySchedules.keySet().removeIf(
            key -> key.message() == message
        );
    }

    public int waitingRetryCount() {
        return waitingRetries.size();
    }

    public void closeStream(int streamId, Throwable reason) {
        Objects.requireNonNull(reason, "reason");

        StreamState stream = streams.remove(streamId);

        if (stream != null) {
            stream.getReassembler().clear();
        }

        var failed = new ArrayList<PendingMessage>();

        var iterator = pendingMessages.entrySet().iterator();

        while (iterator.hasNext()) {
            PendingMessage message = iterator.next().getValue();

            if (message.streamId() == streamId) {
                iterator.remove();

                pendingBytes -= messageBytes(message);

                sendScheduler.removeMessage(message);
                removeRetryState(message);
                lossDetector.discardMessage(message);

                failed.add(message);
            }
        }

        failed.forEach(message -> message.fail(reason));
        if (stream != null) onStreamFailure.accept(streamId, reason);
    }

    public void closeAll(Throwable reason) {
        Objects.requireNonNull(reason, "reason");
        closed = true;

        var failed = new ArrayList<>(pendingMessages.values());

        pendingMessages.clear();
        pendingBytes = 0;
        sendScheduler.clear();
        lossDetector.clear();
        waitingRetries.clear();
        retrySchedules.clear();

        streams.values().forEach(
            stream -> stream.getReassembler().clear()
        );
        streams.clear();

        failed.forEach(message -> message.fail(reason));
    }

    int outstandingFragments() {
        int count = 0;
        for (PendingMessage message : pendingMessages.values()) count += message.outstandingCount();
        return count;
    }

    int receiverCredit(ReceiveEvents events) {
        int free = 0;
        for (StreamState stream : streams.values()) {
            if (!isManagement(stream.getStreamId())) free += stream.getReassembler().freeFragmentSlots();
        }
        return Math.min(events.freeSlots(), free);
    }

    boolean hasPendingSends(int streamId) {
        return pendingMessages.values().stream().anyMatch(message -> message.streamId() == streamId);
    }

    public int pendingMessageCount() {
        return pendingMessages.size();
    }

    public long pendingBytes() {
        return pendingBytes;
    }

    void pumpReceived(String peerId, ReceiveEvents events) {
        for (StreamState stream : streams.values()) {
            if (!isManagement(stream.getStreamId())) events.transfer(peerId, stream);
        }
    }

    public StreamState getStream(int streamId) {
        return streams.get(streamId);
    }

    public AckTracker getAckTracker() {
        return ackTracker;
    }

    public LossDetector getLossDetector() {
        return lossDetector;
    }

    public SendScheduler getSendScheduler() {
        return sendScheduler;
    }

    private static int messageBytes(PendingMessage message) {
        return message.segments().get(0).totalMessageBytes();
    }

    private void requireOpen() {
        if (closed) {
            throw error(
                ErrorCode.CANCELLED,
                "Peer state is closed.",
                false
            );
        }
    }

    private static ProtocolException error(
        ErrorCode code,
        String message,
        boolean retryable
    ) {
        return new ProtocolException(code, message, retryable);
    }

    public java.util.List<LossDetector.AckedPacket> onAuthenticatedAck(
        AckFrame ack
    ) {
        requireOpen();

        var acknowledgedPackets = lossDetector.acknowledge(ack);
        
        for (LossDetector.AckedPacket acknowledged : acknowledgedPackets) {
            LossDetector.SentPacket packet = acknowledged.packet();

            onSegmentAcknowledged(
                packet.message(),
                packet.fragmentIndex()
            );
        }

        return acknowledgedPackets;
    }

    public long allocatePacketNumber() {
        requireOpen();
        return packetNumbers.allocate();
    }
}
