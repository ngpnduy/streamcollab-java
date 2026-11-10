package org.streamcollab.unit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.*;
import org.streamcollab.client.files.*;
import org.streamcollab.shared.congestion.AimdController;
import org.streamcollab.shared.transport.TransportFeedback;

class AimdControllerTest {
    @Test void pacingRecoveryAndLateAck() {
        AimdController c=new AimdController(100_000_000);
        assertEquals(2400,c.allowedBytes(0,0));
        var a=new TransportFeedback.Packet(0,1200,0);
        var b=new TransportFeedback.Packet(1,1200,0);
        c.sent(a); c.sent(b); assertEquals(0,c.allowedBytes(0,2400));
        assertTrue(c.allowedBytes(100_000_000,2400)>0);
        c.lost(a); assertEquals(6000,c.congestionWindowBytes());
        c.lost(b); assertEquals(6000,c.congestionWindowBytes());
        c.acknowledged(a,200_000_000,true); assertEquals(6000,c.congestionWindowBytes());
        c.discarded(b); assertEquals(0,c.allowedBytes(200_000_000,6000));
        c.pathReset(); assertEquals(12000,c.congestionWindowBytes());
    }
}
