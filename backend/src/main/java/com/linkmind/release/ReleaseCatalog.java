package com.linkmind.release;

import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.*;
import java.util.regex.Pattern;

@Component
public final class ReleaseCatalog {
    record Header(String version, String date, String title, String summary, boolean announce) {}
    record Chapter(String id, String title, String body) {}
    record Release(Header header, String body, List<Chapter> chapters) {}

    private static final Pattern VERSION = Pattern.compile("(0|[1-9][0-9]*)[.](0|[1-9][0-9]*)[.](0|[1-9][0-9]*)");
    private static final Pattern HEADING = Pattern.compile("(?m)^## ([a-z][a-z0-9_-]*) (.+)$");
    final List<Release> published;

    ReleaseCatalog(ObjectMapper mapper) throws IOException {
        var entries = mapper.readValue(load("published.json"), Header[].class);
        var releases = new ArrayList<Release>();
        for (var header : entries) {
            String v = header.version();
            if (!VERSION.matcher(v).matches() || header.title().isBlank() || header.summary().isBlank())
                throw new IllegalArgumentException("Invalid release " + v);
            LocalDate.parse(header.date());
            if (!releases.isEmpty() && compare(releases.getLast().header().version(), v) <= 0)
                throw new IllegalArgumentException("Expected unique releases, newest first: " + v);
            var body = load(v + "/whats-new.md");
            if (body.isBlank() || body.length() > 8000) throw new IllegalArgumentException("Invalid release body " + v);
            releases.add(new Release(header, body, chapters(load(v + "/engineering.md"))));
        }
        if (releases.isEmpty()) throw new IllegalArgumentException("Missing published version");
        published = List.copyOf(releases);
    }

    private static String load(String name) throws IOException {
        return new ClassPathResource("releases/" + name).getContentAsString(StandardCharsets.UTF_8).strip();
    }

    static List<Chapter> chapters(String markdown) {
        var sections = new ArrayList<Chapter>();
        var ids = new HashSet<String>();
        var headings = HEADING.matcher(markdown);
        if (!headings.find() || headings.start() != 0) throw new IllegalArgumentException("Missing chapter heading");
        boolean more;
        do {
            String id = headings.group(1), title = headings.group(2);
            int start = headings.end();
            more = headings.find();
            String body = markdown.substring(start, more ? headings.start() : markdown.length()).strip();
            if (!ids.add(id) || body.isBlank() || body.length() > 6000)
                throw new IllegalArgumentException("Duplicate, empty or oversized release chapter " + id);
            sections.add(new Chapter(id, title, body));
        } while (more);
        return List.copyOf(sections);
    }

    static int compare(String a, String b) {
        var x = a.split("[.]");
        var y = b.split("[.]");
        for (int i = 0; i < 3; i++) {
            int diff = Integer.compare(Integer.parseInt(x[i]), Integer.parseInt(y[i]));
            if (diff != 0) return diff;
        }
        return 0;
    }

    Optional<Release> find(String version) {
        if ("current".equals(version) || "latest".equals(version)) return Optional.of(published.getFirst());
        return published.stream().filter(r -> r.header.version.equals(version)).findFirst();
    }
}
