package org.streamcollab.client.files;

import java.io.IOException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;
import org.streamcollab.shared.protocol.ProtocolException;

/** Typed application failure; the HTTP adapter maps code/retryable to its error envelope. */
public final class FileFailure extends RuntimeException {
    public enum Code {
        INVALID_REQUEST, INVALID_STATE, INVALID_FILENAME, FILE_TOO_LARGE, UNKNOWN_TRANSFER,
        BACKPRESSURE, AUTH_FAILED, SESSION_EXPIRED, PEER_OFFLINE, TIMEOUT, PROTOCOL_ERROR,
        FILE_REJECTED, CHECKSUM_MISMATCH, SIZE_MISMATCH, CANCELLED, IO_ERROR,
        TRANSPORT_ERROR, CLEANUP_FAILED, NOT_READY, TRANSFER_CLOSED
    }

    private final Code code;

    public FileFailure(Code code) {
        this(code, null);
    }

    public FileFailure(Code code, Throwable cause) {
        super(code.name(), cause);
        this.code = code;
    }

    public Code code() { return code; }
    public boolean retryable() { return code == Code.BACKPRESSURE; }

    static FileFailure from(Throwable error) {
        while ((error instanceof CompletionException || error instanceof ExecutionException)
                && error.getCause() != null) error = error.getCause();
        if (error instanceof FileFailure failure) return failure;
        if (error instanceof ProtocolException protocol) {
            Code code = remoteCode(protocol.getCode().name());
            return new FileFailure(code == null ? Code.TRANSPORT_ERROR : code, error);
        }
        if (error instanceof TimeoutException) return new FileFailure(Code.TIMEOUT, error);
        if (error instanceof InterruptedException) {
            Thread.currentThread().interrupt();
            return new FileFailure(Code.SESSION_EXPIRED, error);
        }
        if (error instanceof IOException) return new FileFailure(Code.IO_ERROR, error);
        if (error instanceof IllegalArgumentException) return new FileFailure(Code.INVALID_REQUEST, error);
        return new FileFailure(Code.TRANSPORT_ERROR, error);
    }

    /** Known machine reasons are failures; an arbitrary human cancellation reason is not. */
    static Code remoteCode(String reason) {
        if ("HASH_MISMATCH".equals(reason)) return Code.CHECKSUM_MISMATCH;
        if (reason == null) return null;
        try { return Code.valueOf(reason); }
        catch (IllegalArgumentException ignored) { return null; }
    }
}
