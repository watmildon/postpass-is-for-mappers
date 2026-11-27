// SPDX-License-Identifier: MIT
package org.openstreetmap.josm.plugins.postpass.task;

import java.io.IOException;
import java.io.StringReader;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.logging.Level;

import jakarta.json.JsonArray;
import jakarta.json.JsonObject;
import jakarta.json.JsonReader;
import jakarta.json.JsonValue;

import org.openstreetmap.josm.data.Bounds;
import org.openstreetmap.josm.data.osm.DataSet;
import org.openstreetmap.josm.gui.progress.NullProgressMonitor;
import org.openstreetmap.josm.io.OsmApiException;
import org.openstreetmap.josm.io.OverpassDownloadReader;
import org.openstreetmap.josm.plugins.postpass.JsonSupport;
import org.openstreetmap.josm.tools.Logging;

/**
 * The Overpass side of the parity experiment (live only, see {@link ParityLiveTest}).
 *
 * The endpoint is the owner's private instance, resolved in this order: {@code OVERPASS_URL} or
 * {@code OVERPASS_PRIMARY_URL}, then {@code .overpass-url} in the repository root, then
 * {@code ~/.claude/.overpass-url}; the secondary ({@code OVERPASS_SECONDARY_URL},
 * {@code .overpass-secondary-url}, {@code ~/.claude/.overpass-secondary-url}) is used when the
 * primary fails (refused, timeout, 5xx). No public server is ever used by this class.
 *
 * <b>The URL is a secret.</b> It is never printed, logged or written. JOSM's logging is switched
 * off while a request to it is in flight (its HttpClient logs request URLs at INFO and connection
 * errors with their message), and every failure is reported by a status code or an exception
 * class name only, never by its message.
 */
final class ParityOverpass {
    static final String USER_AGENT = "josm-postpass-plugin-dev/0.1";

    /** One private endpoint: a label for reports and the API base (ending in {@code /}). */
    private static final class Endpoint {
        final String label;
        final String base;
        boolean dead;

        Endpoint(String label, String base) {
            this.label = label;
            this.base = base;
        }
    }

    /** What an ids-only query returned. */
    static final class Ids {
        final Set<String> keys;
        final String timestamp;

        Ids(Set<String> keys, String timestamp) {
            this.keys = keys;
            this.timestamp = timestamp;
        }
    }

    private final List<Endpoint> endpoints = new ArrayList<>();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final List<String> events = new ArrayList<>();
    private String lastLabel;

    ParityOverpass() {
        Path repo = Paths.get(System.getProperty("user.dir"));
        Path home = Paths.get(System.getProperty("user.home"), ".claude");
        String primary = first(System.getenv("OVERPASS_URL"), System.getenv("OVERPASS_PRIMARY_URL"),
                read(repo.resolve(".overpass-url")), read(home.resolve(".overpass-url")));
        String secondary = first(System.getenv("OVERPASS_SECONDARY_URL"),
                read(repo.resolve(".overpass-secondary-url")), read(home.resolve(".overpass-secondary-url")));
        if (primary != null) {
            endpoints.add(new Endpoint("private-primary", base(primary)));
        }
        if (secondary != null) {
            endpoints.add(new Endpoint("private-secondary", base(secondary)));
        }
        if (endpoints.isEmpty()) {
            throw new IllegalStateException("No private Overpass endpoint is configured");
        }
    }

    /** What happened to the endpoints (labels and status codes only). */
    List<String> events() {
        return events;
    }

    /** The label of the endpoint that answered last. */
    String lastLabel() {
        return lastLabel;
    }

