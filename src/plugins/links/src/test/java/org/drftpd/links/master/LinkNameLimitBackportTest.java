package org.drftpd.links.master;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class LinkNameLimitBackportTest {
    @Test void checksUtf8BytesRatherThanCharacterCount() {
        assertFalse(LinkType.exceedsNameLimit("a".repeat(255)));
        assertTrue(LinkType.exceedsNameLimit("a".repeat(256)));
        assertFalse(LinkType.exceedsNameLimit("\u00e9".repeat(127)));
        assertTrue(LinkType.exceedsNameLimit("\u00e9".repeat(128)));
    }
}
