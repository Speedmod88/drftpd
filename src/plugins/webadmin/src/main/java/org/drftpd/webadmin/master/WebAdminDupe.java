package org.drftpd.webadmin.master;

import org.drftpd.autofreespace.master.Dupe2Utils;
import org.drftpd.master.GlobalContext;
import org.drftpd.master.indexation.AdvancedSearchParams;
import org.drftpd.master.indexation.IndexEngineInterface;
import org.drftpd.master.usermanager.User;
import org.drftpd.master.vfs.DirectoryHandle;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

final class WebAdminDupe {
    private static final org.apache.logging.log4j.Logger logger =
            org.apache.logging.log4j.LogManager.getLogger(WebAdminDupe.class);
    static final int DISCOVERY_PAGE_SIZE = 1000;
    private WebAdminDupe() { }

    record Row(String path, String key, String status, int score, boolean eligible,
               Integer completionPercent, long completedFiles, long totalFiles, Long sizeBytes,
               Long addedAt, Integer webScore) {
        Row shared() {
            return new Row(path, key, status, score, eligible, completionPercent, completedFiles, totalFiles,
                    sizeBytes, addedAt, null);
        }
    }

    static Row row(Dupe2Utils.ReviewResult result) {
        var directory = new DirectoryHandle(result.path());
        var progress = WebAdminDupeProgress.read(directory);
        return new Row(result.path(), result.key(), WebAdminDupeStatus.label(directory, result.status()), result.score(), result.eligible(),
                progress.percent(), progress.completed(), progress.total(), releaseSize(directory), releaseAddedAt(directory), null);
    }

    static Long releaseAddedAt(DirectoryHandle directory) {
        try {
            long addedAt = directory.creationTime();
            return addedAt > 0 ? addedAt : null;
        } catch (java.io.FileNotFoundException e) {
            return null;
        }
    }

    static Long releaseSize(DirectoryHandle directory) {
        try {
            long size = directory.getSize();
            return size >= 0 ? size : null;
        } catch (java.io.FileNotFoundException e) {
            return null;
        }
    }

    static User user(String name) throws Exception {
        if (Thread.currentThread().isInterrupted()) throw new IOException("Job stopped");
        User user = GlobalContext.getGlobalContext().getUserManager().getUserByNameIncludeDeleted(name);
        if (user.isDeleted() || !user.isMemberOf("siteop") || !GlobalContext.getConfig().isLoginAllowed(user)) {
            throw new IOException("Siteop access is no longer available");
        }
        return user;
    }

    static DirectoryHandle directory(User user, String path) throws IOException {
        SrrdbRecovery.validatePath(path);
        DirectoryHandle current = GlobalContext.getGlobalContext().getRoot();
        for (String part : path.split("/")) {
            if (part.isEmpty()) continue;
            var child = current.getInodeHandle(part, user);
            if (!child.isDirectory() || child.isLink()) throw new IOException("Not a physical VFS directory: " + path);
            current = (DirectoryHandle) child;
        }
        if (current.isHidden(user)) throw new IOException("Directory unavailable");
        return current;
    }

    static int limit(Integer value) {
        int limit = value == null ? 10 : value;
        if (limit < 1 || limit > 1000) throw new IllegalArgumentException("Limit must be between 1 and 1000");
        return limit;
    }

    static List<Row> scan(String username, String path, int limit) throws Exception {
        return scan(username, path, limit, new WebJobProgress());
    }

    static List<Row> scan(String username, String path, int limit, WebJobProgress progress) throws Exception {
        User user = user(username);
        progress.update("Finding matching releases", 0, null, path);
        if (!path.startsWith("/")) {
            List<Row> visible = new ArrayList<>();
            var reviewed = Dupe2Utils.reviewRelease(path, limit);
            int done = 0;
            progress.update("Reading release metadata", 0, (long) reviewed.size(), "");
            for (var result : reviewed) {
                try { directory(user, result.path()); visible.add(row(result)); }
                catch (IOException ignored) { }
                progress.update("Reading release metadata", ++done, (long) reviewed.size(), "");
            }
            return visible;
        }
        List<String> candidates = indexedDirectories(username, path, progress);
        List<Row> results = new ArrayList<>();
        progress.update("Matching duplicate groups", 0, null, path);
        var reviewed = Dupe2Utils.reviewWeb(candidates, limit);
        int done = 0;
        progress.update("Reading release metadata", 0, (long) reviewed.size(), "");
        for (var result : reviewed) {
            try { directory(user, result.path()); results.add(row(result)); }
            catch (IOException ignored) { }
            progress.update("Reading release metadata", ++done, (long) reviewed.size(), "");
        }
        logger.info("DUPE2 section scan: user={} scope={} indexedDirectories={} resultReleases={} groupLimit={} crossSectionMatches=true",
                username, path, candidates.size(), results.size(), limit);
        return results;
    }

