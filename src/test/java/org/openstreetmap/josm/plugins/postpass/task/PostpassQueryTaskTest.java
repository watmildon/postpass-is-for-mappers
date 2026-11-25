// SPDX-License-Identifier: MIT
package org.openstreetmap.josm.plugins.postpass.task;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.logging.Handler;
import java.util.logging.LogRecord;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.openstreetmap.josm.data.Bounds;
import org.openstreetmap.josm.data.osm.OsmPrimitiveType;
import org.openstreetmap.josm.gui.progress.NullProgressMonitor;
import org.openstreetmap.josm.plugins.postpass.JosmTestSetup;
import org.openstreetmap.josm.plugins.postpass.io.FakeServer;
import org.openstreetmap.josm.plugins.postpass.io.IdResultReader;
import org.openstreetmap.josm.plugins.postpass.io.PostpassClient;
import org.openstreetmap.josm.plugins.postpass.io.PostpassException;
import org.openstreetmap.josm.plugins.postpass.query.PostpassQuery;
import org.openstreetmap.josm.plugins.postpass.query.QueryText;
import org.openstreetmap.josm.tools.Logging;

/**
 * The query task's background part, headless: {@code realRun} against a local fake server or a
 * stand-in runner. {@code finish()} shows dialogs and is checked by hand (development/README.md).
 */
class PostpassQueryTaskTest {
    @RegisterExtension
    static JosmTestSetup josm = new JosmTestSetup();

    private static final Bounds MARKT = new Bounds(49.0085, 8.403, 49.01, 8.4055, false);

