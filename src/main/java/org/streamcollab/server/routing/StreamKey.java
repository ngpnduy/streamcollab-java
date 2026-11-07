package org.streamcollab.server.routing;

import java.util.Objects;

/**
 * Logical outbound stream chosen by the server for a message (task_assignment.md 5.2: one stream
 * for global chat, one per direct conversation, one per transfer, plus control).
 *
 * <p>The transport adapter maps each key to a transport {@code StreamId} per peer
 * ({@code openStream(peer, purpose)} on first use). Different keys never share ordering, so a
 * stalled file stream cannot delay chat.
 */
public record StreamKey(Purpose purpose, String name) {

    /** Mirrors the transport contract {@code CONTROL | CHAT | FILE}. */
    public enum Purpose {
        CONTROL, CHAT, FILE
    }

    private static final StreamKey CONTROL = new StreamKey(Purpose.CONTROL, "control");
    private static final StreamKey GLOBAL = new StreamKey(Purpose.CHAT, "global");

    public StreamKey {
        Objects.requireNonNull(purpose);
        Objects.requireNonNull(name);
    }

    /** Presence, heartbeat replies, bind replies, session end and generic errors. */
    public static StreamKey control() {
        return CONTROL;
    }

    public static StreamKey globalChat() {
        return GLOBAL;
    }

    /** Same key for both directions of a conversation between two users. */
    public static StreamKey direct(String userA, String userB) {
        String lo = userA.compareTo(userB) <= 0 ? userA : userB;
        String hi = lo.equals(userA) ? userB : userA;
        return new StreamKey(Purpose.CHAT, "dm:" + lo + ":" + hi);
    }

    public static StreamKey file(String transferId) {
        return new StreamKey(Purpose.FILE, "file:" + transferId);
    }
}
