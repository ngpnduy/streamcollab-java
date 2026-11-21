package org.streamcollab.unit;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import org.streamcollab.client.files.*;
import org.streamcollab.shared.congestion.AimdController;
import org.streamcollab.shared.models.*;
import org.streamcollab.shared.models.MessageSchemas.*;
import org.streamcollab.shared.protocol.*;
import org.streamcollab.shared.transport.*;
import org.streamcollab.fixtures.MockTransportPair;

class FileServiceTest {
    @TempDir Path root;
    static class Port implements FilePort {
        public CompletionStage<Void> control(String id,String to,AppMessage m) { return CompletableFuture.completedFuture(null); }
        public CompletionStage<Void> chunk(String id,byte[] data) { return CompletableFuture.completedFuture(null); }
        public void close(String id) {}
    }
    @Test void emptyAndBoundaryFilesThroughMockTransport() throws Exception {
        for(int size:new int[]{0,1,32767,32768,32769,100*1024*1024}) transfer(size);
    }
    private void transfer(int size) throws Exception {
        Path source=root.resolve("source-"+size);
        byte[] block=new byte[32768]; new Random(17).nextBytes(block);
        try(OutputStream out=Files.newOutputStream(source)) {
            for(int left=size;left>0;left-=Math.min(left,block.length)) out.write(block,0,Math.min(left,block.length));
        }
        var pair=new MockTransportPair("alice","bob");
        var pa=new ReliableFilePort(pair.client(),"bob"); var pb=new ReliableFilePort(pair.server(),"alice");
        try(var a=new FileService("alice",root,pa);var b=new FileService("bob",root,pb)) {
            String id=a.offer("bob",source).toCompletableFuture().get(20,TimeUnit.SECONDS);
            var offer=(TransportEvent.MessageReceived)pair.server().receive().toCompletableFuture().get();
            pb.bind(id,offer.streamId());
            b.incomingOffer("alice",(FileOfferBody)MessageCodec.decodeMessage(offer.payload()).body());
            b.accept(id).toCompletableFuture().get();
            var accept=(TransportEvent.MessageReceived)pair.client().receive().toCompletableFuture().get();
            var sending=a.incomingControl(id,MessageCodec.decodeMessage(accept.payload()));
            while(true) {
                var e=(TransportEvent.MessageReceived)pair.server().receive().toCompletableFuture().get(20,TimeUnit.SECONDS);
                if(e.payload()[0]==1) { b.incomingChunk(e.payload()); b.incomingChunk(e.payload()); }
                else { b.incomingControl(id,MessageCodec.decodeMessage(e.payload())).toCompletableFuture().get(); break; }
            }
            sending.toCompletableFuture().get();
            assertNotEquals(TransferSnapshot.State.COMPLETED,a.snapshot(id).state());
            var complete=(TransportEvent.MessageReceived)pair.client().receive().toCompletableFuture().get();
            a.incomingControl(id,MessageCodec.decodeMessage(complete.payload())).toCompletableFuture().get();
            assertEquals(TransferSnapshot.State.COMPLETED,a.snapshot(id).state());
            assertEquals(size,b.snapshot(id).transferredBytes());
            assertEquals(-1,Files.mismatch(source,b.download(id)));
            b.cancel(id).toCompletableFuture().get(); assertTrue(Files.exists(b.download(id)));
        }
    }
    @Test void checksumFailureTimeoutCancelAndQuota() throws Exception {
        AtomicLong clock=new AtomicLong();
        try(var service=new FileService("bob",root,new Port(),clock::get)) {
            var offer=new FileOfferBody("bad","../outside",1,1,"0".repeat(64));
            service.incomingOffer("alice",offer); service.accept("bad").toCompletableFuture().get();
            service.incomingChunk(FileChunkCodec.encode(new FileChunkBody("bad",0,0),new byte[]{42}));
            service.incomingControl("bad",new AppMessage(AppMessage.MessageType.FILE_FINISH,null,new FileFinishBody("bad"))).toCompletableFuture().get();
            assertEquals("CHECKSUM_MISMATCH",service.snapshot("bad").errorCode());
            assertThrows(FileFailure.class,()->service.download("bad"));
            for(int i=0;i<5;i++) service.incomingOffer("alice",new FileOfferBody("id"+i,"x",0,1,"0".repeat(64)));
            assertThrows(FileFailure.class,()->service.incomingOffer("alice",new FileOfferBody("overflow","x",0,1,"0".repeat(64))));
            service.cancel("id0").toCompletableFuture().get(); service.cancel("id0").toCompletableFuture().get();
            assertEquals(TransferSnapshot.State.CANCELLED,service.snapshot("id0").state());
            clock.set(TimeUnit.SECONDS.toNanos(121)); service.expire();
            assertEquals("TIMEOUT",service.snapshot("id1").errorCode());
        }
        try(var children=Files.list(root)) { assertEquals(List.of(".streamcollab-root.lock"), children.map(p -> p.getFileName().toString()).toList()); }
    }
    @Test void invalidChunkAndSessionLossCleanTemporaryFiles() throws Exception {
        var service=new FileService("bob",root,new Port());
        service.incomingOffer("alice",new FileOfferBody("bad-offset","x",4,2,"0".repeat(64)));
        service.accept("bad-offset").toCompletableFuture().get();
        service.incomingChunk(FileChunkCodec.encode(new FileChunkBody("bad-offset",1,2),new byte[]{1,2}));
        assertEquals("PROTOCOL_ERROR",service.snapshot("bad-offset").errorCode());
        service.incomingOffer("alice",new FileOfferBody("disconnect","x",4,2,"0".repeat(64)));
        service.close(); service.close();
        assertEquals("SESSION_EXPIRED",service.snapshot("disconnect").errorCode());
        try(var children=Files.list(root)) { assertEquals(List.of(".streamcollab-root.lock"), children.map(p -> p.getFileName().toString()).toList()); }
    }
    @Test void failedAcceptAndDuplicateRejectionAreTerminal() throws Exception {
        try(var service=new FileService("bob",root,new Port() {
            @Override public CompletionStage<Void> control(String id,String to,AppMessage m) {
                return CompletableFuture.failedFuture(new IOException("offline"));
            }
        })) {
            service.incomingOffer("alice",new FileOfferBody("fail","x",0,1,"0".repeat(64)));
            assertThrows(ExecutionException.class,()->service.accept("fail").toCompletableFuture().get());
            assertEquals(TransferSnapshot.State.FAILED,service.snapshot("fail").state());
        }
        try(var service=new FileService("bob",root,new Port())) {
            service.incomingOffer("alice",new FileOfferBody("reject","x",0,1,"0".repeat(64)));
            service.reject("reject","declined").toCompletableFuture().get();
            service.reject("reject","again").toCompletableFuture().get();
            assertEquals("FILE_REJECTED",service.snapshot("reject").errorCode());
        }
    }