    private static String fixture(String name) throws IOException {
        try (InputStream in = JosmTestSetup.resource("postpass/live/" + name)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static PostpassQuery query(String sql, Bounds bounds) {
        return new PostpassQuery(sql, bounds, false, false, false, false, null);
    }

    private static PostpassQueryTask task(PostpassQuery q, PostpassQueryTask.Runner runner) {
        return new PostpassQueryTask(q, NullProgressMonitor.INSTANCE, runner);
    }

    private static PostpassQueryTask task(PostpassQuery q, FakeServer server) {
        return task(q, PostpassQueryTask.clientRunner(new PostpassClient(server.url("/api/"), 30)));
    }

    @Test
    void sendsWrappedQueryAndReadsIds() throws IOException {
        String answer = fixture("05-trailing-comment.json");
        try (FakeServer server = new FakeServer(r -> FakeServer.json(answer))) {
            PostpassQueryTask t = task(query(
                    "SELECT osm_type, osm_id FROM postpass_polygon WHERE tags ? 'building' AND geom && {{bbox}} -- buildings only;", MARKT), server);
            t.realRun();
            assertNull(t.getError());
            IdResultReader.Result r = t.getResult();
            assertEquals(21, r.getIds().size());
            assertEquals(3, r.countsByType().get(OsmPrimitiveType.RELATION));
            String data = URLDecoder.decode(server.requests.get(0).body().split("&")[0].substring(5), StandardCharsets.UTF_8);
            // The semicolon sits inside the trailing comment, so it stays; the rest is the recorded S1 request.
            assertEquals(fixture("05-trailing-comment.sql").replace("-- buildings only", "-- buildings only;")
                    .replace("LIMIT 21", "LIMIT 10001"), data);
        }
    }

    @Test
    void rejectedQueryIsCarriedToFinish() throws IOException {
        String answer = fixture("06-no-osm-type.txt");
        try (FakeServer server = new FakeServer(r -> new Object[] {400, "text/plain; charset=utf-8", answer})) {
            PostpassQueryTask t = task(query("SELECT osm_id FROM postpass_point", null), server);
            t.realRun();
            assertNull(t.getResult());
            PostpassException e = assertInstanceOf(PostpassException.class, t.getError());
            assertTrue(e.isMissingIdColumns());
            String html = PostpassQueryTask.errorMessage(e);
            assertTrue(html.contains("<pre>pq: column ") && html.contains("osm_type") && html.contains(" does not exist</pre>"), html);
            assertTrue(html.contains("The query must return osm_type and osm_id."), html);
            assertEquals("Postpass rejected the query", PostpassQueryTask.errorTitle(e));
        }
    }

    @Test
    void runtimeExceptionsAreCarriedNotThrown() {
        PostpassQueryTask t = task(query("SELECT 1", null), new PostpassQueryTask.Runner() {
            @Override
            public String run(String sql) {
                throw new IllegalStateException("boom");
            }

            @Override
            public void cancel() {
            }
        });
        t.realRun();
        assertInstanceOf(IllegalStateException.class, t.getError());
        assertTrue(PostpassQueryTask.errorMessage(t.getError()).contains("boom"));
        assertEquals("Postpass query failed", PostpassQueryTask.errorTitle(t.getError()));
    }

    @Test
    void preparationErrorsAreCarried() {
        PostpassQueryTask t = task(query(QueryText.DEFAULT_QUERY, null), new PostpassQueryTask.Runner() {
            @Override
            public String run(String sql) {
                throw new AssertionError("nothing may be sent");
            }

            @Override
            public void cancel() {
            }
        });
        t.realRun();
        assertEquals("Select a download area first.", t.getError().getMessage());
        assertEquals("<html>Select a download area first.</html>", PostpassQueryTask.errorMessage(t.getError()));
    }

    @Test
    void networkFailureIsCarried() throws IOException {
        int port;
        try (java.net.ServerSocket s = new java.net.ServerSocket(0)) {
            port = s.getLocalPort();
        }
        PostpassQueryTask t = task(query("SELECT 1", null),
                PostpassQueryTask.clientRunner(new PostpassClient("http://127.0.0.1:" + port + "/api/", 30)));
        t.realRun();
        assertEquals("could not connect to the server", t.getError().getMessage());
    }

    @Test
    void cancelDuringQueryLeavesNoErrorAndNoResult() throws Exception {
        CountDownLatch arrived = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (FakeServer server = new FakeServer(r -> {
            arrived.countDown();
            release.await(60, TimeUnit.SECONDS);
            return FakeServer.json(fixture("01-default.json"));
        })) {
            PostpassQueryTask t = task(query("SELECT osm_type, osm_id FROM postpass_point", null), server);
            CompletableFuture<Void> running = CompletableFuture.runAsync(t::realRun);
            assertTrue(arrived.await(10, TimeUnit.SECONDS));
            t.cancel();
            running.get(5, TimeUnit.SECONDS);
            assertTrue(t.isCancelled());
            assertNull(t.getError());
            assertNull(t.getResult());
        } finally {
            release.countDown();
        }
    }

    @Test
    void cancelAfterAnswerArrivedDiscardsIt() throws IOException {
        String answer = fixture("01-default.json");
        PostpassQueryTask[] holder = new PostpassQueryTask[1];
        holder[0] = task(query("SELECT osm_type, osm_id FROM postpass_point", null), new PostpassQueryTask.Runner() {
            @Override
            public String run(String sql) {
                holder[0].cancel(); // the user cancels just as the answer comes in
                return answer;
            }

            @Override
            public void cancel() {
                // the client is done; this cancel cannot reach it
            }
        });
        holder[0].realRun();
        assertTrue(holder[0].isCancelled());
        assertNull(holder[0].getResult(), "the ids are not handed to the fetch");
        assertNull(holder[0].getError());
    }

    @Test
    void ignoredServerIsLoggedOncePerTask() throws IOException {
        List<LogRecord> records = new CopyOnWriteArrayList<>();
        Handler h = new Handler() {
            @Override
            public void publish(LogRecord r) {
                if (String.valueOf(r.getMessage()).contains("names a server")) {
                    records.add(r);
                }
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        Logging.getLogger().addHandler(h);
        try (FakeServer server = new FakeServer(r -> FakeServer.json(fixture("07-empty.json")))) {
            PostpassQueryTask t = task(query("{{data:sql,server=https://postpass.geofabrik.de/api/}}\n"
                    + "SELECT osm_type, osm_id FROM postpass_point WHERE geom && {{bbox}}", MARKT), server);
            t.realRun();
            assertEquals(1, records.size());
            assertEquals(0, t.getResult().getIds().size());
            assertFalse(server.requests.get(0).body().contains("data%3Asql"), "the header is not sent");
        } finally {
            Logging.getLogger().removeHandler(h);
        }
    }

    @Test
    void textsForTheDialogs() throws IOException {
        IdResultReader.Result r = IdResultReader.read(fixture("05-trailing-comment.json"));
        String confirm = RefetchLauncher.confirmText(r);
        assertTrue(confirm.contains("21 objects (18 ways, 3 relations)"), confirm);
        assertTrue(confirm.contains("2026-11-25T22:29:38Z"), confirm);
        String refuse = RefetchLauncher.refuseText(10_000); // the number is formatted for the locale
        assertTrue(refuse.startsWith("Postpass found more than 10") && refuse.endsWith(" objects. Add a LIMIT or narrow the area."), refuse);
        assertEquals("1 row was skipped (no usable id)", RefetchLauncher.skippedText(1));
        assertEquals("3 rows were skipped (no usable id)", RefetchLauncher.skippedText(3));
        assertEquals("Postpass: Objects with a fixme tag in the selected area",
                RefetchLauncher.layerName(query(QueryText.DEFAULT_QUERY, MARKT)));
    }
}
