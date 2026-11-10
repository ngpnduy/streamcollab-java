package org.streamcollab.shared.transport.internal;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.streamcollab.shared.transport.ReliableTransport.StreamPurpose;
import org.streamcollab.shared.transport.TransportEvent.MessageReceived;
import static org.junit.jupiter.api.Assertions.*;

class StreamConsumerCreditTest {
    @Test void slowFileConsumerHoldsOneSlotWhileChatProgresses() throws Exception {
        var file = new StreamState(1, StreamPurpose.FILE);
        var chat = new StreamState(3, StreamPurpose.CHAT);
        for (String id : new String[]{"f1", "f2"}) {
            file.prepareMessage(id, new byte[]{1}).forEach(file.getReassembler()::accept);
        }
        chat.prepareMessage("chat", new byte[]{2}).forEach(chat.getReassembler()::accept);
        var delivered = new LinkedBlockingQueue<String>();
        var releaseFile = new CompletableFuture<Void>();
        try (var events = new ReceiveEvents(2)) {
            events.consumeStreams(event -> {
                var id = ((MessageReceived)event).messageId();
                delivered.add(id);
                return id.equals("f1") ? releaseFile : CompletableFuture.completedFuture(null);
            });
            assertTrue(events.transfer("peer", file));
            assertEquals("f1", delivered.poll(2, TimeUnit.SECONDS));
            assertEquals(1, events.freeSlots());
            assertFalse(events.transfer("peer", file));
            assertTrue(events.transfer("peer", chat));
            assertEquals("chat", delivered.poll(2, TimeUnit.SECONDS));

            // Both admissions and the callback may run concurrently. Wait for the file's slot to return.
            releaseFile.complete(null);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (events.freeSlots() < 2 && System.nanoTime() < deadline) Thread.sleep(1);
            assertEquals(2, events.freeSlots());
            assertTrue(events.transfer("peer", file));
            assertEquals("f2", delivered.poll(2, TimeUnit.SECONDS));
        }
    }
}