    @Test void terminalSendFailuresAlwaysCloseStreams() throws Exception {
        for (boolean reject : new boolean[]{true, false}) {
            var closes = new java.util.concurrent.atomic.AtomicInteger();
            try (var service = new FileService("bob", root, new Port() {
                @Override public CompletionStage<Void> control(String id, String to, AppMessage message) {
                    return CompletableFuture.failedFuture(new IOException("offline"));
                }
                @Override public void close(String id) { closes.incrementAndGet(); }
            })) {
                service.incomingOffer("alice", new FileOfferBody("ending", "x", 0, 1, "0".repeat(64)));
                var result = reject ? service.reject("ending", "declined") : service.cancel("ending");
                assertThrows(ExecutionException.class, () -> result.toCompletableFuture().get(2, TimeUnit.SECONDS));
                assertEquals(1, closes.get());
                assertEquals(reject ? TransferSnapshot.State.REJECTED : TransferSnapshot.State.CANCELLED,
                        service.snapshot("ending").state());
            }
        }
    }

    @Test void completeSendFailureClosesStreamAndPreservesVerifiedDownload() throws Exception {
        var closes = new java.util.concurrent.atomic.AtomicInteger();
        try (var service = new FileService("bob", root, new Port() {
            @Override public CompletionStage<Void> control(String id, String to, AppMessage message) {
                return message.type() == AppMessage.MessageType.FILE_COMPLETE
                        ? CompletableFuture.failedFuture(new IOException("offline")) : CompletableFuture.completedFuture(null);
            }
            @Override public void close(String id) { closes.incrementAndGet(); }
        })) {
            service.incomingOffer("alice", new FileOfferBody("empty", "x", 0, 1,
                    "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"));
            service.accept("empty").toCompletableFuture().get();
            var result = service.incomingControl("empty", new AppMessage(AppMessage.MessageType.FILE_FINISH, null, new FileFinishBody("empty")));
            assertThrows(ExecutionException.class, () -> result.toCompletableFuture().get(2, TimeUnit.SECONDS));
            assertEquals(1, closes.get());
            assertEquals(TransferSnapshot.State.COMPLETED, service.snapshot("empty").state());
            assertEquals(0, Files.size(service.download("empty")));
        }
    }

