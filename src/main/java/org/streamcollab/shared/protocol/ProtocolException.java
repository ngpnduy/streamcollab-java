package org.streamcollab.shared.protocol;

public class ProtocolException extends RuntimeException {
    public enum ErrorCode {
        INVALID_REQUEST,
        AUTH_FAILED,
        SESSION_EXPIRED,
        PEER_OFFLINE,
        TIMEOUT,
        BACKPRESSURE,
        PROTOCOL_ERROR,
        FILE_REJECTED,
        HASH_MISMATCH,
        CANCELLED,
        IO_ERROR
    }

    private final ErrorCode code;
    private final boolean retryable;

    /**
     * Initialize ProtocolException.
     * 
     * @param code      From the list enum ErrorCode.
     * @param message   Detailed error message
     * @param retryable Flag identifies if error can retry or not.
     */

    public ProtocolException(ErrorCode code, String message, boolean retryable) {
        super(message);
        this.code = code;
        this.retryable = retryable;
    }

    public ProtocolException(ErrorCode code, String message, boolean retryable, Throwable cause) {
        super(message, cause);
        this.code = code;
        this.retryable = retryable;
    }

    public ErrorCode getCode() {
        return code;
    }

    public boolean isRetryable() {
        return retryable;
    }

    /**
     * Change error info into record to easily serialize into JSON 
     * notify UI or HTTP layer in the correct format {code, message, retryable}
     */
    public ErrorDetails toDetails() {
        return new ErrorDetails(code.name(), getMessage(), retryable);
    }

    public record ErrorDetails(String code, String message, boolean retryable) {}
}
