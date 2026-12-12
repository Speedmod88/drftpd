/*
 * This file is part of DrFTPD, Distributed FTP Daemon.
 *
 * DrFTPD is free software; you can redistribute it and/or modify it under the
 * terms of the GNU General Public License as published by the Free Software
 * Foundation; either version 2 of the License, or (at your option) any later
 * version.
 */
package org.drftpd.webadmin.master;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonSyntaxException;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsParameters;
import com.sun.net.httpserver.HttpsServer;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.drftpd.master.GlobalContext;
import org.drftpd.master.commands.CommandManagerInterface;
import org.drftpd.master.commands.CommandRequestInterface;
import org.drftpd.master.commands.CommandResponseInterface;
import org.drftpd.master.exceptions.SlaveUnavailableException;
import org.drftpd.master.network.FtpReply;
import org.drftpd.master.network.Session;
import org.drftpd.master.slavemanagement.RemoteSlave;
import org.drftpd.master.slavemanagement.SlaveStatus;
import org.drftpd.master.usermanager.User;
import org.drftpd.master.vfs.DirectoryHandle;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import java.io.IOException;
import java.io.InputStream;
import java.lang.management.ManagementFactory;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

final class WebAdminServer {
    private static final Logger logger = LogManager.getLogger(WebAdminServer.class);
    private static final String SESSION_COOKIE = "drftpd_webadmin";
    private static final int MAX_LOGIN_BODY = 16 * 1024;
    private static final int MAX_COMMAND_BODY = 128 * 1024;
    private static final int MAX_COMMAND_OUTPUT_LINES = 10_000;
    private static final int MAX_LOG_BYTES = 2 * 1024 * 1024;
    private static final DateTimeFormatter BACKUP_FORMAT =
            DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS").withZone(ZoneOffset.UTC);
    private static final Map<String, String> STATIC_TYPES = Map.of(
            "/index.html", "text/html; charset=utf-8",
            "/app.js", "application/javascript; charset=utf-8",
            "/styles.css", "text/css; charset=utf-8",
            "/favicon.svg", "image/svg+xml");