    @Test void serverErrorsAreFailuresAndHumanCancellationRemainsCancellation() throws Exception {
        for (String reason : new String[]{"TIMEOUT", "PEER_OFFLINE", "HASH_MISMATCH", "BACKPRESSURE", "CANCELLED", "user cancelled"}) {
            try (var service = new FileService("bob", root, new Port())) {
                service.incomingOffer("alice", new FileOfferBody("reason", "x", 0, 1, "0".repeat(64)));
                service.incomingControl("reason", new AppMessage(AppMessage.MessageType.FILE_CANCEL, null,
                        new FileCancelBody("reason", reason))).toCompletableFuture().get();
                boolean cancelled = reason.equals("CANCELLED") || reason.equals("user cancelled");
                assertEquals(cancelled ? TransferSnapshot.State.CANCELLED : TransferSnapshot.State.FAILED,
                        service.snapshot("reason").state());
                assertEquals(cancelled ? "CANCELLED" : reason.equals("HASH_MISMATCH") ? "CHECKSUM_MISMATCH" : reason,
                        service.snapshot("reason").errorCode());
            }
        }
    }

    @Test void filenameValidationMatchesUtf8ServerLimit() throws Exception {
        try (var service = new FileService("bob", root, new Port())) {
            for (String name : new String[]{"é".repeat(128), "line\nbreak", ""}) {
                var failure = assertThrows(FileFailure.class, () -> service.incomingOffer("alice",
                        new FileOfferBody("invalid", name, 0, 1, "0".repeat(64))));
                assertEquals(FileFailure.Code.INVALID_FILENAME, failure.code());
            }
            service.incomingOffer("alice", new FileOfferBody("valid", "é".repeat(127) + "a", 0, 1, "0".repeat(64)));
            assertEquals(TransferSnapshot.State.OFFERED, service.snapshot("valid").state());
        }
    }

    @Test void failedServerOfferIsNotDisplayedAsUserRejection() throws Exception {
        try (var service = new FileService("alice", root, new Port())) {
            Path source = Files.write(root.resolve("source"), new byte[]{1});
            String id = service.offer("bob", source).toCompletableFuture().get();
            service.incomingControl(id, new AppMessage(AppMessage.MessageType.FILE_REJECT, null,
                    new FileRejectBody(id, "PEER_OFFLINE"))).toCompletableFuture().get();
            assertEquals(TransferSnapshot.State.FAILED, service.snapshot(id).state());
            assertEquals("PEER_OFFLINE", service.snapshot(id).errorCode());
        }
    }

    @Test void conflictingDuplicateAndHashIoFailureAreContained() throws Exception {
        try (var service = new FileService("bob", root, new Port())) {
            service.incomingOffer("alice", new FileOfferBody("duplicate", "x", 1, 1, "0".repeat(64)));
            service.accept("duplicate").toCompletableFuture().get();
            service.incomingChunk(FileChunkCodec.encode(new FileChunkBody("duplicate", 0, 0), new byte[]{1}));
            service.incomingChunk(FileChunkCodec.encode(new FileChunkBody("duplicate", 0, 0), new byte[]{2}));
            assertEquals("PROTOCOL_ERROR", service.snapshot("duplicate").errorCode());
            service.incomingOffer("alice", new FileOfferBody("missing", "x", 0, 1, "0".repeat(64)));
            service.accept("missing").toCompletableFuture().get();
            try (var files = Files.walk(root)) {
                for (Path path : files.filter(p -> p.getFileName().toString().equals("missing.part")).toList()) Files.delete(path);
            }
            assertThrows(ExecutionException.class, () -> service.incomingControl("missing",
                    new AppMessage(AppMessage.MessageType.FILE_FINISH, null, new FileFinishBody("missing"))).toCompletableFuture().get());
            assertEquals(TransferSnapshot.State.FAILED, service.snapshot("missing").state());
            assertEquals("IO_ERROR", service.snapshot("missing").errorCode());
        }
    }
}
