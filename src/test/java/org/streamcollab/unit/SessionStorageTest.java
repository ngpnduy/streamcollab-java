package org.streamcollab.unit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.*;
import org.streamcollab.client.files.*;
import org.streamcollab.shared.congestion.AimdController;
import org.streamcollab.shared.transport.TransportFeedback;

class SessionStorageTest {
    @TempDir Path root;
    @Test void startupReapsOnlyMarkedAbandonedStorage() throws Exception {
        Path stale=Files.createDirectory(root.resolve("file-session-stale"));
        Files.createFile(stale.resolve(".streamcollab-owner")); Files.writeString(stale.resolve("partial"),"unfinished");
        Path unrelated=Files.createDirectory(root.resolve("file-session-unmarked"));
        // Older ownership markers must not authorize deletion by the renamed storage implementation.
        Path legacy=Files.createDirectory(root.resolve("file-session-legacy"));
        Files.createFile(legacy.resolve(".member4-owner"));
        Files.writeString(legacy.resolve("payload"), "owned by an older agent");
        try(var service=new FileService("bob",root,new FileServiceTest.Port())) {
            assertFalse(Files.exists(stale)); assertTrue(Files.exists(unrelated));
            assertEquals("owned by an older agent", Files.readString(legacy.resolve("payload")));
        }
    }
}