    private final WebAdminSettings settings;
    private final SlaveLogs slaveLogs = new SlaveLogs();
    private final org.drftpd.slave.LogArchives logArchives = new org.drftpd.slave.LogArchives("WebAdmin-LogArchives");
    private final Gson gson = new GsonBuilder().disableHtmlEscaping().create();
    private final SecureRandom random = new SecureRandom();
    private final Map<String, LoginAttempt> loginAttempts = new ConcurrentHashMap<>();
    private final Map<String, WebSessionToken> sessions = new ConcurrentHashMap<>();
    private final Map<String, CommandJob> jobs = new ConcurrentHashMap<>();
    private final WebJobHistory history;
    private final WebDupeCache dupeCache;
    private final Map<String, Long> dupeRefreshAttempts = new ConcurrentHashMap<>();
    private final java.util.concurrent.ScheduledExecutorService dupeRefreshTimer =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
                Thread thread = new Thread(r, "WebAdmin-DupeRefresh"); thread.setDaemon(true); return thread;
            });
    private final java.util.concurrent.ScheduledExecutorService historyWriter =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
                Thread thread = new Thread(r, "WebAdmin-History"); thread.setDaemon(true); return thread;
            });
    private final ThreadPoolExecutor requestExecutor;
    private final ThreadPoolExecutor commandExecutor;
    private final ThreadPoolExecutor dupeExecutor = executor(1, 4, "WebAdmin-DupeReview");
    private final ThreadPoolExecutor dupeCacheReader = executor(1, 4, "WebAdmin-DupeCache");

    private HttpsServer server;
    private SrrdbRecovery recovery;
    private volatile boolean stopping;

    WebAdminServer(WebAdminSettings settings) {
        this.settings = Objects.requireNonNull(settings);
        history = new WebJobHistory(settings.srrdbState.resolveSibling("jobs"));
        dupeCache = new WebDupeCache(settings.srrdbState.resolveSibling("dupe-cache"),
                settings.dupeCacheMaximum, settings.dupeCacheRefreshMs);
        requestExecutor = executor(settings.requestThreads, settings.requestQueue, "WebAdmin-HTTP");
        commandExecutor = executor(settings.commandThreads, settings.commandQueue, "WebAdmin-Command");
    }

    void start() {
        SSLContext sslContext = GlobalContext.getGlobalContext().getSSLContext();
        if (sslContext == null) {
            throw new IllegalStateException("Master SSL is not configured; webadmin refuses to start without HTTPS");
        }
        try {
            Files.createDirectories(settings.configRoot);
            Files.createDirectories(settings.logsRoot);
            server = HttpsServer.create(new InetSocketAddress(settings.bindAddress, settings.port), 0);
            server.setHttpsConfigurator(new HttpsConfigurator(sslContext) {
                @Override
                public void configure(HttpsParameters parameters) {
                    SSLParameters sslParameters = getSSLContext().getDefaultSSLParameters();
                    String[] protocols = GlobalContext.getConfig().getSSLProtocols();
                    String[] ciphers = GlobalContext.getConfig().getCipherSuites();
                    if (protocols != null) {
                        sslParameters.setProtocols(protocols);
                    }
                    if (ciphers != null) {
                        sslParameters.setCipherSuites(ciphers);
                    }
                    parameters.setSSLParameters(sslParameters);
                }
            });
            server.createContext("/", this::handle);
            server.setExecutor(requestExecutor);
            server.start();
            historyWriter.scheduleWithFixedDelay(this::checkpointHistory, 5, 5, TimeUnit.SECONDS);
            if (settings.dupeCacheEnabled) {
                try { dupeCache.load(); }
                catch (IOException e) { logger.warn("Unable to load DUPE2 snapshots; scans remain available", e); }
                if (settings.dupeCacheBackground)
                    dupeRefreshTimer.scheduleWithFixedDelay(this::refreshDupeCache, 30, 30, TimeUnit.SECONDS);
            }
            logger.info("HTTPS web administration listening on https://{}:{}; login restricted to siteop",
                    settings.bindAddress.getHostAddress(), settings.port);
            if (settings.bindAddress.isLoopbackAddress()) {
                logger.warn("WebAdmin is bound to loopback only ({}). Direct LAN connections cannot reach it. "
                                + "Use an SSH tunnel, or configure bind in config/plugins/webadmin.conf "
                                + "to an address assigned to the master and restrict access with a firewall",
                        settings.bindAddress.getHostAddress());
            }
            logger.debug("WebAdmin paths: configRoot={} logsRoot={}", settings.configRoot, settings.logsRoot);
        } catch (IOException e) {
            stop();
            throw new IllegalStateException("Unable to bind HTTPS web administration server", e);
        }
    }

    void stop() {
        synchronized (this) {
            stopping = true;
            if (recovery != null) recovery.close();
        }
        HttpsServer current = server;
        server = null;
        if (current != null) {
            current.stop(1);
        }
        requestExecutor.shutdownNow();
        commandExecutor.shutdownNow();
        dupeExecutor.shutdownNow();
        dupeCacheReader.shutdownNow();
        dupeRefreshTimer.shutdownNow();
        logArchives.close();
        sessions.clear();
        checkpointHistory();
        historyWriter.shutdown();
        logger.info("HTTPS web administration server stopped");
    }

    private void handle(HttpExchange exchange) {
        long startedAt = System.nanoTime();
        // The raw path excludes query values and keeps control characters escaped.
        String requestPath = exchange.getRequestURI().getRawPath();
        try {
            secureHeaders(exchange);
            String path = exchange.getRequestURI().getPath();
            if ("/api/login".equals(path)) {
                login(exchange);
                return;
            }
            if (!path.startsWith("/api/")) {
                staticResource(exchange, path);
                return;
            }

            WebSessionToken session = requireSession(exchange);
            if (isMutation(exchange)) {
                requireCsrf(exchange, session);
            }

            switch (path) {
                case "/api/session" -> session(exchange, session);
                case "/api/logout" -> logout(exchange, session);
                case "/api/history" -> {
                    requireMethod(exchange, "GET");
                    Map<String, Object> summaries = new LinkedHashMap<>();
                    for (var saved : history.list(session.username)) {
                        markInterrupted(saved);
                        summaries.put(saved.get("id").getAsString(), saved);
                    }
                    for (var job : jobs.values()) if (job.saveHistory && job.username.equals(session.username))
                        summaries.put(job.id, Map.of("id", job.id, "command", job.command,
                                "created", job.created, "state", job.state, "finished", job.finished));
                    if (recovery != null) {
                        var live = recovery.historyView();
                        if (session.username.equals(live.get("owner"))) summaries.put((String) live.get("id"), live);
                    }
                    sendJson(exchange, 200, summaries.values());
                }
                case "/api/overview" -> overview(exchange, session);
                case "/api/file-scopes" -> fileScopes(exchange);
                case "/api/dupe2" -> dupe2(exchange, session);
                case "/api/dupe2/cache" -> dupeCacheStatus(exchange, session);
                case "/api/dupe2/scoring" -> dupeScoring(exchange, session);
                case "/api/dupe2/sections" -> { requireMethod(exchange, "GET"); sendJson(exchange, 200, WebAdminDupe.sections(session.username)); }
                case "/api/dupe2/folders" -> {
                    requireMethod(exchange, "GET");
                    sendJson(exchange, 200, WebAdminDupe.folders(session.username, query(exchange.getRequestURI()).getOrDefault("path", "/")));
                }
                case "/api/archive/rules" -> { requireMethod(exchange, "GET"); sendJson(exchange, 200, WebAdminArchive.rules()); }
                case "/api/archive/preview" -> archivePreview(exchange, session);
                case "/api/archive/run" -> archivePreview(exchange, session);
                case "/api/archive/control" -> {
                    if (exchange.getRequestMethod().equals("GET")) sendJson(exchange, 200, WebAdminArchive.control(null));
                    else {
                        requireMethod(exchange, "POST");
                        var request = readJson(exchange, com.google.gson.JsonObject.class, MAX_COMMAND_BODY);
                        if (request == null || !request.has("action")) throw new ApiException(400, "Missing action");
                        sendJson(exchange, 200, WebAdminArchive.control(request.get("action").getAsString()));
                    }
                }
                case "/api/timers" -> timers(exchange);
                case "/api/config/files" -> configFiles(exchange);
                case "/api/config/file" -> configFile(exchange, session);
                case "/api/logs/files" -> logFiles(exchange, session);
                case "/api/logs/tail" -> logTail(exchange, session);
                case "/api/commands" -> commands(exchange, session);
                case "/api/restart" -> restart(exchange, session);
                case "/api/srrdb" -> srrdb(exchange, session);
                default -> {
                    if (path.startsWith("/api/jobs/")) {
                        commandJob(exchange, session, path.substring("/api/jobs/".length()));
                    } else {
                        throw new ApiException(404, "Not found");
                    }
                }
            }
        } catch (ApiException e) {
            sendError(exchange, e.status, e.getMessage());
        } catch (RejectedExecutionException e) {
            logger.warn("WebAdmin request queue full: method={} path={} remote={}",
                    exchange.getRequestMethod(), requestPath, exchange.getRemoteAddress());
            sendError(exchange, 503, "The web administration queue is full");
        } catch (IllegalArgumentException e) {
            sendError(exchange, 400, e.getMessage());
        } catch (Exception e) {
            logger.error("Web administration request failed: {} {}", exchange.getRequestMethod(),
                    requestPath, e);
            sendError(exchange, 500, "Request failed");
        } finally {
            logger.debug("WebAdmin request: method={} path={} remote={} status={} durationMs={}",
                    exchange.getRequestMethod(), requestPath, exchange.getRemoteAddress(),
                    exchange.getResponseCode(), TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt));
            exchange.close();
        }
    }

    private void login(HttpExchange exchange) throws IOException {
        requireMethod(exchange, "POST");
        String address = exchange.getRemoteAddress().getAddress().getHostAddress();
        LoginAttempt attempt = loginAttempts.computeIfAbsent(address, ignored -> new LoginAttempt());
        if (!attempt.allowed(settings.loginMaxAttempts, settings.loginWindowSeconds)) {
            throw new ApiException(429, "Too many login attempts. Try again later.");
        }

        LoginPayload payload = readJson(exchange, LoginPayload.class, MAX_LOGIN_BODY);
        if (payload == null || blank(payload.username) || payload.password == null) {
            attempt.failure();
            throw new ApiException(401, "Invalid username or password");
        }

        User user = authenticate(payload.username.trim(), payload.password);
        if (user == null) {
            attempt.failure();
            logger.warn("Rejected webadmin login for user [{}] from {}", payload.username, address);
            throw new ApiException(401, "Invalid username or password");
        }

        attempt.success();
        sessions.values().removeIf(WebSessionToken::expired);
        if (sessions.size() >= 1000) throw new ApiException(503, "Too many active sessions");
        String previousSession = cookie(exchange, SESSION_COOKIE);
        if (previousSession != null) removeSession(previousSession);
        WebSessionToken session = new WebSessionToken(randomToken(), randomToken(), user.getName(),
                settings.sessionTimeoutMinutes);
        sessions.put(session.id, session);
        exchange.getResponseHeaders().add("Set-Cookie", SESSION_COOKIE + "=" + session.id
                + "; Path=/; Max-Age=" + settings.sessionTimeoutMinutes * 60
                + "; Secure; HttpOnly; SameSite=Strict");
        logger.info("Webadmin login accepted for siteop [{}] from {}", user.getName(), address);
        sendJson(exchange, 200, sessionView(session));
    }

    private User authenticate(String username, String password) {
        try {
            User user = GlobalContext.getGlobalContext().getUserManager().getUserByNameIncludeDeleted(username);
            if (user.isDeleted() || !user.isMemberOf("siteop") || !GlobalContext.getConfig().isLoginAllowed(user)) {
                return null;
            }
            return user.checkPassword(password) ? user : null;
        } catch (Exception e) {
            return null;
        }
    }

    private WebSessionToken requireSession(HttpExchange exchange) {
        String id = cookie(exchange, SESSION_COOKIE);
        WebSessionToken session = id == null ? null : sessions.get(id);
        if (session == null || session.expired()) {
            if (id != null) {
                removeSession(id);
            }
            throw new ApiException(401, "Authentication required");
        }
        try {
            User user = GlobalContext.getGlobalContext().getUserManager()
                    .getUserByNameIncludeDeleted(session.username);
            if (user.isDeleted() || !user.isMemberOf("siteop") || !GlobalContext.getConfig().isLoginAllowed(user)) {
                removeSession(session.id);
                throw new ApiException(401, "Authentication required");
            }
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            removeSession(session.id);
            throw new ApiException(401, "Authentication required");
        }
        return session;
    }

    private void requireCsrf(HttpExchange exchange, WebSessionToken session) {
        String supplied = exchange.getRequestHeaders().getFirst("X-CSRF-Token");
        if (supplied == null || !MessageDigest.isEqual(
                supplied.getBytes(StandardCharsets.UTF_8), session.csrf.getBytes(StandardCharsets.UTF_8))) {
            throw new ApiException(403, "Invalid CSRF token");
        }
    }

    private void removeSession(String id) {
        sessions.remove(id);
    }

    private void session(HttpExchange exchange, WebSessionToken session) throws IOException {
        requireMethod(exchange, "GET");
        sendJson(exchange, 200, sessionView(session));
    }

    private Map<String, Object> sessionView(WebSessionToken session) {
        return Map.of("username", session.username, "csrf", session.csrf,
                "expiresAt", session.expires, "serverTime", System.currentTimeMillis());
    }

    private synchronized SrrdbRecovery recovery() throws IOException {
        if (stopping) throw new ApiException(503, "WebAdmin is stopping");
        if (recovery == null) {
            recovery = new SrrdbRecovery(settings.srrdbState, settings.srrdbScanLimit,
                    new SrrdbClient(settings.srrdbMaximumBytes), new SrrdbLibrary(new SrrdbFtpUpload(settings,
                            () -> new SrrdbFtpUpload.Client(GlobalContext.getGlobalContext().getSSLContext()))));
            recovery.setHistorySink(history::save);
        }
        return recovery;
    }

    private void srrdb(HttpExchange exchange, WebSessionToken session) throws IOException {
        if (exchange.getRequestMethod().equals("GET")) {
            sendJson(exchange, 200, recovery().view());
            return;
        }
        requireMethod(exchange, "POST");
        RecoveryPayload payload = readJson(exchange, RecoveryPayload.class, MAX_LOGIN_BODY);
        if (payload == null || payload.action == null) throw new ApiException(400, "An action is required");
        try {
            switch (payload.action) {
                case "scan" -> recovery().scan(session.username, payload.path, payload.recursive);
                case "cancel" -> recovery().cancel();
                case "clear" -> recovery().clearFinished();
                case "accept", "replace", "reject" -> recovery().decide(payload.id, payload.action, session.username);
                default -> throw new IllegalArgumentException("Unknown recovery action");
            }
        } catch (IllegalArgumentException e) { throw new ApiException(400, e.getMessage()); }
        sendJson(exchange, 202, recovery().view());
    }

    private void logout(HttpExchange exchange, WebSessionToken session) throws IOException {
        requireMethod(exchange, "POST");
        removeSession(session.id);
        exchange.getResponseHeaders().add("Set-Cookie",
                SESSION_COOKIE + "=; Path=/; Max-Age=0; Secure; HttpOnly; SameSite=Strict");
        sendJson(exchange, 200, Map.of("ok", true));
    }

    private void overview(HttpExchange exchange, WebSessionToken session) throws IOException {
        requireMethod(exchange, "GET");
        List<Map<String, Object>> slaves = new ArrayList<>();
        int online = 0;
        int remerging = 0;
        long free = 0;
        long capacity = 0;
        for (RemoteSlave slave : GlobalContext.getGlobalContext().getSlaveManager().getSlaves()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("name", slave.getName());
            item.put("online", slave.isOnline());
            item.put("available", slave.isAvailable());
            item.put("remerging", slave.isRemerging());
            item.put("renameQueue", slave.getRenameQueue().size());
            item.put("remergeQueue", slave.getRemergeQueue().size());
            item.put("crcQueue", slave.getCRCQueue().size());
            if (slave.isOnline()) {
                online++;
                if (slave.isRemerging()) {
                    remerging++;
                }
                try {
                    SlaveStatus status = slave.getSlaveStatus();
                    item.put("freeBytes", status.getDiskSpaceUsable());
                    item.put("full", status.isDiskFull());
                    item.put("capacityBytes", status.getDiskSpaceCapacity());
                    item.put("uploadTransfers", status.getTransfersReceiving());
                    item.put("downloadTransfers", status.getTransfersSending());
                    item.put("uploadBytesPerSecond", status.getThroughputReceiving());
                    item.put("downloadBytesPerSecond", status.getThroughputSending());
                    free += status.getDiskSpaceUsable();
                    capacity += status.getDiskSpaceCapacity();
                } catch (SlaveUnavailableException ignored) {
                    item.put("online", false);
                }
            }
            slaves.add(item);
        }
        slaves.sort(Comparator.comparing(value -> value.get("name").toString().toLowerCase(Locale.ROOT)));

        Runtime runtime = Runtime.getRuntime();
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("username", session.username);
        response.put("uptimeMillis", ManagementFactory.getRuntimeMXBean().getUptime());
        response.put("heapUsedBytes", runtime.totalMemory() - runtime.freeMemory());
        response.put("heapMaximumBytes", runtime.maxMemory());
        response.put("processors", runtime.availableProcessors());
        response.put("onlineSlaves", online);
        response.put("totalSlaves", slaves.size());
        response.put("remergingSlaves", remerging);
        response.put("freeBytes", free);
        response.put("capacityBytes", capacity);
        response.put("slaves", slaves);
        response.put("allowedCommands", settings.allowedCommands);
        response.putAll(WebAdminMetrics.snapshot());
        sendJson(exchange, 200, response);
    }

    private void fileScopes(HttpExchange exchange) throws IOException {
        requireMethod(exchange, "GET");
        List<Map<String, Object>> scopes = new ArrayList<>();
        scopes.add(Map.of("name", "master", "config", true, "logs", true));
        settings.slaveFiles.forEach((name, roots) -> scopes.add(Map.of("name", name,
                "config", roots.config() != null, "logs", roots.logs() != null)));
        for (RemoteSlave slave : GlobalContext.getGlobalContext().getSlaveManager().getSlaves()) {
            scopes.add(Map.of("name", "remote:" + slave.getName(), "label", slave.getName() + " (remote)",
                    "config", false, "logs", true));
        }
        sendJson(exchange, 200, Map.of("scopes", scopes));
    }

    private boolean remoteLogs(HttpExchange exchange, boolean tail, WebSessionToken session) throws IOException {
        Map<String, String> params = query(exchange.getRequestURI());
        String scope = params.getOrDefault("scope", "master");
        if (!scope.startsWith("remote:")) return false;
        try {
            RemoteSlave slave = GlobalContext.getGlobalContext().getSlaveManager().getRemoteSlave(scope.substring(7));
            if (tail) {
                int lines = Integer.parseInt(params.getOrDefault("lines", String.valueOf(settings.defaultLogLines)));
                lines = Math.max(1, Math.min(Math.min(settings.maximumLogLines, 2000), lines));
                String file = params.getOrDefault("file", "");
                if (file.endsWith(".log.gz")) {
                    String owner = session.username + "|" + scope;
                    String job = params.get("job");
                    var response = job == null ? slaveLogs.request(slave, "archive-start", file, String.valueOf(lines), owner)
                            : slaveLogs.request(slave, "archive-status", job, owner);
                    var fields = response.getFiles();
                    if (fields.size() != 5 || !fields.get(2).equals(file)) throw new IOException("Invalid archive preview response");
                    String state = fields.get(1);
                    sendJson(exchange, state.equals("queued") || state.equals("running") ? 202 : 200,
                            new org.drftpd.slave.LogArchives.Preview(fields.get(0), file, state,
                                    state.equals("failed") ? "" : response.getContent(), state.equals("failed") ? response.getContent() : "",
                                    Long.parseLong(fields.get(3)), Boolean.parseBoolean(fields.get(4))));
                } else {
                    var response = slaveLogs.request(slave, file.contains("/") ? "tail-file" : "tail", file, String.valueOf(lines));
                    sendJson(exchange, 200, Map.of("file", file, "content", response.getContent()));
                }
            } else {
                var response = slaveLogs.request(slave, "list-all");
                sendJson(exchange, 200, Map.of("files", response.getFiles().stream().map(file -> Map.of("path", file,
                                "date", org.drftpd.slave.LogArchives.date(file), "archived", org.drftpd.slave.LogArchives.archived(file))).toList(),
                        "maximumLines", Math.min(settings.maximumLogLines, 2000),
                        "defaultLines", Math.min(settings.defaultLogLines, 2000)));
            }
            return true;
        } catch (NumberFormatException e) {
            throw new ApiException(400, "Invalid line count");
        } catch (Exception e) {
            logger.warn("Remote log read failed for {}: {}", scope, e.toString());
            throw new ApiException(503, e.getMessage() == null ? "Slave logs unavailable" : e.getMessage());
        }
    }

    private Path fileRoot(HttpExchange exchange, boolean config) {
        String scope = query(exchange.getRequestURI()).getOrDefault("scope", "master");
        if (scope.equals("master")) return config ? settings.configRoot : settings.logsRoot;
        WebAdminSettings.FileRoots roots = settings.slaveFiles.get(scope);
        Path root = roots == null ? null : config ? roots.config() : roots.logs();
        if (root == null) throw new ApiException(404, "Slave file scope is not configured");
        return root;
    }

    private synchronized void archivePreview(HttpExchange exchange, WebSessionToken session) throws IOException {
        requireMethod(exchange, "POST");
        boolean execute = exchange.getRequestURI().getPath().endsWith("/run");
        ArchivePreviewPayload payload = readJson(exchange, ArchivePreviewPayload.class, MAX_COMMAND_BODY);
        if (payload == null || payload.rule < 0 || payload.limit < 1 || payload.limit > 1000)
            throw new ApiException(400, "Select a rule and a limit between 1 and 1000");
        if (jobs.values().stream().anyMatch(job -> job.username.equals(session.username)
                && job.command.startsWith("ARCHIVE ") && (job.state.equals("queued") || job.state.equals("running"))))
            throw new ApiException(409, "An archive job is already running");
        pruneJobs();
        CommandJob job = new CommandJob(UUID.randomUUID().toString(), session.username,
                (execute ? "ARCHIVE RUN " : "ARCHIVE PREVIEW ") + payload.rule);
        jobs.put(job.id, job);
        try {
            commandExecutor.execute(() -> {
                job.state = "running";
                job.started = System.currentTimeMillis();
                try {
                    if (execute) {
                        job.state = WebAdminArchive.run(job.username, payload.rule, payload.limit,
                                payload.section, payload.destination, payload.template, job::addOutput);
                        job.addOutput("Archive handler finished. See archive.log for per-release outcomes.");
                    } else {
                        job.archiveRows = WebAdminArchive.preview(job.username, payload.rule, payload.limit,
                                payload.section, payload.destination, payload.template);
                        job.addOutput("Reviewed " + job.archiveRows.size() + " releases (limit " + payload.limit + "). No files moved.");
                        job.state = "completed";
                    }
                } catch (Exception | LinkageError e) {
                    job.error = e.getMessage();
                    job.state = "failed";
                    logger.error("Archive job failed for {}", job.username, e);
                } finally { job.finished = System.currentTimeMillis(); persistJob(job); }
            });
        } catch (RejectedExecutionException e) { jobs.remove(job.id); throw e; }
        sendJson(exchange, 202, jobView(job));
    }

    private synchronized void dupe2(HttpExchange exchange, WebSessionToken session) throws IOException {
        requireMethod(exchange, "POST");
        DupePayload payload = readJson(exchange, DupePayload.class, 2 * 1024 * 1024);
        if (payload == null || !List.of("scan", "rescore", "wipe", "verify", "verify-section", "verify-all", "move").contains(payload.action == null ? "" : payload.action)) {
            throw new ApiException(400, "Expected scan, verify or wipe action");
        }
        if (!settings.allowedCommands.contains("site dupe2")) throw new ApiException(403, "DUPE2 is disabled");
        boolean scan = payload.action.equals("scan");
        boolean rescore = payload.action.equals("rescore");
        boolean bulk = payload.action.equals("verify-section") || payload.action.equals("verify-all");
        boolean verify = payload.action.equals("verify") || bulk;
        boolean move = payload.action.equals("move");
        int resultLimit = scan ? WebAdminDupe.limit(payload.limit) : 10;
        if (jobs.values().stream().anyMatch(job -> job.username.equals(session.username)
                && !job.background && job.command.startsWith("DUPE2 ") && (job.state.equals("queued") || job.state.equals("running")))) {
            throw new ApiException(409, "A Dupe2 job is already running for this user");
        }
        List<String> selected = List.of();
        List<WebAdminDupe.Row> previewRows = List.of();
        List<WebAdminDupeScoring.Rule> previewRules = List.of();
        if (scan) {
            if (blank(payload.path)) throw new ApiException(400, "Section, directory path or release name is required");
            if (payload.path.startsWith("/")) SrrdbRecovery.validatePath(payload.path);
            else if (payload.path.length() > 1024 || payload.path.contains("/") || payload.path.chars().anyMatch(Character::isISOControl))
                throw new ApiException(400, "Enter a release name or an absolute VFS path");
        } else if (bulk) {
            if (!"verify-scope".equals(payload.confirm)) throw new ApiException(400, "Background scan confirmation required");
            if (payload.action.equals("verify-section") && blank(payload.path)) throw new ApiException(400, "Choose a section");
        } else {
            if (!rescore && !verify && !(move ? "move-selected" : "wipe-any-status").equals(payload.confirm)) throw new ApiException(400, "Explicit confirmation required");
            if (!rescore && !verify && !move && !settings.allowedCommands.contains("site wipe")) throw new ApiException(403, "WIPE is disabled");
            if (move) {
                if (blank(payload.destination)) throw new ApiException(400, "Destination is required");
                SrrdbRecovery.validatePath(payload.destination);
            }
            CommandJob source = payload.scanId == null ? null : jobs.get(payload.scanId);
            if (source == null || !source.dupeScan || !source.username.equals(session.username)
                    || !source.state.equals("completed")) throw new ApiException(409, "Completed scan not found; scan again");
            if (!verify) previewRows = List.copyOf(source.dupeResults);
            if (rescore) {
                WebAdminDupeScoring.validate(payload.rules);
                if (source.dupeResults.size() > 10000) throw new ApiException(400, "Web scoring is limited to 10000 releases per review");
                previewRules = List.copyOf(payload.rules);
            } else selected = WebAdminDupe.selection(source.paths, payload.paths, verify ? 10000 : 100);
        }
        pruneJobs();
        CommandJob job = new CommandJob(UUID.randomUUID().toString(), session.username,
                scan ? "DUPE2 scan " + payload.path : rescore ? "DUPE2 Web scoring" : verify ? "DUPE2 verify " + payload.action : move ? "DUPE2 selected MOVE" : "DUPE2 selected WIPE");
        job.dupeScan = scan || verify || rescore;
        List<String> selection = selected;
        List<WebAdminDupe.Row> scoringRows = previewRows;
        List<WebAdminDupeScoring.Rule> scoringRules = previewRules;
        jobs.put(job.id, job);
        Runnable action = () -> {
                job.state = "running";
                job.started = System.currentTimeMillis();
                job.progress.update("Preparing review", 0, null, "");
                try {
                    WebAdminDupe.user(job.username);
                    if (scan) {
                        scanDupe(job, payload.path, resultLimit, payload.refresh);
                        job.paths = job.dupeResults.stream()
                                .map(item -> item.path()).toList();
                        job.addOutput("Scan scope: " + payload.path + "; matching duplicates may appear from other sections.");
                        job.addOutput("Duplicate group limit: " + resultLimit);
                        job.addOutput("Found " + job.paths.size() + " releases. Manual selection includes KEEP and UNKNOWN.");
                    } else if (rescore) {
                        var user = WebAdminDupe.user(job.username);
                        List<WebAdminDupe.Row> visible = new ArrayList<>();
                        int checked = 0;
                        job.progress.update("Checking visible releases", 0, (long) scoringRows.size(), "");
                        for (var row : scoringRows) {
                            try { WebAdminDupe.directory(user, row.path()); visible.add(row); }
                            catch (IOException ignored) { }
                            job.progress.update("Checking visible releases", ++checked, (long) scoringRows.size(), "");
                        }
                        job.dupeResults = WebAdminDupeScoring.preview(visible, scoringRules, job.progress);
                        job.webScoringRules = scoringRules;
                        job.paths = job.dupeResults.stream().map(WebAdminDupe.Row::path).toList();
                        job.addOutput("Web-only scores applied to " + job.paths.size() + " releases. Shared scores, statuses and cleanup rules are unchanged.");
                    } else if (verify) {
                        List<String> targets = bulk ? WebAdminDupe.unknown(job.username,
                                payload.action.equals("verify-all") ? null : payload.path, job.progress) : selection;
                        job.addOutput("UNKNOWN verification targets: " + targets.size());
                        int done = 0;
                        job.progress.update("Verifying releases", 0, (long) targets.size(), "");
                        for (String path : targets) {
                            if (Thread.currentThread().isInterrupted()) throw new IOException("Verification stopped");
                            job.progress.update("Verifying releases", done, (long) targets.size(), "");
                            try { WebAdminDupeVerification.verify(job.username, path, line -> {
                                job.addOutput(line);
                                job.progress.detail(line);
                            }); }
                            catch (Exception e) { job.addOutput("Verification deferred: " + path + ": " + e.getMessage()); }
                            job.addOutput("Progress: " + (++done) + "/" + targets.size());
                            job.progress.update("Verifying releases", done, (long) targets.size(), "");
                        }
                        job.progress.update("Refreshing duplicate results", 0, null, "");
                        var reviewed = org.drftpd.autofreespace.master.Dupe2Utils.reviewDuplicates(targets, 1000, true);
                        job.addOutput("Verification complete. Display limited to 1000 groups; all discovered targets were attempted.");
                        List<WebAdminDupe.Row> visible = new ArrayList<>();
                        for (var item : reviewed) {
                            try { WebAdminDupe.directory(WebAdminDupe.user(job.username), item.path()); visible.add(WebAdminDupe.row(item)); }
                            catch (IOException ignored) { }
                        }
                        job.dupeResults = visible;
                        job.paths = visible.stream().map(item -> item.path()).toList();
                    } else if (move) {
                        WebAdminDupe.revalidate(job.username, selection, scoringRows);
                        int done = 0;
                        job.progress.update("Moving releases", 0, (long) selection.size(), "");
                        for (String path : selection) {
                            String target = WebAdminDupe.moveTarget(job.username, path, payload.destination);
                            WebCommandSession moveSession = new WebCommandSession(job);
                            job.progress.update("Waiting for RNFR reply", done, (long) selection.size(), path);
                            if (executeCommand(job, new ResolvedCommand("rnfr", path), moveSession) != 350)
                                throw new IOException("RNFR refused; remaining moves stopped");
                            // Recheck after RNFR and before the permission-checked RNTO.
                            WebAdminDupe.moveTarget(job.username, path, payload.destination);
                            job.progress.update("Waiting for RNTO reply", done, (long) selection.size(), target);
                            if (executeCommand(job, new ResolvedCommand("rnto", target), moveSession) >= 400)
                                throw new IOException("RNTO failed; remaining moves stopped");
                            job.addOutput("MOVED: " + path + " -> " + target);
                            job.progress.update("Moving releases", ++done, (long) selection.size(), target);
                        }
                    } else {
                        WebAdminDupe.revalidate(job.username, selection, scoringRows);
                        int done = 0;
                        job.progress.update("Deleting selected releases", 0, (long) selection.size(), "");
                        for (String path : selection) {
                            WebAdminDupe.checkWipe(job.username, path);
                            logger.warn("Manual Dupe2 WIPE: user={} path={} (explicit all-status selection)", job.username, path);
                            job.addOutput("WIPE: " + path);
                            job.progress.update("Waiting for SITE WIPE reply", done, (long) selection.size(), path);
                            int code = executeCommand(job, new ResolvedCommand("site wipe", "-r " + path));
                            if (code >= 400) throw new IOException("WIPE failed for " + path + "; remaining selections were not attempted");
                            job.progress.update("Deleting selected releases", ++done, (long) selection.size(), path);
                        }
                    }
                    job.state = "completed";
                } catch (Exception | LinkageError e) {
                    job.state = "failed";
                    job.error = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                    logger.error("WebAdmin Dupe2 job failed for {}", job.username, e);
                } finally {
                    if (!scan && !rescore) WebDupeCache.invalidate();
                    job.finished = System.currentTimeMillis();
                    persistJob(job);
                }
            };
        try {
            executeDupeJob(job, scan ? payload.path : null, resultLimit, payload.refresh, action);
        } catch (RejectedExecutionException e) { jobs.remove(job.id); throw e; }
        sendJson(exchange, 202, jobView(job));
    }

    private void executeDupeJob(CommandJob job, String path, int limit, boolean refresh, Runnable action) {
        if (!refresh && settings.dupeCacheEnabled && path != null && path.startsWith("/")
                && dupeCache.scope(job.username, path, limit) != null) {
            dupeCacheReader.execute(() -> {
                job.state = "running";
                job.started = System.currentTimeMillis();
                try {
                    if (readDupeCache(job, path, limit)) {
                        job.dupeScope = path; job.dupeLimit = limit;
                        job.paths = job.dupeResults.stream().map(WebAdminDupe.Row::path).toList();
                        job.addOutput("Scan scope: " + path + "; duplicate group limit: " + limit);
                        job.state = "completed";
                        job.finished = System.currentTimeMillis();
                        persistJob(job);
                    } else {
                        job.state = "queued"; job.started = 0;
                        dupeExecutor.execute(action);
                    }
                } catch (Exception | LinkageError e) {
                    job.state = "failed"; job.error = e.getMessage();
                    job.finished = System.currentTimeMillis(); persistJob(job);
                    logger.warn("DUPE2 cached review failed: user={} scope={}", job.username, path, e);
                }
            });
        } else dupeExecutor.execute(action);
    }

    private void scanDupe(CommandJob job, String path, int limit, boolean refresh) throws Exception {
        job.dupeScope = path;
        job.dupeLimit = limit;
        boolean cacheable = settings.dupeCacheEnabled && path.startsWith("/");
        if (cacheable && !refresh && readDupeCache(job, path, limit)) return;
        String revision = WebDupeCache.revision();
        job.dupeResults = WebAdminDupe.scan(job.username, path, limit, job.progress);
        if (cacheable && !stopping) {
            long now = System.currentTimeMillis();
            try {
                dupeCache.save(new WebDupeCache.Scope(job.username, path, limit, now, revision), job.dupeResults);
                job.cache = Map.of("hit", false, "refreshedAt", now, "stale", !revision.equals(WebDupeCache.revision()),
                        "backgroundEnabled", settings.dupeCacheBackground);
            } catch (IOException e) { logger.warn("DUPE2 snapshot save failed for {}; scan results remain available", path, e); }
        }
    }

    private boolean readDupeCache(CommandJob job, String path, int limit) throws Exception {
        WebDupeCache.Snapshot snapshot = null;
        try { snapshot = dupeCache.get(job.username, path, limit); }
        catch (IOException e) { logger.warn("DUPE2 snapshot read failed; rescanning {}", path, e); }
        if (snapshot == null) return false;
        var user = WebAdminDupe.user(job.username);
        WebAdminDupe.directory(user, path);
        List<WebAdminDupe.Row> visible = new ArrayList<>();
        int checked = 0;
        job.progress.update("Checking cached release visibility", 0, (long) snapshot.rows().size(), "");
        for (var row : snapshot.rows()) {
            if (Thread.currentThread().isInterrupted()) throw new IOException("Cached review stopped");
            try { WebAdminDupe.directory(user, row.path()); visible.add(row); }
            catch (IOException ignored) { }
            job.progress.update("Checking cached release visibility", ++checked, (long) snapshot.rows().size(), "");
        }
        job.dupeResults = List.copyOf(visible);
        job.cache = Map.of("hit", true, "refreshedAt", snapshot.scope().refreshedAt(),
                "stale", WebDupeCache.stale(snapshot.scope(), System.currentTimeMillis(), settings.dupeCacheRefreshMs),
                "backgroundEnabled", settings.dupeCacheBackground);
        job.addOutput("Cached review; Refresh now rebuilds current results. Destructive actions always revalidate.");
        return true;
    }

    private void dupeCacheStatus(HttpExchange exchange, WebSessionToken session) throws IOException {
        requireMethod(exchange, "GET");
        if (!settings.allowedCommands.contains("site dupe2")) throw new ApiException(403, "DUPE2 is disabled");
        var query = query(exchange.getRequestURI());
        String path = query.getOrDefault("path", "");
        int limit = WebAdminDupe.limit(Integer.valueOf(query.getOrDefault("limit", "10")));
        var scope = dupeCache.scope(session.username, path, limit);
        Map<String, Object> view = new LinkedHashMap<>();
        if (scope != null) {
            view.put("refreshedAt", scope.refreshedAt());
            view.put("stale", WebDupeCache.stale(scope, System.currentTimeMillis(), settings.dupeCacheRefreshMs));
            view.put("backgroundEnabled", settings.dupeCacheBackground);
            jobs.values().stream().filter(job -> job.background && job.username.equals(session.username)
                    && path.equals(job.dupeScope) && limit == job.dupeLimit
                    && (job.state.equals("queued") || job.state.equals("running"))).findFirst().ifPresent(job -> {
                        view.put("refreshJobId", job.id);
                        view.put("refreshState", job.state);
                        view.put("progress", job.progress.snapshot());
                    });
        }
        sendJson(exchange, 200, view);
    }

    private synchronized void refreshDupeCache() {
        if (stopping || !settings.allowedCommands.contains("site dupe2")
                || dupeExecutor.getActiveCount() != 0 || !dupeExecutor.getQueue().isEmpty()) return;
        try {
            long now = System.currentTimeMillis();
            for (var scope : dupeCache.due(now)) {
                String key = scope.username() + "\n" + scope.path() + "\n" + scope.limit();
                if (now - dupeRefreshAttempts.getOrDefault(key, 0L) < settings.dupeCacheRefreshMs) continue;
                dupeRefreshAttempts.put(key, now);
                if (dupeRefreshAttempts.size() > settings.dupeCacheMaximum * 2) dupeRefreshAttempts.entrySet()
                        .removeIf(e -> now - e.getValue() > settings.dupeCacheRefreshMs);
                pruneJobs();
                CommandJob job = new CommandJob(UUID.randomUUID().toString(), scope.username(), "DUPE2 background refresh " + scope.path());
                job.background = true;
                job.dupeScan = true;
                job.dupeScope = scope.path(); job.dupeLimit = scope.limit();
                jobs.put(job.id, job);
                try {
                    dupeExecutor.execute(() -> {
                        job.state = "running";
                        job.started = System.currentTimeMillis();
                        try {
                            WebAdminDupe.user(job.username);
                            scanDupe(job, scope.path(), scope.limit(), true);
                            job.paths = job.dupeResults.stream().map(WebAdminDupe.Row::path).toList();
                            job.addOutput("Background snapshot refreshed; no slave CRC scan or automatic deletion.");
                            job.state = "completed";
                        } catch (Exception | LinkageError e) {
                            job.state = "failed"; job.error = e.getMessage();
                            logger.warn("DUPE2 background refresh deferred: user={} scope={}", job.username, scope.path(), e);
                        } finally { job.finished = System.currentTimeMillis(); persistJob(job); }
                    });
                } catch (RejectedExecutionException e) { jobs.remove(job.id); }
                return;
            }
        } catch (RuntimeException e) { logger.warn("DUPE2 background refresh scheduling failed", e); }
    }

    private void timers(HttpExchange exchange) throws IOException {
        requireMethod(exchange, "GET");
        List<Map<String, Object>> timers = new ArrayList<>();
        for (GlobalContext.TimerStatus status : GlobalContext.getGlobalContext().getTimerStatuses()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("name", status.getName());
            item.put("owner", status.getOwner());
            item.put("delayMillis", status.getDelay());
            item.put("periodMillis", status.getPeriod());
            item.put("fixedRate", status.isFixedRate());
            item.put("lastRun", status.getLastRun());
            item.put("lastError", status.getLastError());
            item.put("enabled", status.isEnabled());
            item.put("running", status.isRunning());
            timers.add(item);
        }
        sendJson(exchange, 200, Map.of(
                "timers", timers,
                "integrity", org.drftpd.zipscript.master.audit.IntegrityAudit.getSchedule(),
                "timeEvents", GlobalContext.getGlobalContext().getTimeEventNames()));
    }

    private void configFiles(HttpExchange exchange) throws IOException {
        requireMethod(exchange, "GET");
        Path configRoot = fileRoot(exchange, true);
        List<Map<String, Object>> files = new ArrayList<>();
        try (Stream<Path> stream = Files.walk(configRoot)) {
            stream.filter(path -> Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
                    .filter(path -> !Files.isSymbolicLink(path))
                    .filter(path -> {
                        String name = path.getFileName().toString();
                        return name.endsWith(".conf") || name.endsWith(".conf.dist");
                    })
                    .filter(path -> !configRoot.relativize(path).startsWith(".webadmin-backups"))
                    .sorted()
                    .forEach(path -> {
                        try {
                            Map<String, Object> item = new LinkedHashMap<>();
                            item.put("path", portable(configRoot.relativize(path)));
                            item.put("size", Files.size(path));
                            item.put("modified", Files.getLastModifiedTime(path).toMillis());
                            files.add(item);
                        } catch (IOException e) {
                            logger.debug("Skipping unreadable config file {}", path, e);
                        }
                    });
        }
        sendJson(exchange, 200, Map.of("files", files));
    }

    private synchronized void configFile(HttpExchange exchange, WebSessionToken session) throws IOException {
        Path configRoot = fileRoot(exchange, true);
        if ("GET".equals(exchange.getRequestMethod())) {
            String relative = requiredQuery(exchange.getRequestURI(), "path");
            Path target = safeConfigFile(configRoot, relative);
            byte[] bytes = Files.readAllBytes(target);
            if (bytes.length > settings.maximumConfigBytes) {
                throw new ApiException(413, "Configuration file is too large");
            }
            sendJson(exchange, 200, Map.of(
                    "path", portable(configRoot.relativize(target)),
                    "content", new String(bytes, StandardCharsets.UTF_8),
                    "version", digest(bytes),
                    "modified", Files.getLastModifiedTime(target).toMillis()));
            return;
        }

        requireMethod(exchange, "PUT");
        ConfigPayload payload = readJson(exchange, ConfigPayload.class, settings.maximumConfigBytes + 64 * 1024);
        if (payload == null || blank(payload.path) || payload.content == null || blank(payload.version)) {
            throw new ApiException(400, "path, content and version are required");
        }
        saveConfig(exchange, session, configRoot, payload);
    }

    private synchronized void dupeScoring(HttpExchange exchange, WebSessionToken session) throws IOException {
        if (!settings.allowedCommands.contains("site dupe2")) throw new ApiException(403, "DUPE2 is disabled");
        Path target = safeConfigFile(settings.configRoot, "plugins/autofreespace.conf");
        byte[] bytes = Files.readAllBytes(target);
        if (bytes.length > settings.maximumConfigBytes) throw new ApiException(413, "Configuration file is too large");
        String content = new String(bytes, StandardCharsets.UTF_8);
        if (exchange.getRequestMethod().equals("GET")) {
            sendJson(exchange, 200, Map.of("rules", WebAdminDupeScoring.read(content), "version", digest(bytes)));
            return;
        }
        requireMethod(exchange, "PUT");
        var request = readJson(exchange, DupeScoringPayload.class, 256 * 1024);
        if (request == null || !"save-shared-scoring".equals(request.confirm) || blank(request.version))
            throw new ApiException(400, "Shared scoring confirmation and version are required");
        ConfigPayload payload = new ConfigPayload();
        payload.path = "plugins/autofreespace.conf";
        payload.version = request.version;
        payload.content = WebAdminDupeScoring.replace(content, request.rules);
        saveConfig(exchange, session, settings.configRoot, payload);
    }

    private void saveConfig(HttpExchange exchange, WebSessionToken session, Path configRoot, ConfigPayload payload) throws IOException {
        Path target = safeConfigFile(configRoot, payload.path);
        byte[] existing = Files.readAllBytes(target);
        if (!MessageDigest.isEqual(digest(existing).getBytes(StandardCharsets.US_ASCII),
                payload.version.getBytes(StandardCharsets.US_ASCII))) {
            throw new ApiException(409, "The file changed since it was opened. Reload it before saving.");
        }
        byte[] updated = payload.content.getBytes(StandardCharsets.UTF_8);
        if (updated.length > settings.maximumConfigBytes) {
            throw new ApiException(413, "Configuration file is too large");
        }

        Path relative = configRoot.relativize(target);
        Path backup = configRoot.resolve(".webadmin-backups")
                .resolve(BACKUP_FORMAT.format(Instant.now())).resolve(relative).normalize();
        if (!backup.startsWith(configRoot.resolve(".webadmin-backups"))) {
            throw new ApiException(400, "Invalid configuration path");
        }
        Files.createDirectories(backup.getParent());
        Files.copy(target, backup, StandardCopyOption.COPY_ATTRIBUTES);

        Path temporary = Files.createTempFile(target.getParent(), ".webadmin-", ".tmp");
        try {
            Files.write(temporary, updated, StandardOpenOption.TRUNCATE_EXISTING);
            try {
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
        logger.info("Webadmin user [{}] updated config [{}]; backup [{}]",
                session.username, target, backup);
        sendJson(exchange, 200, Map.of("path", portable(relative), "version", digest(updated),
                "modified", Files.getLastModifiedTime(target).toMillis()));
    }

    private void logFiles(HttpExchange exchange, WebSessionToken session) throws IOException {
        requireMethod(exchange, "GET");
        if (remoteLogs(exchange, false, session)) return;
        Path logsRoot = fileRoot(exchange, false);
        List<Map<String, Object>> files = new ArrayList<>();
        for (String relative : org.drftpd.slave.LogArchives.list(logsRoot)) {
            Path path = logsRoot.resolve(relative);
            try {
                files.add(Map.of(
                        "path", portable(logsRoot.relativize(path)),
                        "date", org.drftpd.slave.LogArchives.date(relative),
                        "archived", org.drftpd.slave.LogArchives.archived(relative),
                        "size", Files.size(path),
                        "modified", Files.getLastModifiedTime(path).toMillis()));
            } catch (IOException e) {
                logger.debug("Skipping unreadable log file {}", path, e);
            }
        }
        sendJson(exchange, 200, Map.of("files", files, "defaultLines", settings.defaultLogLines,
                "maximumLines", settings.maximumLogLines));
    }

    private void logTail(HttpExchange exchange, WebSessionToken session) throws IOException {
        requireMethod(exchange, "GET");
        if (remoteLogs(exchange, true, session)) return;
        Path logsRoot = fileRoot(exchange, false);
        Map<String, String> query = query(exchange.getRequestURI());
        String relative = query.get("file");
        if (blank(relative)) {
            throw new ApiException(400, "file is required");
        }
        int lines = settings.defaultLogLines;
        if (query.containsKey("lines")) {
            try {
                lines = Integer.parseInt(query.get("lines"));
            } catch (NumberFormatException e) {
                throw new ApiException(400, "lines must be an integer");
            }
        }
        lines = Math.max(1, Math.min(settings.maximumLogLines, lines));
        if (relative.endsWith(".log.gz")) {
            String owner = session.username + "|" + logsRoot;
            String job = query.get("job");
            var preview = job == null ? logArchives.start(owner, logsRoot, relative, lines) : logArchives.status(owner, job);
            if (!preview.file().equals(relative)) throw new ApiException(400, "Archive job does not match selected file");
            sendJson(exchange, preview.state().equals("queued") || preview.state().equals("running") ? 202 : 200, preview);
            return;
        }
        Path target = safeExistingFile(logsRoot, relative);
        if (!target.getFileName().toString().endsWith(".log")) throw new ApiException(400, "Only log files are supported");
        sendJson(exchange, 200, Map.of(
                "file", portable(logsRoot.relativize(target)),
                "content", tail(target, lines),
                "modified", Files.getLastModifiedTime(target).toMillis()));
    }

    private void commands(HttpExchange exchange, WebSessionToken session) throws IOException {
        requireMethod(exchange, "POST");
        CommandPayload payload = readJson(exchange, CommandPayload.class, MAX_COMMAND_BODY);
        if (payload == null || blank(payload.command)) {
            throw new ApiException(400, "command is required");
        }
        ResolvedCommand resolved = resolveCommand(payload.command);
        if (resolved == null || !settings.allowedCommands.contains(resolved.name)) {
            throw new ApiException(403, "Command is not enabled for web administration");
        }

        pruneJobs();
        CommandJob job = new CommandJob(UUID.randomUUID().toString(), session.username,
                resolved.name + (resolved.argument.isEmpty() ? "" : " " + resolved.argument));
        job.saveHistory = !(payload.dashboard && (resolved.name.equalsIgnoreCase("site swho")
                || (resolved.name.equalsIgnoreCase("site status") && resolved.argument.equalsIgnoreCase("ALL"))));
        jobs.put(job.id, job);
        try {
            commandExecutor.execute(() -> runCommand(job, resolved));
        } catch (RejectedExecutionException e) {
            jobs.remove(job.id);
            throw e;
        }
        sendJson(exchange, 202, jobView(job));
    }

    private void runCommand(CommandJob job, ResolvedCommand resolved) {
        job.state = "running";
        job.started = System.currentTimeMillis();
        try {
            executeCommand(job, resolved);
            job.state = "completed";
        } catch (Throwable e) {
            job.state = "failed";
            job.error = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            logger.error("Webadmin command failed for user [{}]: {}", job.username, job.command, e);
        } finally {
            job.finished = System.currentTimeMillis();
            persistJob(job);
        }
    }

    private int executeCommand(CommandJob job, ResolvedCommand resolved) throws Exception {
        return executeCommand(job, resolved, new WebCommandSession(job));
    }

    private int executeCommand(CommandJob job, ResolvedCommand resolved, WebCommandSession session) throws Exception {
            WebAdminDupe.user(job.username);
            HashMap<String, Properties> commands = GlobalContext.getConnectionManager().getCommands();
            Properties properties = commands.get(resolved.name);
            if (properties == null) {
                throw new IllegalStateException("Command disappeared after reload: " + resolved.name);
            }
            session.setCommands(commands);
            CommandManagerInterface manager = GlobalContext.getConnectionManager().getCommandManager();
            CommandRequestInterface request = manager.newRequest(resolved.name, resolved.argument,
                    new DirectoryHandle("/"), job.username, session, properties);
            CommandResponseInterface response = manager.execute(request);
            if (response != null) {
                session.printOutput(new FtpReply(response));
            }
            logger.info("Webadmin user [{}] ran command [{} {}]", job.username, resolved.name, resolved.argument);
            return response == null ? 500 : response.getCode();
    }

    private void commandJob(HttpExchange exchange, WebSessionToken session, String id) throws IOException {
        requireMethod(exchange, "GET");
        CommandJob job = jobs.get(id);
        if (job == null) {
            if (recovery != null) {
                var live = recovery.historyView();
                if (id.equals(live.get("id")) && session.username.equals(live.get("owner"))) {
                    sendJson(exchange, 200, live);
                    return;
                }
            }
            try {
                var saved = history.read(session.username, id);
                markInterrupted(saved);
                saved.addProperty("readOnly", true);
                sendJson(exchange, 200, saved);
                return;
            } catch (IOException | IllegalArgumentException e) { throw new ApiException(404, "Saved result unavailable"); }
        }
        if (!job.username.equals(session.username)) {
            throw new ApiException(404, "Command job not found");
        }
        sendJson(exchange, 200, jobView(job));
    }

    private Map<String, Object> jobView(CommandJob job) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", job.id);
        view.put("command", job.command);
        view.put("created", job.created);
        view.put("state", job.state);
        view.put("started", job.started);
        view.put("finished", job.finished);
        view.put("error", job.error);
        view.put("output", job.snapshotOutput());
        view.put("paths", job.paths);
        view.put("dupeScan", job.dupeScan);
        view.put("archiveRows", job.archiveRows);
        view.put("dupeResults", job.dupeResults);
        view.put("cache", job.cache);
        view.put("background", job.background);
        view.put("webScoringRules", job.webScoringRules);
        view.put("truncated", job.truncated);
        view.put("progress", job.progress.snapshot());
        long now = System.currentTimeMillis();
        view.put("serverTime", now);
        view.put("elapsedMs", job.started > 0 ? Math.max(0, (job.finished > 0 ? job.finished : now) - job.started) : 0);
        return view;
    }

    private ResolvedCommand resolveCommand(String raw) {
        String chosen = null;
        int end = -1;
        for (String command : GlobalContext.getConnectionManager().getCommands().keySet()) {
            StringBuilder expression = new StringBuilder("(?i)^\\s*");
            String[] words = command.split(" ");
            for (int index = 0; index < words.length; index++) {
                if (index > 0) {
                    expression.append("\\s+");
                }
                expression.append(Pattern.quote(words[index]));
            }
            expression.append("(?=\\s|$)");
            Matcher matcher = Pattern.compile(expression.toString()).matcher(raw);
            if (matcher.find() && (chosen == null || command.length() > chosen.length())) {
                chosen = command;
                end = matcher.end();
            }
        }
        if (chosen == null) {
            return null;
        }
        return new ResolvedCommand(chosen.toLowerCase(Locale.ROOT), raw.substring(end).trim());
    }

    private void restart(HttpExchange exchange, WebSessionToken session) throws IOException {
        requireMethod(exchange, "POST");
        RestartPayload payload = readJson(exchange, RestartPayload.class, 4096);
        if (payload == null || !"restart".equals(payload.confirm)) {
            throw new ApiException(400, "Restart confirmation is required");
        }
        logger.warn("Webadmin user [{}] requested a graceful master restart", session.username);
        sendJson(exchange, 202, Map.of("message",
                "Master shutdown accepted. The service supervisor must be configured to restart it."));
        Thread restart = new Thread(() -> {
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            GlobalContext.getGlobalContext().shutdown("Restart requested by webadmin user " + session.username);
        }, "WebAdmin-Restart");
        restart.setDaemon(false);
        restart.start();
    }

    private void staticResource(HttpExchange exchange, String requestPath) throws IOException {
        requireMethod(exchange, "GET");
        if ("/home".equals(requestPath)) {
            try { requireSession(exchange); }
            catch (ApiException e) {
                if (e.status != 401) throw e;
                exchange.getResponseHeaders().set("Location", "/login");
                exchange.getResponseHeaders().set("Cache-Control", "no-store");
                exchange.sendResponseHeaders(303, -1);
                return;
            }
        }
        String path = Set.of("/", "/login", "/home").contains(requestPath) ? "/index.html" : requestPath;
        String contentType = STATIC_TYPES.get(path);
        if (contentType == null) {
            throw new ApiException(404, "Not found");
        }
        try (InputStream input = WebAdminServer.class.getResourceAsStream("/webadmin" + path)) {
            if (input == null) {
                throw new ApiException(404, "Not found");
            }
            byte[] content = input.readAllBytes();
            exchange.getResponseHeaders().set("Content-Type", contentType);
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            exchange.sendResponseHeaders(200, content.length);
            exchange.getResponseBody().write(content);
        }
    }

    private Path safeConfigFile(Path root, String relative) {
        Path file = safeExistingFile(root, relative);
        String name = file.getFileName().toString();
        if (!name.endsWith(".conf") && !name.endsWith(".conf.dist")) {
            throw new ApiException(400, "Only .conf and .conf.dist files are supported");
        }
        return file;
    }

    private Path safeExistingFile(Path root, String relative) {
        if (blank(relative) || relative.indexOf('\0') >= 0) {
            throw new ApiException(400, "Invalid path");
        }
        Path requested = Path.of(relative.replace('/', java.io.File.separatorChar));
        if (requested.isAbsolute()) {
            throw new ApiException(400, "Absolute paths are not allowed");
        }
        Path target = root.resolve(requested).normalize();
        if (!target.startsWith(root) || target.startsWith(root.resolve(".webadmin-backups"))) {
            throw new ApiException(400, "Invalid path");
        }
        Path current = root;
        for (Path part : root.relativize(target)) {
            current = current.resolve(part);
            if (Files.isSymbolicLink(current)) {
                throw new ApiException(400, "Symbolic links are not allowed");
            }
        }
        if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new ApiException(404, "File not found");
        }
        return target;
    }

    private String tail(Path path, int requestedLines) throws IOException {
        long size = Files.size(path);
        int bytesToRead = (int) Math.min(size, MAX_LOG_BYTES);
        if (bytesToRead == 0) {
            return "";
        }
        ByteBuffer buffer = ByteBuffer.allocate(bytesToRead);
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ)) {
            channel.position(size - bytesToRead);
            while (buffer.hasRemaining() && channel.read(buffer) >= 0) {
                // Keep reading until the selected tail range is complete.
            }
        }
        String content = new String(buffer.array(), StandardCharsets.UTF_8);
        String[] lines = content.split("\\R", -1);
        int start = Math.max(0, lines.length - requestedLines - (content.endsWith("\n") ? 1 : 0));
        StringBuilder result = new StringBuilder();
        for (int index = start; index < lines.length; index++) {
            if (index == lines.length - 1 && lines[index].isEmpty()) {
                continue;
            }
            if (result.length() > 0) {
                result.append('\n');
            }
            result.append(lines[index]);
        }
        return result.toString();
    }

    private <T> T readJson(HttpExchange exchange, Class<T> type, int maximumBytes) throws IOException {
        byte[] body = exchange.getRequestBody().readNBytes(maximumBytes + 1);
        if (body.length > maximumBytes) {
            throw new ApiException(413, "Request body is too large");
        }
        try {
            return gson.fromJson(new String(body, StandardCharsets.UTF_8), type);
        } catch (JsonSyntaxException e) {
            throw new ApiException(400, "Invalid JSON");
        }
    }

    private void sendJson(HttpExchange exchange, int status, Object value) throws IOException {
        byte[] body = gson.toJson(value).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(status, body.length);
        exchange.getResponseBody().write(body);
    }

    private void sendError(HttpExchange exchange, int status, String message) {
        try {
            sendJson(exchange, status, Map.of("error", message == null ? "Request failed" : message));
        } catch (IOException ignored) {
            // The client has already disconnected.
        }
    }

    private void secureHeaders(HttpExchange exchange) {
        Headers headers = exchange.getResponseHeaders();
        headers.set("Content-Security-Policy",
                "default-src 'self'; script-src 'self'; style-src 'self'; img-src 'self' data:; "
                        + "connect-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'");
        headers.set("Strict-Transport-Security", "max-age=31536000");
        headers.set("X-Content-Type-Options", "nosniff");
        headers.set("X-Frame-Options", "DENY");
        headers.set("Referrer-Policy", "no-referrer");
        headers.set("Permissions-Policy", "camera=(), microphone=(), geolocation=()");
    }

    private static void requireMethod(HttpExchange exchange, String method) {
        if (!method.equals(exchange.getRequestMethod())) {
            exchange.getResponseHeaders().set("Allow", method);
            throw new ApiException(405, "Method not allowed");
        }
    }

    private static boolean isMutation(HttpExchange exchange) {
        return Set.of("POST", "PUT", "PATCH", "DELETE").contains(exchange.getRequestMethod());
    }

    private static String cookie(HttpExchange exchange, String name) {
        List<String> headers = exchange.getRequestHeaders().get("Cookie");
        if (headers == null) {
            return null;
        }
        for (String header : headers) {
            for (String item : header.split(";")) {
                String[] pair = item.trim().split("=", 2);
                if (pair.length == 2 && name.equals(pair[0])) {
                    return pair[1];
                }
            }
        }
        return null;
    }

    private static String requiredQuery(URI uri, String name) {
        String value = query(uri).get(name);
        if (blank(value)) {
            throw new ApiException(400, name + " is required");
        }
        return value;
    }

    private static Map<String, String> query(URI uri) {
        Map<String, String> values = new HashMap<>();
        String raw = uri.getRawQuery();
        if (raw == null || raw.isEmpty()) {
            return values;
        }
        for (String item : raw.split("&")) {
            String[] pair = item.split("=", 2);
            String key = URLDecoder.decode(pair[0], StandardCharsets.UTF_8);
            String value = pair.length == 2 ? URLDecoder.decode(pair[1], StandardCharsets.UTF_8) : "";
            values.put(key, value);
        }
        return values;
    }

    private static String portable(Path path) {
        return path.toString().replace('\\', '/');
    }

    private static String digest(byte[] content) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(content);
            StringBuilder result = new StringBuilder(digest.length * 2);
            for (byte value : digest) {
                result.append(String.format("%02x", value));
            }
            return result.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    private String randomToken() {
        byte[] token = new byte[32];
        random.nextBytes(token);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(token);
    }

    private void pruneJobs() {
        if (jobs.size() < 200) {
            return;
        }
        long cutoff = System.currentTimeMillis() - TimeUnit.HOURS.toMillis(1);
        jobs.values().removeIf(job -> {
            if (job.finished > 0 && job.finished < cutoff) { persistJob(job); return true; }
            return false;
        });
        int excess = jobs.size() - 199;
        if (excess > 0) {
            jobs.values().stream()
                    .filter(job -> job.finished > 0)
                    .sorted(Comparator.comparingLong(job -> job.created))
                    .limit(excess)
                    .map(job -> job.id)
                    .toList()
                    .forEach(id -> { persistJob(jobs.get(id)); jobs.remove(id); });
        }
    }

    private static void markInterrupted(com.google.gson.JsonObject saved) {
        String state = saved.get("state").getAsString();
        if (List.of("queued", "running", "paused", "stopping").contains(state)) {
            saved.addProperty("state", "interrupted");
            saved.addProperty("error", "Interrupted by master/WebAdmin restart. Not automatically replayed.");
        }
    }

    private void checkpointHistory() {
        try {
            for (CommandJob job : jobs.values()) persistJob(job);
            SrrdbRecovery current = recovery;
            if (current != null) current.checkpointHistory();
        } catch (Exception e) { logger.error("WebAdmin history checkpoint failed", e); }
    }

    private void persistJob(CommandJob job) {
        if (job == null || !job.saveHistory) return;
        synchronized (job) {
            String version = job.state + ":" + job.output.size() + ":" + job.finished + ":" + job.dupeResults.size() + ":" + job.archiveRows.size();
            if (version.equals(job.persistedVersion)) return;
            try { history.save(job.username, jobView(job)); job.persistedVersion = version; }
            catch (IOException e) { logger.error("Cannot save WebAdmin result {}", job.id, e); }
        }
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    private static ThreadPoolExecutor executor(int threads, int queue, String name) {
        return new ThreadPoolExecutor(threads, threads, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(queue), new NamedThreadFactory(name),
                new ThreadPoolExecutor.AbortPolicy());
    }

    private static final class NamedThreadFactory implements ThreadFactory {
        private final String name;
        private int sequence;

        private NamedThreadFactory(String name) {
            this.name = name;
        }

        @Override
        public synchronized Thread newThread(Runnable runnable) {
            Thread thread = new Thread(runnable, name + "-" + ++sequence);
            thread.setDaemon(true);
            return thread;
        }
    }

    private static final class LoginAttempt {
        private long windowStart = System.currentTimeMillis();
        private int failures;

        synchronized boolean allowed(int maximum, int windowSeconds) {
            resetIfExpired(windowSeconds);
            return failures < maximum;
        }

        synchronized void failure() {
            failures++;
        }

        synchronized void success() {
            failures = 0;
            windowStart = System.currentTimeMillis();
        }

        private void resetIfExpired(int windowSeconds) {
            if (System.currentTimeMillis() - windowStart > TimeUnit.SECONDS.toMillis(windowSeconds)) {
                failures = 0;
                windowStart = System.currentTimeMillis();
            }
        }
    }

    static final class WebSessionToken {
        private final String id;
        private final String csrf;
        private final String username;
        final long expires;

        WebSessionToken(String id, String csrf, String username, int timeoutMinutes) {
            this(id, csrf, username, timeoutMinutes, System.currentTimeMillis());
        }

        WebSessionToken(String id, String csrf, String username, int timeoutMinutes, long now) {
            this.id = id;
            this.csrf = csrf;
            this.username = username;
            expires = now + TimeUnit.MINUTES.toMillis(timeoutMinutes);
        }

        private boolean expired() {
            return expired(System.currentTimeMillis());
        }

        boolean expired(long now) {
            return now >= expires;
        }
    }

    private static final class WebCommandSession extends Session {
        private final CommandJob job;

        private WebCommandSession(CommandJob job) {
            this.job = job;
        }

        @Override
        public boolean isSecure() {
            return true;
        }

        @Override
        public void printOutput(Object value) {
            addOutput(value);
        }

        @Override
        public void printOutput(int code, Object value) {
            addOutput(code + "- " + value);
        }

        private void addOutput(Object value) {
            String text = String.valueOf(value).replace("\r", "");
            for (String line : text.split("\n")) {
                if (!line.isEmpty()) {
                    job.addOutput(line);
                }
            }
        }
    }

    private static final class CommandJob {
        private boolean saveHistory = true;
        private String persistedVersion;
        private final String id;
        private final String username;
        private final String command;
        private final long created = System.currentTimeMillis();
        private final List<String> output = new ArrayList<>();
        private volatile String state = "queued";
        private volatile long started;
        private volatile long finished;
        private volatile String error;
        private volatile boolean truncated;
        private volatile boolean dupeScan;
        private volatile boolean background;
        private volatile String dupeScope;
        private volatile int dupeLimit;
        private volatile Map<String, Object> cache = Map.of();
        private volatile List<org.drftpd.archive.master.archivetypes.ArchiveType.ReorganizationRow> archiveRows = List.of();
        private volatile List<WebAdminDupe.Row> dupeResults = List.of();
        private volatile List<WebAdminDupeScoring.Rule> webScoringRules = List.of();
        private volatile List<String> paths = List.of();
        private final WebJobProgress progress = new WebJobProgress();

        private CommandJob(String id, String username, String command) {
            this.id = id;
            this.username = username;
            this.command = command;
        }

        private synchronized void addOutput(String line) {
            if (output.size() < MAX_COMMAND_OUTPUT_LINES) {
                output.add(line);
            } else {
                truncated = true;
            }
        }

        private synchronized List<String> snapshotOutput() {
            return new ArrayList<>(output);
        }
    }

    private record ResolvedCommand(String name, String argument) { }

    private static final class LoginPayload {
        private String username;
        private String password;
    }

    private static final class DupeScoringPayload {
        private List<WebAdminDupeScoring.Rule> rules;
        private String version;
        private String confirm;
    }

    private static final class ConfigPayload {
        private String path;
        private String content;
        private String version;
    }

    private static final class CommandPayload {
        private String command;
        private boolean dashboard;
    }

    private static final class DupePayload {
        private boolean refresh;
        private List<WebAdminDupeScoring.Rule> rules;
        private String destination;
        private Integer limit;
        private String action;
        private String path;
        private String scanId;
        private List<String> paths;
        private String confirm;
    }

    private static final class ArchivePreviewPayload {
        private String section;
        private String destination;
        private String template;
        private int rule;
        private int limit = 100;
    }

    private static final class RestartPayload {
        private String confirm;
    }

    private static final class RecoveryPayload {
        private String action;
        private String id;
        private String path;
        private boolean recursive;
    }

    private static final class ApiException extends RuntimeException {
        private final int status;

        private ApiException(int status, String message) {
            super(message);
            this.status = status;
        }
    }
}
