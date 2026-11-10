package org.streamcollab.unit;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.streamcollab.client.files.FileFailure;
import org.streamcollab.client.files.ReliableFilePort;
import org.streamcollab.shared.protocol.ProtocolException;
import org.streamcollab.shared.transport.ReliableTransport;
import org.streamcollab.shared.transport.TransportEvent;
import static org.junit.jupiter.api.Assertions.*;

class ReliableFilePortTest {
    private static class Transport implements ReliableTransport {
        final AtomicInteger sends = new AtomicInteger();
        final AtomicInteger closes = new AtomicInteger();
        final CompletableFuture<Integer> opened = new CompletableFuture<>();
        final CompletableFuture<SendReceipt> receipt = new CompletableFuture<>();
        @Override public CompletionStage<Integer> openStream(String peer, StreamPurpose purpose) { return opened; }
        @Override public CompletionStage<SendReceipt> send(String peer, int stream, String id, byte[] data, Instant deadline) {
            sends.incrementAndGet();
            return receipt;
        }
        @Override public CompletionStage<TransportEvent> receive() { throw new AssertionError("Adapter must not receive"); }
        @Override public CompletionStage<Void> closeStream(String peer, int stream) {
            closes.incrementAndGet(); return CompletableFuture.completedFuture(null);
        }
        @Override public CompletionStage<Void> closePeer(String peer, String reason) { return CompletableFuture.completedFuture(null); }
    }

    @Test void closingWhileOpenIsPendingNeverSendsOrReopens() throws Exception {
        Transport transport = new Transport();
        ReliableFilePort port = new ReliableFilePort(transport, "server");
        var pending = port.chunk("file", new byte[]{1});
        port.close("file"); port.close("file");
        transport.opened.complete(3);
        var error = assertThrows(ExecutionException.class, () -> pending.toCompletableFuture().get(2, TimeUnit.SECONDS));
        assertEquals(FileFailure.Code.TRANSFER_CLOSED, ((FileFailure) error.getCause()).code());
        assertEquals(0, transport.sends.get()); assertEquals(1, transport.closes.get());
        assertThrows(FileFailure.class, () -> port.bind("file", 7));
    }

    @Test void sendAdmissionIsBoundedAndReleasedAfterAck() throws Exception {
        Transport transport = new Transport(); transport.opened.complete(3);
        ReliableFilePort port = new ReliableFilePort(transport, "server");
        List<CompletionStage<Void>> pending = new ArrayList<>();
        for (int i = 0; i < 32; i++) pending.add(port.chunk("file", new byte[]{1}));
        var error = assertThrows(ExecutionException.class, () -> port.chunk("file", new byte[]{1}).toCompletableFuture().get());
        assertEquals(FileFailure.Code.BACKPRESSURE, ((FileFailure) error.getCause()).code());
        assertEquals(32, transport.sends.get());
        transport.receipt.complete(new ReliableTransport.SendReceipt("ack", ReliableTransport.DeliveryStatus.PEER_RECEIVED));
        for (var send : pending) send.toCompletableFuture().get();
        port.chunk("file", new byte[]{1}).toCompletableFuture().get();
        assertEquals(33, transport.sends.get());
    }

    @Test void retriesRetainMessageIdentityAndOwnThePayload() throws Exception {
        var first = new CompletableFuture<ReliableTransport.SendReceipt>();
        var ids = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var payloads = new java.util.concurrent.CopyOnWriteArrayList<byte[]>();
        Transport transport = new Transport() {
            @Override public CompletionStage<SendReceipt> send(String peer, int stream, String id, byte[] data, Instant deadline) {
                ids.add(id); payloads.add(data.clone());
                return sends.incrementAndGet() == 1 ? first : CompletableFuture.completedFuture(new SendReceipt(id, DeliveryStatus.PEER_RECEIVED));
            }
        };
        transport.opened.complete(3);
        var port = new ReliableFilePort(transport, "server");
        byte[] source = {1};
        var result = port.chunk("file", source);
        source[0] = 9;
        first.completeExceptionally(new ProtocolException(ProtocolException.ErrorCode.BACKPRESSURE, "full", true));
        result.toCompletableFuture().get(2, TimeUnit.SECONDS);
        assertEquals(2, ids.size()); assertEquals(ids.get(0), ids.get(1));
        assertArrayEquals(new byte[]{1}, payloads.get(1));
        port.close("file");
    }
}
