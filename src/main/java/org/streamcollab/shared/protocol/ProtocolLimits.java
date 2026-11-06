package org.streamcollab.shared.protocol;

public final class ProtocolLimits {
    
    private ProtocolLimits() {
        // Prevent instantiation
    }

    public static final int MAX_UDP_PAYLOAD_BYTES = 1200;
    
    public static final int AUTH_TAG_SIZE = 16;

    public static final int MAX_PACKET_PLAINTEXT_BYTES = MAX_UDP_PAYLOAD_BYTES - PacketHeader.HEADER_SIZE - AUTH_TAG_SIZE;
    
    public static final int MAX_APP_MESSAGE_BYTES = 64 * 1024;

    public static final int MAX_MESSAGE_ID_BYTES = 128;

    /*
    * Metadata segment:
    * messageIdLength: 2
    * messageId:      max 128
    * firstSequence:  8
    * fragmentIndex:  4
    * fragmentCount:  4
    * totalBytes:     4
    */
    public static final int MAX_SEGMENT_METADATA_BYTES = 2 + MAX_MESSAGE_ID_BYTES + 8 + 4 + 4 + 4;

    public static final int MAX_SEGMENT_DATA_BYTES = MAX_PACKET_PLAINTEXT_BYTES - MAX_SEGMENT_METADATA_BYTES;

    public static final int MAX_REASSEMBLY_MESSAGES = 8;

    public static final int MAX_FILE_CHUNK_SIZE = MAX_APP_MESSAGE_BYTES - 155; // Khoảng 1000 bytes an toàn cho binary data
    
    public static final int MAX_FILENAME_LENGTH = 255;
    
    public static final long MAX_FILE_SIZE_BYTES = 100 * 1024 * 1024;
    
    public static final int MAX_ACTIVE_TRANSFERS = 5;
    
    public static final int MAX_QUEUE_PACKETS = 1024; 
    
    public static final int MAX_EVENT_RETENTION = 500;
    
    public static final long COMMAND_DEDUPLICATION_WINDOW_MS = 10_000;
}