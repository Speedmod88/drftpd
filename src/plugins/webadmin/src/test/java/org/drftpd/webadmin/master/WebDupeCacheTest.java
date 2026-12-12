package org.drftpd.webadmin.master;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.zip.GZIPOutputStream;
import org.drftpd.autofreespace.master.Dupe2Utils;
import org.drftpd.master.usermanager.User;
import org.drftpd.master.vfs.DirectoryHandle;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class WebDupeCacheTest {
    @TempDir Path root;
    private static final WebAdminDupe.Row ROW = new WebAdminDupe.Row("/TV/Example.S01E01-GRP", "example.s01e01",
            "UNKNOWN", 120, false, null, 0, 0, 100L, 1000L, null);

    @Test void compressedSnapshotsSurviveRestartAndIsolateAccountPathAndLimit() throws Exception {
        var cache = new WebDupeCache(root, 4, 900_000);
        cache.save(scope("operator", "/TV", 10), List.of(ROW));
        assertNull(cache.get("other", "/TV", 10));
        assertNull(cache.get("operator", "/MOVIES", 10));
        assertNull(cache.get("operator", "/TV", 20));
        var restarted = new WebDupeCache(root, 4, 900_000);
        restarted.load();
        assertEquals(List.of(ROW), restarted.get("operator", "/TV", 10).rows());
        try (var files = Files.list(root)) {
            var paths = files.toList();
            assertEquals(1, paths.size());
            assertTrue(paths.get(0).toString().endsWith(".json.gz"));
            assertTrue(Files.size(paths.get(0)) < 500);
        }
    }

    @Test void detectsCrossSectionInvalidationAgeAndOldBootSnapshots() throws Exception {
        long now = System.currentTimeMillis();
        var current = scope("operator", "/TV", 10);
        assertFalse(WebDupeCache.stale(current, now, 900_000));
        WebDupeCache.invalidate();
        assertTrue(WebDupeCache.stale(current, now, 900_000));
        var oldBoot = new WebDupeCache.Scope("operator", "/TV", 10, now, "previous-boot:0");
        assertTrue(WebDupeCache.stale(oldBoot, now, 900_000));
        assertTrue(WebDupeCache.stale(scope("operator", "/TV", 10), now + 900_001, 900_000));
    }

    @Test void boundsRetentionAndDoesNotRefreshEveryUpload() throws Exception {
        var cache = new WebDupeCache(root, 2, 900_000);
        long now = System.currentTimeMillis();
        cache.save(new WebDupeCache.Scope("operator", "/OLD", 10, now - 1000, WebDupeCache.revision()), List.of());
        cache.save(scope("operator", "/TV", 10), List.of(ROW));
        cache.save(scope("operator", "/MOVIES", 10), List.of(ROW));
        assertNull(cache.get("operator", "/OLD", 10));
        WebDupeCache.invalidate();
        assertTrue(cache.due(now).isEmpty());
        assertEquals(2, cache.due(now + 900_001).size());
        var restarted = new WebDupeCache(root, 1, 900_000);
        restarted.load();
        try (var files = Files.list(root)) { assertEquals(1, files.count()); }
    }

    @Test void corruptAndOversizedCompressedFilesDoNotPreventFutureScans() throws Exception {
        var cache = new WebDupeCache(root, 2, 900_000);
        cache.save(scope("operator", "/TV", 10), List.of(ROW));
        Path file;
        try (var files = Files.list(root)) { file = files.findFirst().orElseThrow(); }
        Files.writeString(file, "not gzip");
        assertThrows(IOException.class, () -> cache.get("operator", "/TV", 10));
        assertNull(cache.get("operator", "/TV", 10));
        cache.save(scope("operator", "/TV", 10), List.of(ROW));
        try (var out = new GZIPOutputStream(Files.newOutputStream(file))) {
            byte[] chunk = new byte[8192];
            for (int i = 0; i <= WebDupeCache.MAX_BYTES / chunk.length; i++) out.write(chunk);
        }
        assertThrows(IOException.class, () -> cache.get("operator", "/TV", 10));
        cache.save(scope("operator", "/TV", 10), List.of(ROW));
        assertEquals(List.of(ROW), cache.get("operator", "/TV", 10).rows());
    }

    @Test void defaultsAndBoundsAreExplicit() {
        var settings = new WebAdminSettings(new Properties());
        assertTrue(settings.dupeCacheEnabled);
        assertTrue(settings.dupeCacheBackground);
        assertEquals(32, settings.dupeCacheMaximum);
        assertEquals(900_000, settings.dupeCacheRefreshMs);
        for (var pair : List.of(Map.entry("dupe2.cache.scopes", "0"),
                Map.entry("dupe2.cache.scopes", "129"), Map.entry("dupe2.cache.refresh.minutes", "0"))) {
            var properties = new Properties(); properties.setProperty(pair.getKey(), pair.getValue());
            assertThrows(IllegalArgumentException.class, () -> new WebAdminSettings(properties));
        }
    }

    @Test void eventSubscribersInvalidateAcrossBothVfsQueues() {
        var main = new org.bushe.swing.event.ThreadSafeEventService();
        var slow = new org.bushe.swing.event.ThreadSafeEventService();
        var plugin = new WebAdminPlugin();
        try (var locator = mockStatic(org.bushe.swing.event.EventServiceLocator.class)) {
            locator.when(() -> org.bushe.swing.event.EventServiceLocator.getEventService(anyString()))
                    .thenAnswer(call -> org.drftpd.master.GlobalContext.SERVICE_NAME_EVENT_BUS_SLOWEST
                            .equals(call.getArgument(0)) ? slow : main);
            locator.when(org.bushe.swing.event.EventServiceLocator::getEventBusService).thenReturn(main);
            org.bushe.swing.event.annotation.AnnotationProcessor.process(plugin);
            try {
                String revision = WebDupeCache.revision();
                main.publish(mock(org.drftpd.master.vfs.event.VirtualFileSystemInodeRefreshEvent.class));
                assertNotEquals(revision, WebDupeCache.revision());
                revision = WebDupeCache.revision();
                slow.publish(mock(org.drftpd.master.vfs.event.VirtualFileSystemSizeEvent.class));
                assertNotEquals(revision, WebDupeCache.revision());
                revision = WebDupeCache.revision();
                main.publish(mock(org.drftpd.master.event.TransferEvent.class));
                assertNotEquals(revision, WebDupeCache.revision());
            } finally { org.bushe.swing.event.annotation.AnnotationProcessor.unprocess(plugin); }
        }
    }

    @Test void serverCacheHitSkipsDiscoveryButRechecksVisibilityAndRefreshBypassesCache() throws Exception {
        var panel = panel();
        var user = mock(User.class);
        var directory = mock(DirectoryHandle.class);
        try (var data = mockStatic(WebAdminDupe.class)) {
            data.when(() -> WebAdminDupe.user("operator")).thenReturn(user);
            data.when(() -> WebAdminDupe.directory(user, "/TV")).thenReturn(directory);
            data.when(() -> WebAdminDupe.directory(user, ROW.path())).thenReturn(directory);
            data.when(() -> WebAdminDupe.scan(eq("operator"), eq("/TV"), eq(10), any(WebJobProgress.class)))
                    .thenReturn(List.of(ROW));
            Object first = job("operator"); scan(panel, first, false);
            Object second = job("operator"); scan(panel, second, false);
            assertEquals(List.of(ROW), field(second, "dupeResults"));
            assertEquals(true, ((Map<?, ?>) field(second, "cache")).get("hit"));
            data.verify(() -> WebAdminDupe.scan(eq("operator"), eq("/TV"), eq(10), any(WebJobProgress.class)), times(1));
            data.when(() -> WebAdminDupe.directory(user, ROW.path())).thenThrow(new IOException("Hidden now"));
            Object hidden = job("operator"); scan(panel, hidden, false);
            assertEquals(List.of(), field(hidden, "dupeResults"));
            scan(panel, job("operator"), true);
            data.verify(() -> WebAdminDupe.scan(eq("operator"), eq("/TV"), eq(10), any(WebJobProgress.class)), times(2));
        } finally { panel.stop(); }
    }

    @Test void backgroundRefreshUsesIdleReviewWorkerAndBacksOffAfterFailure() throws Exception {
        var panel = panel();
        var executor = mock(ThreadPoolExecutor.class);
        doAnswer(call -> { ((Runnable) call.getArgument(0)).run(); return null; }).when(executor).execute(any(Runnable.class));
        set(panel, "dupeExecutor", executor);
        var cache = (WebDupeCache) field(panel, "dupeCache");
        cache.save(new WebDupeCache.Scope("operator", "/TV", 10, System.currentTimeMillis() - 1_000_000,
                "previous-boot:0"), List.of(ROW));
        var tick = WebAdminServer.class.getDeclaredMethod("refreshDupeCache"); tick.setAccessible(true);
        try (var data = mockStatic(WebAdminDupe.class)) {
            when(executor.getActiveCount()).thenReturn(1);
            tick.invoke(panel);
            verify(executor, never()).execute(any());
            when(executor.getActiveCount()).thenReturn(0);
            when(executor.getQueue()).thenReturn(new java.util.concurrent.ArrayBlockingQueue<>(4));
            data.when(() -> WebAdminDupe.user("operator")).thenThrow(new IOException("Account no longer allowed"));
            tick.invoke(panel); tick.invoke(panel);
            verify(executor, times(1)).execute(any());
            @SuppressWarnings("unchecked") var jobs = (Map<String, Object>) field(panel, "jobs");
            assertEquals(1, jobs.size());
            Object refresh = jobs.values().iterator().next();
            assertEquals("failed", field(refresh, "state"));
            assertEquals(true, field(refresh, "background"));
        } finally { panel.stop(); }
    }

    @Test void cachedReadsDoNotWaitBehindBackgroundScanAndCorruptionFallsBackToScanQueue() throws Exception {
        var panel = panel();
        var review = mock(ThreadPoolExecutor.class);
        var reader = mock(ThreadPoolExecutor.class);
        doAnswer(call -> { ((Runnable) call.getArgument(0)).run(); return null; }).when(reader).execute(any(Runnable.class));
        set(panel, "dupeExecutor", review); set(panel, "dupeCacheReader", reader);
        var cache = (WebDupeCache) field(panel, "dupeCache");
        cache.save(scope("operator", "/TV", 10), List.of(ROW));
        Runnable fallback = mock(Runnable.class);
        var user = mock(User.class);
        var directory = mock(DirectoryHandle.class);
        Object first = job("operator");
        var route = WebAdminServer.class.getDeclaredMethod("executeDupeJob", first.getClass(), String.class,
                int.class, boolean.class, Runnable.class); route.setAccessible(true);
        try (var data = mockStatic(WebAdminDupe.class)) {
            data.when(() -> WebAdminDupe.user("operator")).thenReturn(user);
            data.when(() -> WebAdminDupe.directory(eq(user), anyString())).thenReturn(directory);
            route.invoke(panel, first, "/TV", 10, false, fallback);
            assertEquals("completed", field(first, "state"));
            assertEquals(List.of(ROW), field(first, "dupeResults"));
            verify(review, never()).execute(any());
            try (var files = Files.list(root.resolve("dupe-cache"))) {
                Files.writeString(files.findFirst().orElseThrow(), "corrupt");
            }
            Object second = job("operator");
            route.invoke(panel, second, "/TV", 10, false, fallback);
            assertEquals("queued", field(second, "state"));
            verify(review).execute(fallback);
            verify(fallback, never()).run();
        } finally { panel.stop(); }
    }

    @Test void destructivePreflightRejectsChangedGroupsAndIgnoresWebOnlyScore() throws Exception {
        var user = mock(User.class);
        var directory = mock(DirectoryHandle.class);
        var result = new Dupe2Utils.ReviewResult(ROW.path(), ROW.key(), ROW.status(), ROW.score(), ROW.eligible());
        var webScored = new WebAdminDupe.Row(ROW.path(), ROW.key(), ROW.status(), ROW.score(), ROW.eligible(),
                ROW.completionPercent(), ROW.completedFiles(), ROW.totalFiles(), ROW.sizeBytes(), ROW.addedAt(), 999);
        try (var data = mockStatic(WebAdminDupe.class); var duplicates = mockStatic(Dupe2Utils.class)) {
            data.when(() -> WebAdminDupe.revalidate(anyString(), anyList(), anyList())).thenCallRealMethod();
            data.when(() -> WebAdminDupe.user("operator")).thenReturn(user);
            data.when(() -> WebAdminDupe.directory(user, ROW.path())).thenReturn(directory);
            data.when(() -> WebAdminDupe.row(result)).thenReturn(ROW);
            duplicates.when(() -> Dupe2Utils.reviewDuplicates(List.of(ROW.path()), 1000, true)).thenReturn(List.of(result));
            WebAdminDupe.revalidate("operator", List.of(ROW.path()), List.of(webScored));
            duplicates.when(() -> Dupe2Utils.reviewDuplicates(List.of(ROW.path()), 1000, true)).thenReturn(List.of());
            assertThrows(IOException.class, () -> WebAdminDupe.revalidate("operator", List.of(ROW.path()), List.of(webScored)));
        }
    }

    private WebAdminServer panel() {
        var properties = new Properties();
        properties.setProperty("srrdb.state.file", root.resolve("srrdb.json").toString());
        return new WebAdminServer(new WebAdminSettings(properties));
    }
    private WebDupeCache.Scope scope(String user, String path, int limit) {
        return new WebDupeCache.Scope(user, path, limit, System.currentTimeMillis(), WebDupeCache.revision());
    }
    private Object job(String user) throws Exception {
        var type = Class.forName(WebAdminServer.class.getName() + "$CommandJob");
        var constructor = type.getDeclaredConstructor(String.class, String.class, String.class); constructor.setAccessible(true);
        return constructor.newInstance(UUID.randomUUID().toString(), user, "DUPE2 scan /TV");
    }
    private void scan(WebAdminServer panel, Object job, boolean refresh) throws Exception {
        var method = WebAdminServer.class.getDeclaredMethod("scanDupe", job.getClass(), String.class, int.class, boolean.class);
        method.setAccessible(true); method.invoke(panel, job, "/TV", 10, refresh);
    }
    private static Object field(Object object, String name) throws Exception {
        var field = object.getClass().getDeclaredField(name); field.setAccessible(true); return field.get(object);
    }
    private static void set(Object object, String name, Object value) throws Exception {
        var field = object.getClass().getDeclaredField(name); field.setAccessible(true); field.set(object, value);
    }
}
