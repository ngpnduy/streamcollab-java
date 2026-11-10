package org.streamcollab.client.files;

/** Immutable local view. sha256 may be null while a local offer is being staged;
 * errorCode is null for successful/active states, otherwise a FileFailure.Code name.
 * HTTP adapters map record component names to the documented snake_case fields. */
public record TransferSnapshot(String transferId, Direction direction, String senderId,
        String recipientId, String filename, long totalBytes, long transferredBytes,
        String sha256, State state, String errorCode, boolean downloadAvailable) {
    public enum Direction { SEND, RECEIVE }
    public enum State {
        OFFERED, ACCEPTED, TRANSFERRING, VERIFYING, COMPLETED, FAILED, CANCELLED, REJECTED;
        public boolean terminal() { return ordinal() >= COMPLETED.ordinal(); }
    }
}
