package org.drftpd.webadmin.master;

import java.io.IOException;
import java.io.StringReader;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.regex.Pattern;

final class WebAdminDupeScoring {
    record Rule(String regex, Integer points) { }

    private WebAdminDupeScoring() { }

    static List<Rule> read(String content) throws IOException {
        var properties = properties(content);
        List<Rule> rules = new ArrayList<>();
        for (int i = 1; properties.containsKey("dupe.score." + i + ".regex"); i++) {
            if (i > 100) throw new IllegalArgumentException("At most 100 scoring rules can be edited");
            rules.add(new Rule(properties.getProperty("dupe.score." + i + ".regex"),
                    Integer.valueOf(properties.getProperty("dupe.score." + i + ".points", "0"))));
        }
        if (rules.isEmpty()) {
            String[] tags = {"MULTI", "FRENCH", "SUBFRENCH", "2160P", "1080P", "720P"};
            int[] points = {200, 120, 50, 300, 200, 100};
            for (int i = 0; i < tags.length; i++)
                rules.add(new Rule("(?i)(^|[._ -])" + tags[i] + "([._ -]|$)", points[i]));
        }
        validate(rules);
        return List.copyOf(rules);
    }

    static void validate(List<Rule> rules) {
        if (rules == null || rules.isEmpty() || rules.size() > 100)
            throw new IllegalArgumentException("Between 1 and 100 scoring rules are required");
        for (int i = 0; i < rules.size(); i++) {
            Rule rule = rules.get(i);
            if (rule == null || rule.regex() == null || rule.regex().isBlank() || rule.regex().length() > 1024
                    || rule.regex().chars().anyMatch(Character::isISOControl)
                    || rule.points() == null || Math.abs((long) rule.points()) > 1000000)
                throw new IllegalArgumentException("Invalid scoring rule " + (i + 1));
            try { Pattern.compile(rule.regex()); }
            catch (java.util.regex.PatternSyntaxException e) {
                throw new IllegalArgumentException("Invalid regex in scoring rule " + (i + 1) + ": " + e.getDescription());
            }
        }
    }

    static List<WebAdminDupe.Row> preview(List<WebAdminDupe.Row> rows, List<Rule> rules) {
        return preview(rows, rules, new WebJobProgress());
    }

    static List<WebAdminDupe.Row> preview(List<WebAdminDupe.Row> rows, List<Rule> rules, WebJobProgress progress) {
        validate(rules);
        var patterns = rules.stream().map(rule -> Pattern.compile(rule.regex(), Pattern.CASE_INSENSITIVE)).toList();
        List<WebAdminDupe.Row> result = new ArrayList<>();
        progress.update("Calculating Web scores", 0, (long) rows.size(), "");
        for (var row : rows) {
            if (Thread.currentThread().isInterrupted()) throw new IllegalStateException("Web scoring stopped");
            String name = row.path().substring(row.path().lastIndexOf('/') + 1);
            int score = 0;
            for (int i = 0; i < patterns.size(); i++)
                if (patterns.get(i).matcher(name).find()) score += rules.get(i).points();
            result.add(new WebAdminDupe.Row(row.path(), row.key(), row.status(), row.score(), row.eligible(),
                    row.completionPercent(), row.completedFiles(), row.totalFiles(), row.sizeBytes(), row.addedAt(), score));
            progress.update("Calculating Web scores", result.size(), (long) rows.size(), row.path());
        }
        return List.copyOf(result);
    }

    static String replace(String content, List<Rule> rules) throws IOException {
        validate(rules);
        StringBuilder kept = new StringBuilder(), block = new StringBuilder();
        // Parse complete logical properties, preserving unrelated lines and comments byte-for-byte.
        for (String line : content.split("(?<=\n)", -1)) {
            block.append(line);
            String physical = line.replaceFirst("[\r\n]+$", "");
            int slashes = 0;
            for (int i = physical.length() - 1; i >= 0 && physical.charAt(i) == '\\'; i--) slashes++;
            String trimmed = physical.stripLeading();
            boolean comment = block.length() == line.length() && (trimmed.startsWith("#") || trimmed.startsWith("!"));
            if (!comment && slashes % 2 != 0 && line.endsWith("\n")) continue;
            if (properties(block.toString()).stringPropertyNames().stream()
                    .noneMatch(key -> key.matches("dupe\\.score\\.[0-9]+\\.(regex|points)"))) kept.append(block);
            block.setLength(0);
        }
        if (!block.isEmpty() && properties(block.toString()).stringPropertyNames().stream()
                .noneMatch(key -> key.matches("dupe\\.score\\.[0-9]+\\.(regex|points)"))) kept.append(block);
        if (!kept.isEmpty() && kept.charAt(kept.length() - 1) != '\n') kept.append('\n');
        Properties updated = new Properties();
        for (int i = 0; i < rules.size(); i++) {
            updated.setProperty("dupe.score." + (i + 1) + ".regex", rules.get(i).regex());
            updated.setProperty("dupe.score." + (i + 1) + ".points", rules.get(i).points().toString());
        }
        ByteArrayOutputStream serialized = new ByteArrayOutputStream();
        updated.store(serialized, "DUPE2 scoring");
        return kept.append(serialized.toString(StandardCharsets.ISO_8859_1)).toString();
    }

    private static Properties properties(String content) throws IOException {
        Properties properties = new Properties();
        properties.load(new StringReader(content));
        return properties;
    }
}
