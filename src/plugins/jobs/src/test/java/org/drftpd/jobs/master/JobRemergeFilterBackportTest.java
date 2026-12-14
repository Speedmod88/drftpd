package org.drftpd.jobs.master;

import java.util.List;
import org.drftpd.master.slavemanagement.RemoteSlave;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class JobRemergeFilterBackportTest {
    @Test void avoidsCopyingIntoRemergeButDoesNotMutateConfiguredDestinationPool() {
        RemoteSlave ready = new RemoteSlave("ready");
        RemoteSlave remerging = new RemoteSlave("remerging") {
            @Override public boolean isRemerging() { return true; }
        };
        var pool = List.of(ready, remerging);
        assertEquals(List.of(ready), JobManager.withoutRemergingSlaves(pool));
        assertEquals(2, pool.size());
    }
}