    static List<String> indexedDirectories(String username, String path) throws Exception {
        return indexedDirectories(username, path, new WebJobProgress());
    }

    private static List<String> indexedDirectories(String username, String path, WebJobProgress progress) throws Exception {
        User user = user(username);
        DirectoryHandle root = directory(user, path);
        List<String> candidates = new ArrayList<>();
        var indexed = indexedDirectoryPaths(root, GlobalContext.getGlobalContext().getIndexEngine(), progress);
        int done = 0;
        progress.update("Checking release paths", 0, (long) indexed.size(), path);
        for (String candidate : indexed) {
            if (Thread.currentThread().isInterrupted()) throw new IOException("Scan stopped");
            try { candidates.add(directory(user, candidate).getPath()); }
            catch (IOException ignored) { }
            progress.update("Checking release paths", ++done, (long) indexed.size(), path);
        }
        return candidates;
    }

    static List<String> indexedDirectoryPaths(DirectoryHandle root, IndexEngineInterface index) throws Exception {
        return indexedDirectoryPaths(root, index, new WebJobProgress());
    }

    static List<String> indexedDirectoryPaths(DirectoryHandle root, IndexEngineInterface index, WebJobProgress progress) throws Exception {
        AdvancedSearchParams params = new AdvancedSearchParams();
        params.setInodeType(AdvancedSearchParams.InodeType.DIRECTORY);
        params.setSortField("fullPath");
        params.setLimit(DISCOVERY_PAGE_SIZE);
        List<String> candidates = new ArrayList<>();
        String prefix = root.getPath().equals("/") ? "/" : root.getPath() + "/";
        // A path cursor also makes ordering local to this query rather than shared index sort state.
        String cursor = prefix;
        long processed = 0;
        progress.update("Scanning VFS index", 0, null, root.getPath());
        while (true) {
            if (Thread.currentThread().isInterrupted()) throw new IOException("Scan stopped");
            params.setAfterPath(cursor);
            var indexed = index.advancedFind(root, params, "WEBADMIN-DUPE2");
            if (indexed.isEmpty()) break;
            processed += indexed.size();
            progress.update("Scanning VFS index", processed, null, root.getPath());
            String next = cursor;
            for (var entry : indexed.entrySet()) {
                String indexedPath = entry.getKey();
                if (indexedPath.compareTo(cursor) <= 0) continue;
                if (indexedPath.compareTo(next) > 0) next = indexedPath;
                String candidate = indexedPath.replaceAll("/+$", "");
                if ("d".equals(entry.getValue()) && candidate.startsWith(prefix)) candidates.add(candidate);
            }
            if (next.equals(cursor)) throw new IOException("DUPE2 index cursor did not advance for " + root.getPath());
            cursor = next;
        }
        return candidates;
    }

    static List<String> unknown(String username, String sectionPath) throws Exception {
        return unknown(username, sectionPath, new WebJobProgress());
    }

    static List<String> unknown(String username, String sectionPath, WebJobProgress progress) throws Exception {
        java.util.Set<String> paths = new java.util.TreeSet<>();
        List<java.util.Map<String, String>> sections = sections(username);
        if (sectionPath != null && sections.stream().noneMatch(s -> s.get("path").equals(sectionPath)))
            throw new IOException("Choose a configured section");
        for (var section : sections) {
            if (sectionPath != null && !section.get("path").equals(sectionPath)) continue;
            var indexed = indexedDirectories(username, section.get("path"), progress);
            progress.update("Finding UNKNOWN releases", 0, null, section.get("path"));
            paths.addAll(Dupe2Utils.unknownPaths(indexed));
        }
        return new ArrayList<>(paths);
    }

