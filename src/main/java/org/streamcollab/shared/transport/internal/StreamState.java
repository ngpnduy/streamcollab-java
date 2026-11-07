package org.streamcollab.shared.transport.internal;

import java.util.List;
import org.streamcollab.shared.protocol.MessageSegment;
import org.streamcollab.shared.transport.ReliableTransport.StreamPurpose;

public class StreamState {
    private final int streamId;
    private final StreamPurpose purpose;
    private final Reassembler reassembler;
    private long nextSendSequence = 0;

    public StreamState(int streamId, StreamPurpose purpose) {
        this.streamId = streamId;
        this.purpose = purpose;
        this.reassembler = new Reassembler();
    }

    public int getStreamId() {return streamId;}
    public StreamPurpose getPurpose() {return purpose;}
    public Reassembler getReassembler() {return reassembler;}

    public List<MessageSegment> prepareMessage(
        String messageId,
        byte[] payload        
    ) {
        List<MessageSegment> segments = Segmenter.segment(
            messageId,
            nextSendSequence,
            payload
        );

        nextSendSequence += segments.size();
        return segments;
    }
}
