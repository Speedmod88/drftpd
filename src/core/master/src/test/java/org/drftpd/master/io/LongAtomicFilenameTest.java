package org.drftpd.master.io;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class LongAtomicFilenameTest {
    @TempDir Path root;
    @Test void longValidTargetUsesShortTemporaryNameAndRetainsAtomicWriter() throws Exception {
        Path target = root.resolve("a".repeat(240));
        SafeFileOutputStream.writeAtomically(target.toFile(), out -> out.write(new byte[]{1, 2, 3}));
        assertArrayEquals(new byte[]{1, 2, 3}, Files.readAllBytes(target));
        try (var files = Files.list(root)) { assertEquals(1, files.count()); }
    }
}
