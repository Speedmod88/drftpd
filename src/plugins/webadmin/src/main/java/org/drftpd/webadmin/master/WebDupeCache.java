package org.drftpd.webadmin.master;

import com.google.gson.Gson;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/** Bounded on-disk review snapshots, never an authority for destructive actions. */
final class WebDupeCache {
    static final int MAX_BYTES = 16 * 1024 * 1024;
    private static final String BOOT = UUID.randomUUID().toString();
    private static final AtomicLong REVISION = new AtomicLong();
    private static volatile long changedAt = System.currentTimeMillis();
    private final Path root;
    private final int maximum;
    private final long refreshMs;
    private final Gson gson = new Gson();
    private final Map<String, Scope> scopes = new LinkedHashMap<>();

    record Scope(String username, String path, int limit, long refreshedAt, String revision) { }
    record Snapshot(int version, Scope scope, List<WebAdminDupe.Row> rows) { }

    WebDupeCache(Path root, int maximum, long refreshMs) {
        this.root = root;
        this.maximum = maximum;
        this.refreshMs = refreshMs;
    }

    static void invalidate() { REVISION.incrementAndGet(); changedAt = System.currentTimeMillis(); }
    static String revision() { return BOOT + ":" + REVISION.get(); }
    static boolean stale(Scope scope, long now, long refreshMs) {
        return !revision().equals(scope.revision()) || now - scope.refreshedAt() >= refreshMs;
    }

    synchronized void load() throws IOException {
        directory();
        try (var files = Files.list(root)) {
            for (Path file : files.filter(p -> p.getFileName().toString().matches("[a-f0-9]{64}\\.json\\.gz"))
                    .sorted(Comparator.comparingLong(this::modified).reversed()).toList()) {
                if (scopes.size() >= maximum) { Files.deleteIfExists(file); continue; }
                try {
                    Snapshot snapshot = read(file);
                    String key = key(snapshot.scope().username(), snapshot.scope().path(), snapshot.scope().limit());
                    if (!file.equals(file(key))) throw new IOException("Invalid cache identity");
                    scopes.put(key, snapshot.scope());
                } catch (IOException | RuntimeException e) { Files.deleteIfExists(file); }
            }
        }
    }

    synchronized Snapshot get(String username, String path, int limit) throws IOException {
        String key = key(username, path, limit);
        if (!scopes.containsKey(key)) return null;
        try { return read(file(key)); }
        catch (IOException | RuntimeException e) {
            scopes.remove(key);
            Files.deleteIfExists(file(key));
            throw new IOException("DUPE2 snapshot unavailable; a fresh scan is required", e);
        }
    }

    synchronized Scope scope(String username, String path, int limit) { return scopes.get(key(username, path, limit)); }

    synchronized void save(Scope scope, List<WebAdminDupe.Row> rows) throws IOException {
        if (!scope.path().startsWith("/") || scope.limit() < 1 || scope.limit() > 1000)
            throw new IOException("Invalid cache scope");
        byte[] bytes = gson.toJson(new Snapshot(1, scope, List.copyOf(rows))).getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_BYTES) throw new IOException("DUPE2 snapshot exceeds 16 MiB; result was not cached");
        directory();
        String key = key(scope.username(), scope.path(), scope.limit());
        Path temp = Files.createTempFile(root, "dupe-", ".tmp");
        try {
            try (var out = new GZIPOutputStream(Files.newOutputStream(temp))) { out.write(bytes); }
            try { Files.move(temp, file(key), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
            catch (AtomicMoveNotSupportedException e) { Files.move(temp, file(key), StandardCopyOption.REPLACE_EXISTING); }
        } finally { Files.deleteIfExists(temp); }
        scopes.put(key, scope);
        while (scopes.size() > maximum) {
            String oldest = scopes.entrySet().stream().min(Comparator.comparingLong(e -> e.getValue().refreshedAt())).orElseThrow().getKey();
            scopes.remove(oldest);
            Files.deleteIfExists(file(oldest));
        }
    }

    synchronized List<Scope> due(long now) {
        return scopes.values().stream().filter(scope -> stale(scope, now, refreshMs))
                .filter(scope -> now - scope.refreshedAt() >= 60_000)
                .filter(scope -> now - changedAt >= 30_000 || now - scope.refreshedAt() >= refreshMs)
                .sorted(Comparator.comparingLong(Scope::refreshedAt)).toList();
    }

    private Snapshot read(Path file) throws IOException {
        if (Files.isSymbolicLink(file) || !Files.isRegularFile(file) || Files.size(file) > MAX_BYTES)
            throw new IOException("Invalid DUPE2 snapshot");
        byte[] bytes;
        try (var in = new GZIPInputStream(Files.newInputStream(file))) { bytes = in.readNBytes(MAX_BYTES + 1); }
        if (bytes.length > MAX_BYTES) throw new IOException("DUPE2 snapshot too large");
        Snapshot snapshot = gson.fromJson(new String(bytes, StandardCharsets.UTF_8), Snapshot.class);
        if (snapshot == null || snapshot.version() != 1 || snapshot.scope() == null || snapshot.rows() == null
                || snapshot.scope().username() == null || snapshot.scope().path() == null
                || !snapshot.scope().path().startsWith("/") || snapshot.scope().limit() < 1 || snapshot.scope().limit() > 1000)
            throw new IOException("Incomplete DUPE2 snapshot");
        return snapshot;
    }

    private void directory() throws IOException {
        if (Files.isSymbolicLink(root)) throw new IOException("Invalid DUPE2 cache directory");
        Files.createDirectories(root);
    }
    private Path file(String key) { return root.resolve(key + ".json.gz"); }
    private long modified(Path file) {
        try { return Files.getLastModifiedTime(file, LinkOption.NOFOLLOW_LINKS).toMillis(); }
        catch (IOException e) { return 0; }
    }
    private String key(String username, String path, int limit) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(gson.toJson(List.of(username, path, limit)).getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
}
