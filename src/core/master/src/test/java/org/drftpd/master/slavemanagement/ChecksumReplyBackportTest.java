package org.drftpd.master.slavemanagement;

import org.drftpd.common.exceptions.RemoteIOException;
import org.drftpd.master.exceptions.SlaveResponseTimeoutException;
import org.drftpd.master.exceptions.SlaveUnavailableException;
import org.junit.jupiter.api.Test;
import java.lang.reflect.Field;
import java.net.Socket;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.atomic.AtomicLong;
import static org.junit.jupiter.api.Assertions.*;

class ChecksumReplyBackportTest {
    private RemoteSlave slave() throws Exception {
        RemoteSlave slave = new RemoteSlave("checksum-test") {
            @Override public void commit() { }
        };
        slave.setProperty("timeout", "1");
        set(slave, "_socket", new Socket() {
            @Override public boolean isConnected() { return true; }
            @Override public boolean isClosed() { return false; }
        });
        set(slave, "_indexWithCommands", new ConcurrentHashMap<>());
        set(slave, "_indexPool", new LinkedBlockingDeque<String>(256));
        return slave;
    }

    @Test void timeoutKeepsConnectionAndLateReplyReleasesIndexOnlyOnce() throws Exception {
        var slave = slave();
        var error = assertThrows(RemoteIOException.class, () -> slave.fetchChecksumFromIndex("01", 0));
        assertInstanceOf(SlaveResponseTimeoutException.class, error.getCause());
        assertTrue(slave.isOnline());
        assertTrue(slave.releaseAbandonedIndex("01", 0));
        assertFalse(slave.releaseAbandonedIndex("01", 0));
        assertEquals(1, pool(slave).size());
    }

    @Test void oldConnectionCannotConsumeOrRecycleNewConnectionIndex() throws Exception {
        var slave = slave();
        ((AtomicLong) field(slave, "_connectionGeneration")).set(1);
        assertThrows(SlaveUnavailableException.class, () -> slave.fetchChecksumFromIndex("01", 0));
        assertFalse(slave.releaseAbandonedIndex("01", 0));
        assertTrue(pool(slave).isEmpty());
        assertTrue(slave.isOnline());
    }

    @Test void boundedOutstandingTimeoutsForceReconnectRatherThanDrainPool() throws Exception {
        var slave = slave();
        for (int i = 0; i < RemoteSlave.MAX_TIMED_OUT_CHECKSUMS; i++) {
            String index = Integer.toHexString(i);
            assertThrows(RemoteIOException.class, () -> slave.fetchChecksumFromIndex(index, 0));
            assertTrue(slave.isOnline());
        }
        assertThrows(SlaveUnavailableException.class, () -> slave.fetchChecksumFromIndex("09", 0));
        assertFalse(slave.isOnline());
    }

    @SuppressWarnings("unchecked") private LinkedBlockingDeque<String> pool(RemoteSlave slave) throws Exception {
        return (LinkedBlockingDeque<String>) field(slave, "_indexPool");
    }
    private static Object field(Object target, String name) throws Exception {
        Field field = RemoteSlave.class.getDeclaredField(name); field.setAccessible(true); return field.get(target);
    }
    private static void set(Object target, String name, Object value) throws Exception {
        Field field = RemoteSlave.class.getDeclaredField(name); field.setAccessible(true); field.set(target, value);
    }
}
