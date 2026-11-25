// SPDX-License-Identifier: MIT
package org.openstreetmap.josm.plugins.postpass.io;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.net.ServerSocket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.openstreetmap.josm.plugins.postpass.JosmTestSetup;
import org.openstreetmap.josm.plugins.postpass.gui.PostpassPreferences;
import org.openstreetmap.josm.spi.preferences.Config;

/** The Postpass client against a local fake server: request format, error mapping and cancel. */
class PostpassClientTest {
    @RegisterExtension
    static JosmTestSetup josm = new JosmTestSetup();

    private static String fixture(String name) throws IOException {
        try (InputStream in = JosmTestSetup.resource("postpass/live/" + name)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /** The form fields of a request body, decoded. */
    private static Map<String, String> form(String body) {
        Map<String, String> fields = new LinkedHashMap<>();
        for (String pair : body.split("&")) {
            int eq = pair.indexOf('=');
            fields.put(URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8),
                    URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
        }
        return fields;
    }

    private static PostpassClient client(FakeServer server, String path) {
        return new PostpassClient(server.url(path), 30);
    }

    @Test
    void postsFormToInterpreterWithHeaders() throws IOException {
        String answer = fixture("01-default.json");
        try (FakeServer server = new FakeServer(r -> FakeServer.json(answer))) {
            String body = client(server, "/api/").interpreter("SELECT 1");
            assertEquals(answer, body);
            assertEquals(1, server.requests.size());
            FakeServer.Request r = server.requests.get(0);
            assertEquals("POST", r.method());
            assertEquals("/api/interpreter", r.pathAndQuery());
            assertEquals("application/x-www-form-urlencoded; charset=UTF-8", r.header("Content-Type"));
            assertEquals("application/json", r.header("Accept"));
            String ua = r.header("User-Agent");
            assertTrue(ua.contains("postpass-is-for-mappers/"), ua);
            assertTrue(ua.startsWith("JOSM/"), "JOSM's own agent string comes first: " + ua);
        }
    }

    @Test
    void bodyDecodesToExactlyTheSql() throws IOException {
        String sql = "-- Café & \"Bäckerei\" 100% +1\nSELECT osm_type, osm_id FROM postpass_point\r\n"
                + "WHERE tags->>'name' = 'a&b=c+d%20e' AND tags ? 'shop' -- ✓ 東京\n";
        try (FakeServer server = new FakeServer(r -> FakeServer.json(fixture("07-empty.json")))) {
            client(server, "/api/").interpreter(sql);
            String body = server.requests.get(0).body();
            assertTrue(body.startsWith("data="), body);
            assertTrue(body.endsWith("&options%5Bgeojson%5D=false"), body);
            Map<String, String> fields = form(body);
            assertEquals(sql, fields.get("data"));
            assertEquals("false", fields.get("options[geojson]"));
            assertEquals(2, fields.size(), fields.toString());
        }
    }

    @Test
    void sqlErrorIsDeduplicated() throws IOException {
        String duplicated = fixture("08-runtime-error.txt");
        try (FakeServer server = new FakeServer(r -> new Object[] {400, "text/plain; charset=utf-8", duplicated})) {
            PostpassException e = assertThrows(PostpassException.class, () -> client(server, "/api/").interpreter("SELECT 1"));
            assertEquals(400, e.getStatus());
            assertTrue(e.isQueryRejected());
            assertFalse(e.isHtml());
            assertEquals("pq: invalid input syntax for type integer: \"atm\"", e.getServerText());
            assertEquals("Postpass rejected the query: pq: invalid input syntax for type integer: \"atm\"", e.getMessage());
            assertFalse(e.isMissingIdColumns());
            assertNull(e.hint());
        }
    }

    @Test
    void missingIdColumnGetsHint() throws IOException {
        String answer = fixture("06-no-osm-type.txt");
        try (FakeServer server = new FakeServer(r -> new Object[] {400, "text/plain; charset=utf-8", answer})) {
            PostpassException e = assertThrows(PostpassException.class, () -> client(server, "/api/").interpreter("SELECT 1"));
            assertEquals("pq: column \"osm_type\" does not exist", e.getServerText());
            assertTrue(e.isMissingIdColumns());
            assertEquals("The query must return osm_type and osm_id.", e.hint());
        }
    }

    @Test
    void gatewayErrorPagesGiveStatusAndTitle() throws IOException {
        String page503 = "<!DOCTYPE HTML PUBLIC \"-//IETF//DTD HTML 2.0//EN\">\n<html><head>\n<title>503 Service Unavailable</title>\n"
                + "</head><body>\n<h1>Service Unavailable</h1>\n<p>No server is available to handle this request.</p>\n</body></html>\n";
        String page504 = "<html><head><title>504 Gateway\n  Time-out</title></head><body><center><h1>504 Gateway Time-out</h1></center></body></html>";
        try (FakeServer server = new FakeServer(r -> r.pathAndQuery().startsWith("/a/")
                ? new Object[] {503, "text/html; charset=iso-8859-1", page503}
                : new Object[] {504, "text/html", page504})) {
            PostpassException e503 = assertThrows(PostpassException.class, () -> client(server, "/a/").interpreter("SELECT 1"));
            assertEquals(503, e503.getStatus());
            assertTrue(e503.isHtml());
            assertFalse(e503.isQueryRejected());
            assertEquals("Postpass is unavailable or timed out (HTTP 503): 503 Service Unavailable", e503.getMessage());
            PostpassException e504 = assertThrows(PostpassException.class, () -> client(server, "/b/").interpreter("SELECT 1"));
            assertEquals(504, e504.getStatus());
            assertEquals("Postpass is unavailable or timed out (HTTP 504): 504 Gateway Time-out", e504.getMessage());
        }
    }

    @Test
    void htmlWithStatus200IsNotJson() throws IOException {
        String page = "<html><head><title>Maintenance</title></head><body>Back soon</body></html>";
        try (FakeServer server = new FakeServer(r -> new Object[] {200, "text/html", page})) {
            PostpassException e = assertThrows(PostpassException.class, () -> client(server, "/api/").interpreter("SELECT 1"));
            assertEquals(200, e.getStatus());
            assertEquals("Postpass sent an answer that is not JSON: Maintenance", e.getMessage());
        }
    }

    @Test
    void followsPermanentRedirectWithSameBody() throws IOException {
        String answer = fixture("05-trailing-comment.json");
        try (FakeServer server = new FakeServer(r -> "/api/0.2/interpreter".equals(r.pathAndQuery())
                ? FakeServer.redirect(308, server(r).replace("/api/0.2/interpreter", "/api/interpreter"))
                : "/api/interpreter".equals(r.pathAndQuery()) ? FakeServer.json(answer) : null)) {
            String sql = fixture("05-trailing-comment.sql");
            assertEquals(answer, client(server, "/api/0.2/").interpreter(sql));
            assertEquals(2, server.requests.size(), server.requests.toString());
            FakeServer.Request first = server.requests.get(0);
            FakeServer.Request second = server.requests.get(1);
            assertEquals("/api/0.2/interpreter", first.pathAndQuery());
            assertEquals("/api/interpreter", second.pathAndQuery());
            assertEquals("POST", second.method());
            assertEquals(first.body(), second.body());
            assertEquals(sql, form(second.body()).get("data"));
            assertEquals(first.header("User-Agent"), second.header("User-Agent"));
        }
    }

    /** The absolute URL a request was made to, rebuilt from its Host header. */
    private static String server(FakeServer.Request r) {
        return "http://" + r.header("Host") + r.pathAndQuery();
    }

    @Test
    void cancelStopsBlockedRequestPromptly() throws Exception {
        CountDownLatch arrived = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (FakeServer server = new FakeServer(r -> {
            arrived.countDown();
            release.await(60, TimeUnit.SECONDS);
            return FakeServer.json(fixture("01-default.json"));
        })) {
            PostpassClient client = client(server, "/api/");
            CompletableFuture<String> running = CompletableFuture.supplyAsync(() -> {
                try {
                    return client.interpreter("SELECT pg_sleep(3600)");
                } catch (IOException e) {
                    throw new java.util.concurrent.CompletionException(e);
                }
            });
            assertTrue(arrived.await(10, TimeUnit.SECONDS), "the request reached the server");
            long start = System.nanoTime();
            client.cancel();
            ExecutionException e = assertThrows(ExecutionException.class, () -> running.get(5, TimeUnit.SECONDS));
            long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertInstanceOf(PostpassClient.CancelledException.class, e.getCause(), String.valueOf(e.getCause()));
            assertTrue(client.isCancelled());
            assertTrue(millis < 3000, "cancel took " + millis + " ms");
        } finally {
            release.countDown();
        }
    }

    @Test
    void cancelBeforeStartSendsNothing() throws IOException {
        try (FakeServer server = new FakeServer(r -> FakeServer.json("{}"))) {
            PostpassClient client = client(server, "/api/");
            client.cancel();
            assertThrows(PostpassClient.CancelledException.class, () -> client.interpreter("SELECT 1"));
            assertEquals(0, server.requests.size());
        }
    }

    @Test
    void connectionRefusedIsDescribed() throws IOException {
        int port;
        try (ServerSocket s = new ServerSocket(0)) {
            port = s.getLocalPort();
        }
        PostpassClient client = new PostpassClient("http://127.0.0.1:" + port + "/api/", 30);
        IOException e = assertThrows(IOException.class, () -> client.interpreter("SELECT 1"));
        assertFalse(e instanceof PostpassException);
        assertEquals("could not connect to the server", e.getMessage());
        assertInstanceOf(java.net.ConnectException.class, e.getCause());
    }

    @Test
    void invalidServerAddressIsRejected() {
        for (String bad : new String[] {"ftp://postpass.example/api/", "not a url", "https:///api/"}) {
            IOException e = assertThrows(IOException.class, () -> new PostpassClient(bad, 30).interpreter("SELECT 1"), bad);
            assertTrue(e.getMessage().contains("is not a valid web address"), e.getMessage());
        }
    }

    @Test
    void interpreterUrlFromBase() {
        assertEquals("https://postpass.geofabrik.de/api/interpreter", PostpassClient.interpreterUrl("https://postpass.geofabrik.de/api/"));
        assertEquals("https://postpass.geofabrik.de/api/interpreter", PostpassClient.interpreterUrl("https://postpass.geofabrik.de/api"));
        assertEquals("https://postpass.geofabrik.de/api/interpreter", PostpassClient.interpreterUrl(" https://postpass.geofabrik.de/api/interpreter "));
        assertEquals("https://postpass.geofabrik.de/api/0.2/interpreter", PostpassClient.interpreterUrl("https://postpass.geofabrik.de/api/0.2/interpreter/"));
        assertEquals("https://postpass.geofabrik.de/api/interpreter", PostpassClient.interpreterUrl(""));
        assertEquals("https://postpass.geofabrik.de/api/interpreter", PostpassClient.interpreterUrl(null));
    }

    @Test
    void clientFromPreferences() throws IOException {
        try (FakeServer server = new FakeServer(r -> FakeServer.json(fixture("07-empty.json")))) {
            Config.getPref().put(PostpassPreferences.PREF_SERVER_URL, server.url("/custom/interpreter"));
            PostpassClient.fromPreferences().interpreter("SELECT 1");
            assertEquals("/custom/interpreter", server.requests.get(0).pathAndQuery());
        } finally {
            Config.getPref().put(PostpassPreferences.PREF_SERVER_URL, null);
        }
    }

    @Test
    void otherPlainTextErrorsKeepTheirStatus() throws IOException {
        try (FakeServer server = new FakeServer(r -> new Object[] {500, "text/plain; charset=utf-8",
            "pq: remaining connection slots are reserved for roles with the SUPERUSER attribute\n"})) {
            PostpassException e = assertThrows(PostpassException.class, () -> client(server, "/api/").interpreter("SELECT 1"));
            assertEquals(500, e.getStatus());
            assertFalse(e.isQueryRejected());
            assertEquals("Postpass error (HTTP 500): pq: remaining connection slots are reserved for roles with the SUPERUSER attribute",
                    e.getMessage());
        }
    }
}
