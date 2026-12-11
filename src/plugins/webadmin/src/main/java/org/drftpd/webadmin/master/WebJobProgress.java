package org.drftpd.webadmin.master;

final class WebJobProgress {
    record Snapshot(String phase, long completed, Long total, String current, long updatedAt) { }
    private Snapshot state = new Snapshot("Queued", 0, null, "", System.currentTimeMillis());

    synchronized void update(String phase, long completed, Long total, String current) {
        if (completed < 0 || (total != null && (total < 0 || completed > total)))
            throw new IllegalArgumentException("Invalid job progress counters");
        state = new Snapshot(phase, completed, total, bounded(current), System.currentTimeMillis());
    }

    synchronized void detail(String current) {
        state = new Snapshot(state.phase(), state.completed(), state.total(), bounded(current), System.currentTimeMillis());
    }

    synchronized Snapshot snapshot() { return state; }

    private static String bounded(String value) {
        return value == null ? "" : value.substring(0, Math.min(value.length(), 4096));
    }
}
