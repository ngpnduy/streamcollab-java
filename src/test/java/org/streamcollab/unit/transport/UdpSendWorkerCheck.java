package org.streamcollab.unit.transport;

import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import org.streamcollab.shared.protocol.AckFrame;
import org.streamcollab.shared.protocol.PacketHeader;
import org.streamcollab.shared.protocol.ProtocolLimits;
import org.streamcollab.shared.transport.ReliableTransport.SendReceipt;
import org.streamcollab.shared.transport.ReliableTransport.StreamPurpose;

import org.streamcollab.shared.transport.internal.DatagramIo;
import org.streamcollab.shared.transport.internal.PeerDispatcher;
import org.streamcollab.shared.transport.internal.PeerState;
import org.streamcollab.shared.transport.internal.UdpSendWorker;

public final class UdpSendWorkerCheck {
    public static void main(String[] args) throws Exception {
        InetAddress loopback = InetAddress.getByName("127.0.0.1");

        try (
            DatagramIo receiver = endpoint(loopback);
            UdpSendWorker worker = new UdpSendWorker(
                endpoint(loopback),
                8
            )
        ) {
            PeerState state = new PeerState("receiver");

            int streamId = state.openNewStream(StreamPurpose.CHAT);

            CompletableFuture<SendReceipt> completion =
                new CompletableFuture<>();

            long now = System.nanoTime();

            state.admitSend(
                streamId,
                "worker-message",
                new byte[] {1, 2, 3},
                now,
                TimeUnit.SECONDS.toNanos(30),
                now,
                completion
            );

            /*
             * Test-only sealer.
             * The resulting bytes are not encrypted production packets.
             */
            PeerDispatcher dispatcher = new PeerDispatcher(
                state,
                123,
                (header, plaintext) -> new byte[
                    PacketHeader.HEADER_SIZE
                        + plaintext.length
                        + ProtocolLimits.AUTH_TAG_SIZE
                ]
            );

            var port = worker.createPort(receiver.localAddress());

            check(
                dispatcher.tryDispatch(
                    port,
                    ProtocolLimits.MAX_UDP_PAYLOAD_BYTES
                ),
                "Dispatch was not accepted."
            );

            // Receive bytes sent by the real send worker.
            var received = receiver.receive();

            check(
                received.data().length > PacketHeader.HEADER_SIZE,
                "Received datagram is too short."
            );

            check(
                !completion.isDone(),
                "Socket send incorrectly completed the message."
            );

            UdpSendWorker.SendResult sendResult = awaitResult(port);

            check(sendResult.succeeded(), "UDP send failed.");
            check(port.pollResult() == null, "Result was delivered twice.");

            /*
             * Apply the I/O result on the state-owner thread.
             * Production performs this step inside PeerLoop.
             */
            dispatcher.onWriteSucceeded(
                sendResult.packetNumber(),
                sendResult.sentAtNanos()
            );

            check(
                !dispatcher.hasWriteInProgress(),
                "Write reservation leaked."
            );

            check(
                state.getLossDetector().trackedPacketCount() == 1,
                "Successful send was not tracked."
            );

            check(
                !completion.isDone(),
                "Send completed without a transport ACK."
            );

            // Simulate an authenticated ACK after send completion.
            dispatcher.onAuthenticatedAck(
                new AckFrame(
                    List.of(new AckFrame.AckRange(
                        sendResult.packetNumber(),
                        sendResult.packetNumber()
                    )),
                    0
                )
            );

            check(
                completion.get(2, TimeUnit.SECONDS)
                    .messageId().equals("worker-message"),
                "Wrong send receipt."
            );

            check(
                state.pendingMessageCount() == 0,
                "Pending message leaked."
            );

            worker.close();
            worker.termination().toCompletableFuture()
                .get(2, TimeUnit.SECONDS);

            check(!port.isOpen(), "Port remained open after shutdown.");

            System.out.println("PASS: real UDP send worker");
            System.out.println("PASS: one I/O result per attempt");
            System.out.println("PASS: send completion waits for ACK");
            System.out.println("PASS: worker shutdown");
        }

        System.out.println("ALL CHECKS PASSED");
    }

    private static DatagramIo endpoint(
        InetAddress loopback
    ) throws Exception {
        DatagramSocket socket = new DatagramSocket(
            new InetSocketAddress(loopback, 0)
        );

        try {
            socket.setSoTimeout(2000);

            return new DatagramIo(
                socket,
                ProtocolLimits.MAX_UDP_PAYLOAD_BYTES
            );
        } catch (Exception e) {
            socket.close();
            throw e;
        }
    }

    private static UdpSendWorker.SendResult awaitResult(
        UdpSendWorker.Port port
    ) {
        long started = System.nanoTime();
        long timeout = TimeUnit.SECONDS.toNanos(2);

        while (System.nanoTime() - started < timeout) {
            var result = port.pollResult();

            if (result != null) {
                return result;
            }

            // Test-only bounded polling; never busy-spin.
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
        }

        throw new AssertionError("Timed out waiting for send result.");
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}