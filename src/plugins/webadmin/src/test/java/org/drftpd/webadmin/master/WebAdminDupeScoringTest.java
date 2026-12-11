package org.drftpd.webadmin.master;

import com.google.gson.Gson;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.InvocationTargetException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class WebAdminDupeScoringTest {
    @TempDir Path root;

    @Test void previewScoresOnlyNamesAndPreservesSharedDecisionsAndMetadata() {
        var row = new WebAdminDupe.Row("/FRENCH/Example.Movie.MULTI-GRP", "movie", "KEEP", 500, false,
                100, 10, 10, 1000L, 1790000000000L, null);
        var rules = List.of(new WebAdminDupeScoring.Rule("multi", 75),
                new WebAdminDupeScoring.Rule("FRENCH", 900), new WebAdminDupeScoring.Rule("GRP$", -25));
        var scored = WebAdminDupeScoring.preview(List.of(row), rules).get(0);
        assertEquals(50, scored.webScore());
        assertEquals(500, scored.score());
        assertEquals("KEEP", scored.status());
        assertFalse(scored.eligible());
        assertEquals(row.addedAt(), scored.addedAt());
        assertEquals(row.sizeBytes(), scored.sizeBytes());
        assertEquals(row.completionPercent(), scored.completionPercent());
        assertNull(row.webScore());
    }

    @Test void webScoringJobIsIsolatedFromSharedConfigurationAndOtherUsers() throws Exception {
        Files.createDirectories(root.resolve("plugins"));
        Path config = root.resolve("plugins/autofreespace.conf");
        Files.writeString(config, "mode=Disabled\ndupe.score.1.regex=MULTI\ndupe.score.1.points=500\n");
        String before = Files.readString(config);
        Properties settings = new Properties(); settings.setProperty("config.root", root.toString());
        var panel = new WebAdminServer(new WebAdminSettings(settings));
        try {
            var jobClass = Class.forName(WebAdminServer.class.getName() + "$CommandJob");
            var constructor = jobClass.getDeclaredConstructor(String.class, String.class, String.class);
            constructor.setAccessible(true);
            Object source = constructor.newInstance("source", "another-user", "DUPE2 scan /SECTION");
            set(source, "dupeScan", true); set(source, "state", "completed");
            set(source, "paths", List.of("/SECTION/Example.Movie.MULTI-GRP"));
            set(source, "dupeResults", List.of(new WebAdminDupe.Row("/SECTION/Example.Movie.MULTI-GRP", "movie", "KEEP", 500,
                    false, 100, 10, 10, 1000L, 1790000000000L, null)));
            var jobsField = WebAdminServer.class.getDeclaredField("jobs"); jobsField.setAccessible(true);
            @SuppressWarnings("unchecked") var jobs = (Map<String, Object>) jobsField.get(panel);
            jobs.put("source", source);
            var executorField = WebAdminServer.class.getDeclaredField("dupeExecutor"); executorField.setAccessible(true);
            var executor = mock(java.util.concurrent.ThreadPoolExecutor.class);
            doAnswer(call -> { ((Runnable) call.getArgument(0)).run(); return null; }).when(executor).execute(any(Runnable.class));
            executorField.set(panel, executor);
            var session = new WebAdminServer.WebSessionToken("test", "csrf", "siteop", 1440, System.currentTimeMillis());
            var request = Map.of("action", "rescore", "scanId", "source", "rules", List.of(new WebAdminDupeScoring.Rule("MULTI", 25)));
            assertTrue(assertThrows(InvocationTargetException.class,
                    () -> invoke(panel, session, "dupe2", "POST", request)).getCause().getMessage().contains("scan not found"));
            // Use a new owner-matching source without modifying the immutable owner field.
            Object own = constructor.newInstance("own", "siteop", "DUPE2 scan /SECTION");
            for (String field : List.of("dupeScan", "state", "paths", "dupeResults")) {
                var value = jobClass.getDeclaredField(field); value.setAccessible(true); set(own, field, value.get(source));
            }
            jobs.put("own", own);
            var user = mock(org.drftpd.master.usermanager.User.class);
            var directory = mock(org.drftpd.master.vfs.DirectoryHandle.class);
            try (var data = mockStatic(WebAdminDupe.class)) {
                data.when(() -> WebAdminDupe.user("siteop")).thenReturn(user);
                data.when(() -> WebAdminDupe.directory(eq(user), anyString())).thenReturn(directory);
                var result = invoke(panel, session, "dupe2", "POST", Map.of("action", "rescore", "scanId", "own", "rules", request.get("rules")));
                assertEquals("completed", result.get("state").getAsString());
                var row = result.getAsJsonArray("dupeResults").get(0).getAsJsonObject();
                assertEquals(25, row.get("webScore").getAsInt());
                assertEquals(500, row.get("score").getAsInt());
                assertEquals("KEEP", row.get("status").getAsString());
                assertEquals(1, result.getAsJsonArray("webScoringRules").size());
                assertEquals("Calculating Web scores", result.getAsJsonObject("progress").get("phase").getAsString());
                assertEquals(1, result.getAsJsonObject("progress").get("completed").getAsInt());
                assertEquals(1, result.getAsJsonObject("progress").get("total").getAsInt());
                assertTrue(result.get("elapsedMs").getAsLong() >= 0);
                assertTrue(result.get("serverTime").getAsLong() > 0);
            }
            assertEquals(before, Files.readString(config));
            assertFalse(Files.exists(root.resolve(".webadmin-backups")));
        } finally { panel.stop(); }
    }

    private static void set(Object object, String name, Object value) throws Exception {
        var field = object.getClass().getDeclaredField(name); field.setAccessible(true); field.set(object, value);
    }

    @Test void preservesUnrelatedConfigurationAndParsesLogicalProperties() throws Exception {
        String original = "# keep this comment\r\nmode=Disabled\r\ndupe.keep.1.regex=KEEP\r\n"
                + "dupe.score.1.regex=(?i)foo\\\r\n  bar\r\ndupe.score.1.points=20\r\n"
                + "dupe\\u002escore.9.regex=old\r\nexcluded.file.1=*.tmp\r\n";
        assertEquals("(?i)foobar", WebAdminDupeScoring.read(original).get(0).regex());
        var rules = List.of(new WebAdminDupeScoring.Rule("(?i)\\bFRENCH\\b", 130),
                new WebAdminDupeScoring.Rule("(?i)caf\u00e9", -25));
        String replaced = WebAdminDupeScoring.replace(original, rules);
        assertTrue(replaced.startsWith("# keep this comment\r\nmode=Disabled\r\ndupe.keep.1.regex=KEEP\r\nexcluded.file.1=*.tmp\r\n"));
        assertEquals(rules, WebAdminDupeScoring.read(replaced));
        var properties = new Properties();
        properties.load(new ByteArrayInputStream(replaced.getBytes(StandardCharsets.ISO_8859_1)));
        assertEquals("(?i)caf\u00e9", properties.getProperty("dupe.score.2.regex"));
        assertFalse(properties.containsKey("dupe.score.9.regex"));
    }

    @Test void defaultRulesMatchExistingScoringAndValidationRejectsBadInput() throws Exception {
        assertEquals(List.of(200, 120, 50, 300, 200, 100),
                WebAdminDupeScoring.read("mode=Disabled").stream().map(WebAdminDupeScoring.Rule::points).toList());
        for (var rules : List.of(List.<WebAdminDupeScoring.Rule>of(),
                List.of(new WebAdminDupeScoring.Rule("[", 1)),
                List.of(new WebAdminDupeScoring.Rule("", 1)),
                List.of(new WebAdminDupeScoring.Rule("a\nb", 1)),
                List.of(new WebAdminDupeScoring.Rule("ok", null)),
                List.of(new WebAdminDupeScoring.Rule("ok", Integer.MIN_VALUE)))) {
            assertThrows(IllegalArgumentException.class, () -> WebAdminDupeScoring.replace("mode=Disabled", rules));
        }
        assertThrows(IllegalArgumentException.class, () -> WebAdminDupeScoring.validate(
                java.util.Collections.nCopies(101, new WebAdminDupeScoring.Rule("ok", 1))));
    }

    @Test void scoringEndpointBacksUpConfigAndRejectsStaleOrUnconfirmedWrites() throws Exception {
        Files.createDirectories(root.resolve("plugins"));
        Path config = root.resolve("plugins/autofreespace.conf");
        String original = "mode=Disabled\nkeepFree=1GB\ndupe.score.1.regex=FRENCH\ndupe.score.1.points=120\n";
        Files.writeString(config, original);
        Properties settings = new Properties();
        settings.setProperty("config.root", root.toString());
        settings.setProperty("logs.root", root.resolve("logs").toString());
        var panel = new WebAdminServer(new WebAdminSettings(settings));
        try {
            var session = new WebAdminServer.WebSessionToken("test", "csrf", "siteop", 1440, System.currentTimeMillis());
            var get = invoke(panel, session, "GET", null);
            String version = get.get("version").getAsString();
            Map<String, Object> request = new java.util.HashMap<>(Map.of("version", version,
                    "rules", List.of(new WebAdminDupeScoring.Rule("MULTI", 250))));
            assertTrue(assertThrows(InvocationTargetException.class, () -> invoke(panel, session, "PUT", request))
                    .getCause().getMessage().contains("confirmation"));
            assertEquals(original, Files.readString(config));
            request.put("confirm", "save-shared-scoring");
            var saved = invoke(panel, session, "PUT", request);
            assertNotEquals(version, saved.get("version").getAsString());
            assertEquals(250, WebAdminDupeScoring.read(Files.readString(config)).get(0).points());
            try (var backups = Files.walk(root.resolve(".webadmin-backups"))) {
                Path backup = backups.filter(Files::isRegularFile).findFirst().orElseThrow();
                assertEquals(original, Files.readString(backup));
            }
            assertTrue(assertThrows(InvocationTargetException.class, () -> invoke(panel, session, "PUT", request))
                    .getCause().getMessage().contains("file changed"));
            assertEquals(250, WebAdminDupeScoring.read(Files.readString(config)).get(0).points());
        } finally { panel.stop(); }
    }

    private com.google.gson.JsonObject invoke(WebAdminServer panel, WebAdminServer.WebSessionToken session,
                                              String method, Object body) throws Exception {
        return invoke(panel, session, "dupeScoring", method, body);
    }

    private com.google.gson.JsonObject invoke(WebAdminServer panel, WebAdminServer.WebSessionToken session,
                                              String handlerName, String method, Object body) throws Exception {
        var exchange = mock(HttpExchange.class);
        when(exchange.getRequestMethod()).thenReturn(method);
        when(exchange.getRequestHeaders()).thenReturn(new Headers());
        when(exchange.getResponseHeaders()).thenReturn(new Headers());
        when(exchange.getRequestBody()).thenReturn(new ByteArrayInputStream(new Gson().toJson(body).getBytes(StandardCharsets.UTF_8)));
        var output = new ByteArrayOutputStream();
        when(exchange.getResponseBody()).thenReturn(output);
        var handler = WebAdminServer.class.getDeclaredMethod(handlerName, HttpExchange.class, WebAdminServer.WebSessionToken.class);
        handler.setAccessible(true);
        handler.invoke(panel, exchange, session);
        return JsonParser.parseString(output.toString(StandardCharsets.UTF_8)).getAsJsonObject();
    }
}