    static List<String> folders(String username, String path) throws Exception {
        var user = user(username);
        var root = directory(user, path);
        List<String> folders = new ArrayList<>();
        for (var inode : root.getInodeHandlesUnchecked()) {
            if (inode instanceof DirectoryHandle dir && !inode.isLink() && !inode.isHidden(user)) folders.add(dir.getPath());
        }
        folders.sort(String::compareTo);
        return folders;
    }

    static String moveTarget(String username, String source, String destination) throws Exception {
        checkWipe(username, source);
        var user = user(username);
        var from = directory(user, source);
        var parent = directory(user, destination);
        if (parent.isRoot()) throw new IOException("Choose a destination section or subfolder");
        String target = parent.getPath() + "/" + from.getName();
        validateMovePaths(from.getPath(), parent.getPath());
        if (new DirectoryHandle(target).exists()) throw new IOException("Destination already exists: " + target);
        return target;
    }

    static void validateMovePaths(String source, String destination) {
        if (destination.equals(source) || destination.startsWith(source + "/"))
            throw new IllegalArgumentException("Cannot move a release into itself");
    }

    static boolean eligible(String username, String path) throws Exception {
        directory(user(username), path);
        return Dupe2Utils.getDupeLoserPaths(List.of(path)).contains(path);
    }

    static void checkWipe(String username, String path) throws Exception {
        DirectoryHandle root = directory(user(username), path);
        if (root.isRoot()) throw new IOException("Root cannot be wiped");
        for (var section : GlobalContext.getGlobalContext().getSectionManager().getSections()) {
            if (section.getBaseDirectory().equals(root)) throw new IOException("Section roots cannot be wiped");
        }
        java.util.ArrayDeque<DirectoryHandle> pending = new java.util.ArrayDeque<>();
        pending.add(root);
        while (!pending.isEmpty()) {
            user(username);
            for (var inode : pending.removeFirst().getInodeHandlesUnchecked()) {
                if (inode.isLink()) throw new IOException("Selection contains a symlink");
                if (inode instanceof org.drftpd.master.vfs.FileHandle file && file.isTransferring())
                    throw new IOException("Selection contains an active transfer");
                if (inode instanceof DirectoryHandle dir) pending.add(dir);
            }
        }
    }

    static List<java.util.Map<String, String>> sections(String username) throws Exception {
        User user = user(username);
        List<java.util.Map<String, String>> result = new ArrayList<>();
        for (var section : GlobalContext.getGlobalContext().getSectionManager().getSections()) {
            try {
                String path = directory(user, section.getBaseDirectory().getPath()).getPath();
                result.add(java.util.Map.of("name", section.getName(), "path", path));
            } catch (IOException ignored) { }
        }
        result.sort(java.util.Comparator.comparing(item -> item.get("name")));
        return result;
    }

    static List<String> selection(Collection<String> offered, List<String> selected) {
        return selection(offered, selected, 100);
    }

    static void revalidate(String username, List<String> selected, List<Row> offered) throws Exception {
        var user = user(username);
        for (String path : selected) checkWipe(username, path);
        var keys = offered.stream().filter(row -> selected.contains(row.path())).map(Row::key).collect(java.util.stream.Collectors.toSet());
        var expected = offered.stream().filter(row -> keys.contains(row.key())).map(Row::shared)
                .collect(java.util.stream.Collectors.toSet());
        var current = new java.util.HashSet<Row>();
        for (var result : Dupe2Utils.reviewDuplicates(selected, 1000, true)) {
            try { directory(user, result.path()); current.add(row(result)); }
            catch (IOException ignored) { }
        }
        if (!expected.equals(current)) throw new IOException("Duplicate review changed; Refresh now and review the selection again. Nothing was deleted or moved");
    }

    static List<String> selection(Collection<String> offered, List<String> selected, int maximum) {
        if (selected == null || selected.isEmpty() || selected.size() > maximum) {
            throw new IllegalArgumentException("Select between 1 and " + maximum + " releases");
        }
        List<String> unique = selected.stream().distinct().toList();
        for (String path : unique) {
            if (path == null || path.equals("/") || !offered.contains(path)) {
                throw new IllegalArgumentException("Selection contains a path outside this scan");
            }
            SrrdbRecovery.validatePath(path);
        }
        return unique;
    }
}
