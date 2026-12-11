package org.drftpd.webadmin.master;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class WebJobProgressTest {
    @Test void unknownTotalsRemainUnknownAndPollingDoesNotSimulateWork() {
        var progress = new WebJobProgress();
        assertEquals("Queued", progress.snapshot().phase());
        progress.update("Scanning VFS index", 2000, null, "/SECTION");
        var snapshot = progress.snapshot();
        assertNull(snapshot.total());
        assertEquals(2000, snapshot.completed());
        assertSame(snapshot, progress.snapshot());
        assertEquals(snapshot.updatedAt(), progress.snapshot().updatedAt());
    }

    @Test void fileUpdatesPreserveCountersAndBoundDetailSize() {
        var progress = new WebJobProgress();
        progress.update("Verifying releases", 2, 5L, "");
        progress.detail("Checking CRC: /SECTION/Release-GRP/file.rar");
        assertEquals(2, progress.snapshot().completed());
        assertEquals(5L, progress.snapshot().total());
        assertTrue(progress.snapshot().current().startsWith("Checking CRC:"));
        progress.detail("x".repeat(5000));
        assertEquals(4096, progress.snapshot().current().length());
        assertThrows(IllegalArgumentException.class, () -> progress.update("invalid", 6, 5L, ""));
        assertThrows(IllegalArgumentException.class, () -> progress.update("invalid", -1, null, ""));
    }
}