    private static String first(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v.strip();
            }
        }
        return null;
    }

    private static String read(Path p) {
        try {
            return Files.isRegularFile(p) ? Files.readString(p, StandardCharsets.UTF_8).strip() : null;
        } catch (IOException e) {
            return null;
        }
    }

    /** The API base for OverpassDownloadReader: without a trailing {@code interpreter}, ending in {@code /}. */
    private static String base(String url) {
        String b = url.replaceFirst("/interpreter/*$", "/");
        return b.endsWith("/") ? b : b + "/";
    }

    /**
     * A health check with a tiny query: an endpoint that does not answer it is skipped for the
     * rest of the run (failover, not a retry loop).
     */
    void healthCheck() {
        for (Endpoint e : endpoints) {
            try {
                String body = post(e, "[out:json][timeout:10];node(1);out ids;", Duration.ofSeconds(20));
                if (!body.contains("osm3s")) {
                    e.dead = true;
                    events.add(e.label + ": health check answered without osm3s");
                } else {
                    events.add(e.label + ": health check ok");
                }
            } catch (IOException ex) {
                e.dead = true;
                events.add(e.label + ": health check failed (" + ex.getMessage() + ")");
            }
        }
    }

    /** POST one query; the message of a thrown IOException is a status code or a class name only. */
    private String post(Endpoint e, String ql, Duration timeout) throws IOException {
        HttpRequest request = HttpRequest.newBuilder(URI.create(e.base + "interpreter"))
                .timeout(timeout)
                .header("User-Agent", USER_AGENT)
                .header("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
                .POST(HttpRequest.BodyPublishers.ofString("data=" + URLEncoder.encode(ql, StandardCharsets.UTF_8)))
                .build();
        HttpResponse<String> response;
        try {
            response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted");
        } catch (IOException | RuntimeException ex) {
            throw new IOException(ex.getClass().getSimpleName());
        }
        if (response.statusCode() != 200) {
            throw new IOException("HTTP " + response.statusCode());
        }
        return response.body();
    }

    /** A request against the first live endpoint, failing over on any error. */
    private interface Call<T> {
        T run(Endpoint e) throws IOException;
    }

    private <T> T withFailover(String what, Call<T> call) throws IOException {
        IOException last = null;
        for (Endpoint e : endpoints) {
            if (e.dead) {
                continue;
            }
            try {
                T t = call.run(e);
                lastLabel = e.label;
                return t;
            } catch (IOException ex) {
                // ex's message is already a status code or a class name.
                events.add(e.label + ": " + what + " failed (" + ex.getMessage() + "), failing over");
                e.dead = true;
                last = ex;
            }
        }
        throw new IOException("every private Overpass endpoint failed for " + what
                + (last == null ? "" : " (last: " + last.getMessage() + ")"));
    }

    /**
     * The objects the query's statement matches, before any recursion: {@code out ids} of the
     * same statement and bbox as the wizard query, plus the data timestamp.
     */
    Ids matchedIds(String bboxSetting, String statement) throws IOException {
        return matchedIdsOf("[out:json][timeout:90][bbox:" + bboxSetting + "];\n(\n" + statement + "\n);\nout ids;");
    }

    /** Like {@link #matchedIds(String, String)}, without any bbox (a planet-wide statement). */
    Ids matchedIdsPlanetWide(String statement) throws IOException {
        return matchedIdsOf("[out:json][timeout:180];\n(\n" + statement + "\n);\nout ids;");
    }

    private Ids matchedIdsOf(String ql) throws IOException {
        String body = withFailover("ids query", e -> post(e, ql, Duration.ofSeconds(180)));
        try (JsonReader r = JsonSupport.JSON.createReader(new StringReader(body))) {
            JsonObject o = r.readObject();
            if (o.containsKey("remark")) {
                throw new IOException("Overpass answered with a remark");
            }
            String ts = o.getJsonObject("osm3s").getString("timestamp_osm_base", null);
            Set<String> keys = new LinkedHashSet<>();
            JsonArray elements = o.getJsonArray("elements");
            for (JsonValue v : elements) {
                JsonObject el = v.asJsonObject();
                keys.add(el.getString("type").substring(0, 1) + el.getJsonNumber("id").longValue());
            }
            return new Ids(keys, ts);
        } catch (RuntimeException ex) {
            throw new IOException("unreadable ids answer (" + ex.getClass().getSimpleName() + ")");
        }
    }

    /**
     * The dataset JOSM itself would load: {@link OverpassDownloadReader} with the wizard-style
     * query and the download bounds, as {@code OverpassDownloadSource} runs it.
     */
    DataSet dataset(Bounds bounds, String wizardQuery) throws IOException {
        return withFailover("dataset query", e -> {
            Level before = currentLevel();
            Logging.setLogLevel(Level.OFF); // HttpClient logs the request URL; connection errors log their message
            try {
                return new OverpassDownloadReader(bounds, e.base, wizardQuery).parseOsm(NullProgressMonitor.INSTANCE);
            } catch (OsmApiException ex) {
                throw new IOException("HTTP " + ex.getResponseCode());
            } catch (Exception ex) {
                throw new IOException(ex.getClass().getSimpleName());
            } finally {
                Logging.setLogLevel(before);
            }
        });
    }

    /**
     * The query as JOSM's Overpass download sends it: {@code {{geocodeArea:...}}} (and the other
     * extended placeholders) expanded by JOSM's own {@code OverpassDownloadReader} code, which asks
     * the Nominatim server set in JOSM's preferences. No Overpass request is made.
     *
     * @throws IOException when JOSM could not expand a placeholder (it then leaves a
     *         {@code // Failed to evaluate} comment in the query)
     */
    static String expandLikeJosm(String query) throws IOException {
        final class Expander extends OverpassDownloadReader {
            Expander() {
                super(new Bounds(0, 0, 1, 1), "https://example.invalid/api/", query);
            }

            String expanded() {
                String request = getRequestForBbox(0, 0, 1, 1);
                return org.openstreetmap.josm.tools.Utils.decodeUrl(request.substring(request.indexOf("?data=") + "?data=".length()));
            }
        }
        String expanded = new Expander().expanded();
        if (expanded.contains("// Failed to evaluate")) {
            throw new IOException("JOSM could not expand a placeholder (Nominatim)");
        }
        return expanded;
    }

    /** The objects an already expanded ids query ({@code out ids}) returns, plus the data timestamp. */
    Ids matchedIdsExpanded(String idsQuery) throws IOException {
        return matchedIdsOf(idsQuery);
    }

    private static Level currentLevel() {
        Level l = Logging.getLogger().getLevel();
        return l == null ? Logging.LEVEL_WARN : l;
    }
}
