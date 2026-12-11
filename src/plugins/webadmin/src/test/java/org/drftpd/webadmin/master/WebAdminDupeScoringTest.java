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
        var exchange = mock(HttpExchange.class);
        when(exchange.getRequestMethod()).thenReturn(method);
        when(exchange.getRequestHeaders()).thenReturn(new Headers());
        when(exchange.getResponseHeaders()).thenReturn(new Headers());
        when(exchange.getRequestBody()).thenReturn(new ByteArrayInputStream(new Gson().toJson(body).getBytes(StandardCharsets.UTF_8)));
        var output = new ByteArrayOutputStream();
        when(exchange.getResponseBody()).thenReturn(output);
        var handler = WebAdminServer.class.getDeclaredMethod("dupeScoring", HttpExchange.class, WebAdminServer.WebSessionToken.class);
        handler.setAccessible(true);
        handler.invoke(panel, exchange, session);
        return JsonParser.parseString(output.toString(StandardCharsets.UTF_8)).getAsJsonObject();
    }
}
