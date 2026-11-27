// SPDX-License-Identifier: MIT
package org.openstreetmap.josm.plugins.postpass.task;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import javax.swing.SwingUtilities;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.openstreetmap.josm.data.osm.OsmPrimitiveType;
import org.openstreetmap.josm.data.osm.PrimitiveId;
import org.openstreetmap.josm.data.osm.SimplePrimitiveId;
import org.openstreetmap.josm.gui.progress.NullProgressMonitor;
import org.openstreetmap.josm.io.NameFinder;
import org.openstreetmap.josm.plugins.postpass.JosmTestSetup;
import org.openstreetmap.josm.plugins.postpass.geocode.AreaLookupException;
import org.openstreetmap.josm.plugins.postpass.geocode.Geocoder;
import org.openstreetmap.josm.plugins.postpass.geocode.NominatimGeocoder;
import org.openstreetmap.josm.plugins.postpass.io.FakeServer;
import org.openstreetmap.josm.plugins.postpass.io.PostpassClient;
import org.openstreetmap.josm.plugins.postpass.query.PostpassQuery;
import org.openstreetmap.josm.spi.preferences.Config;

/**
 * A download with {@code {{geocodeArea:...}}} (PLAN.md D18), headless: the geocoder is a fake,
 * Postpass a {@link FakeServer}. Each test uses its own place names, because the lookups are
 * remembered for the JOSM session.
 */
class AreaQueryTaskTest {
    @RegisterExtension
    static JosmTestSetup josm = new JosmTestSetup();

    private final List<String> events = new CopyOnWriteArrayList<>();

    /** Answers {@code name -> id}, records the call and whether it ran on the EDT. */
    private Geocoder geocoder(Map<String, PrimitiveId> answers) {
        return new Geocoder() {
            @Override
            public Hit geocode(String name) throws IOException {
                events.add("geocode " + name + (SwingUtilities.isEventDispatchThread() ? " ON THE EDT" : ""));
                PrimitiveId id = answers.get(name);
                if (id == null) {
                    throw new AreaLookupException("Nominatim found nothing for \"" + name + "\".");
                }
                return new Hit(id, name);
            }

            @Override
            public void cancel() {
                events.add("geocoder cancelled");
            }
        };
    }

    private static String sql(FakeServer.Request r) {
        return URLDecoder.decode(r.body().split("&")[0].substring(5), StandardCharsets.UTF_8);
    }

    /** Box query: the polygon's box; anything else: the given ids answer. */
    private FakeServer server(long areaId, char areaType, String answer) throws IOException {
        return new FakeServer(r -> {
            String s = sql(r);
            if (s.startsWith("SELECT osm_type, osm_id, ST_XMin(geom)")) {
                events.add("postpass box");
                return s.contains("osm_id IN (" + areaId + ")")
                        ? FakeServer.json("{\"result\":[{\"osm_type\":\"" + areaType + "\",\"osm_id\":" + areaId
                                + ",\"w\":8.27,\"s\":48.94,\"e\":8.54,\"n\":49.09}]}")
                        : FakeServer.json("{\"result\":[]}");
            }
            events.add("postpass query");
            return FakeServer.json(answer);
        });
    }

    private static PostpassQueryTask task(String oql, FakeServer server, Supplier<Geocoder> geocoders) {
        Supplier<PostpassQueryTask.Runner> runners = () -> PostpassQueryTask.clientRunner(new PostpassClient(server.url("/api/"), 30));
        return new PostpassQueryTask(new PostpassQuery(oql, null, false, false, false, false, false, null), NullProgressMonitor.INSTANCE,
                runners, runners, PostpassQueryTask.DECLINE, geocoders);
    }

    private static final String ONE_NODE = "{\"result\":[{\"osm_type\":\"N\",\"osm_id\":42}]}";

    @Test
    void areasAreLookedUpOnTheWorkerBeforeTheQuery() throws IOException {
        String q = "[out:json][timeout:180];\n{{geocodeArea:Task Town A}}->.searchArea;\n(\nnwr[\"amenity\"=library](area.searchArea);\n);\n"
                + "out body;\n>;\nout skel qt;";
        try (FakeServer server = server(9000001, 'R', ONE_NODE)) {
            PostpassQueryTask t = task(q, server, () -> geocoder(Map.of("Task Town A", new SimplePrimitiveId(9000001, OsmPrimitiveType.RELATION))));
            t.realRun(); // the test thread stands in for the worker; it is not the EDT
            assertNull(t.getError(), () -> String.valueOf(t.getError()));
            assertEquals(List.of("geocode Task Town A", "postpass box", "postpass query"), events);
            assertEquals(1, t.getResult().getIds().size());
            String sent = sql(server.requests.get(1));
            assertTrue(sent.startsWith("SELECT DISTINCT osm_type, osm_id FROM (\n-- nwr[\"amenity\"=\"library\"](area.searchArea)\n"
                    + "-- area 1: Task Town A = relation 9000001\nWITH pp_a1 AS MATERIALIZED (SELECT geom FROM postpass_polygon WHERE "
                    + "osm_type = 'R' AND osm_id = 9000001)"), sent);
            assertTrue(sent.contains("p.geom && ST_SetSRID(ST_MakeBox2D(ST_MakePoint(8.2699000,48.9399000),ST_MakePoint(8.5401000,49.0901000)),4326)"),
                    sent);
            assertFalse(sent.contains("osm_id = ?") || sent.contains("?bbox"), "no unresolved marker is ever sent: " + sent);
        }
    }

    @Test
    void theSessionCacheSavesNominatimButTheBoxIsFetchedOnEveryDownload() throws IOException {
        String q = "{{geocodeArea:Task Town B}}->.a; node[shop](area.a); out;";
        Map<String, PrimitiveId> ids = Map.of("Task Town B", new SimplePrimitiveId(9000002, OsmPrimitiveType.WAY));
        try (FakeServer server = server(9000002, 'W', ONE_NODE)) {
            task(q, server, () -> geocoder(ids)).realRun();
            task(q, server, () -> geocoder(ids)).realRun();
            assertEquals(List.of("geocode Task Town B", "postpass box", "postpass query", "postpass box", "postpass query"), events);
        }
    }

    /** Box query: the polygon's current box from {@code box} ({w,s,e,n}), or no row when it is null; anything else: one node. */
    private FakeServer changingServer(long areaId, AtomicReference<double[]> box) throws IOException {
        return new FakeServer(r -> {
            String s = sql(r);
            if (s.startsWith("SELECT osm_type, osm_id, ST_XMin(geom)")) {
                events.add("postpass box");
                double[] b = box.get();
                return FakeServer.json(b == null ? "{\"result\":[]}" : "{\"result\":[{\"osm_type\":\"R\",\"osm_id\":" + areaId
                        + ",\"w\":" + b[0] + ",\"s\":" + b[1] + ",\"e\":" + b[2] + ",\"n\":" + b[3] + "}]}");
            }
            events.add("postpass query");
            return FakeServer.json(ONE_NODE);
        });
    }

    /** Review finding 1: the box in the SQL is the polygon's box at this download, not the one of an earlier download. */
    @Test
    void aGrownPolygonIsSearchedWithItsNewBox() throws IOException {
        String q = "{{geocodeArea:Task Town C}}->.a; node[shop](area.a); out;";
        Map<String, PrimitiveId> ids = Map.of("Task Town C", new SimplePrimitiveId(9000004, OsmPrimitiveType.RELATION));
        AtomicReference<double[]> box = new AtomicReference<>(new double[] {8.27, 48.94, 8.54, 49.09});
        try (FakeServer server = changingServer(9000004, box)) {
            task(q, server, () -> geocoder(ids)).realRun();
            box.set(new double[] {8.0, 48.5, 9.0, 49.5});
            PostpassQueryTask t = task(q, server, () -> geocoder(ids));
            t.realRun();
            assertNull(t.getError());
            assertEquals(List.of("geocode Task Town C", "postpass box", "postpass query", "postpass box", "postpass query"), events);
            String first = sql(server.requests.get(1));
            String second = sql(server.requests.get(3));
            assertTrue(first.contains("ST_MakePoint(8.2699000,48.9399000),ST_MakePoint(8.5401000,49.0901000)"), first);
            assertTrue(second.contains("ST_MakePoint(7.9999000,48.4999000),ST_MakePoint(9.0001000,49.5001000)"), second);
            assertFalse(second.contains("8.2699000"), second);
        }
    }

    /** Review finding 1: an area deleted since the last download is an area error, not "Postpass returned no objects". */
    @Test
    void anAreaGoneSinceTheLastDownloadIsAnError() throws IOException {
        String q = "{{geocodeArea:Task Town D}}->.a; node[shop](area.a); out;";
        Map<String, PrimitiveId> ids = Map.of("Task Town D", new SimplePrimitiveId(9000005, OsmPrimitiveType.RELATION));
        AtomicReference<double[]> box = new AtomicReference<>(new double[] {8.27, 48.94, 8.54, 49.09});
        try (FakeServer server = changingServer(9000005, box)) {
            task(q, server, () -> geocoder(ids)).realRun();
            box.set(null);
            PostpassQueryTask t = task(q, server, () -> geocoder(ids));
            t.realRun();
            AreaLookupException e = assertInstanceOf(AreaLookupException.class, t.getError());
            assertEquals("Area lookup failed", PostpassQueryTask.errorTitle(e));
            assertTrue(e.getMessage().startsWith("Nominatim found relation 9000005 (Task Town D) for \"Task Town D\", but Postpass has no "
                    + "area"), e.getMessage());
            assertNull(t.getResult());
            assertEquals(List.of("geocode Task Town D", "postpass box", "postpass query", "postpass box"), events,
                    "the query is not sent with the area missing");
        }
    }

    /** Review finding 3: a nominatim-url that is not a URL is an area error with a plain message, and nothing is sent. */
    @Test
    void aMalformedNominatimSettingIsAnAreaError() throws IOException {
        Config.getPref().put(NameFinder.NOMINATIM_URL_PROP.getKey(), "nominatim.example/search?q=");
        try (FakeServer server = server(1, 'R', ONE_NODE)) {
            PostpassQueryTask t = task("{{geocodeArea:Task Town E}}->.a; node[shop](area.a);", server, NominatimGeocoder::new);
            t.realRun();
            AreaLookupException e = assertInstanceOf(AreaLookupException.class, t.getError());
            assertEquals("Area lookup failed", PostpassQueryTask.errorTitle(e));
            assertEquals("<html>The Nominatim server set in the advanced preferences (nominatim-url) is not a valid URL: "
                    + "nominatim.example/search?q=</html>", PostpassQueryTask.errorMessage(e));
            assertTrue(server.requests.isEmpty());
        } finally {
            Config.getPref().put(NameFinder.NOMINATIM_URL_PROP.getKey(), null);
        }
    }

    @Test
    void nothingFoundIsShownAndNothingIsSent() throws IOException {
        try (FakeServer server = server(1, 'R', ONE_NODE)) {
            PostpassQueryTask t = task("{{geocodeArea:Task Nowhere}}->.a; node[shop](area.a);", server, () -> geocoder(Map.of()));
            t.realRun();
            AreaLookupException e = assertInstanceOf(AreaLookupException.class, t.getError());
            assertEquals("Area lookup failed", PostpassQueryTask.errorTitle(e));
            assertEquals("<html>Nominatim found nothing for \"Task Nowhere\".</html>", PostpassQueryTask.errorMessage(e));
            assertTrue(server.requests.isEmpty(), "no Postpass request");
            assertNull(t.getResult());
        }
    }

    @Test
    void noPolygonInPostpassIsAnErrorNotAnEmptyResult() throws IOException {
        try (FakeServer server = server(1, 'R', ONE_NODE)) {
            PostpassQueryTask t = task("{{geocodeArea:Task Street}}->.a; node[shop](area.a);", server,
                    () -> geocoder(Map.of("Task Street", new SimplePrimitiveId(9000003, OsmPrimitiveType.WAY))));
            t.realRun();
            AreaLookupException e = assertInstanceOf(AreaLookupException.class, t.getError());
            assertTrue(e.getMessage().startsWith("Nominatim found way 9000003 (Task Street) for \"Task Street\", but Postpass has no area"),
                    e.getMessage());
            assertEquals(List.of("geocode Task Street", "postpass box"), events, "the query itself is not sent");
        }
    }

    @Test
    void cancelDuringTheLookupSendsNothing() throws Exception {
        CountDownLatch inLookup = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Geocoder slow = new Geocoder() {
            @Override
            public Hit geocode(String name) throws IOException {
                inLookup.countDown();
                try {
                    release.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                throw new IOException("Cancelled");
            }

            @Override
            public void cancel() {
                events.add("geocoder cancelled");
                release.countDown();
            }
        };
        try (FakeServer server = server(1, 'R', ONE_NODE)) {
            PostpassQueryTask t = task("{{geocodeArea:Task Slow}}->.a; node[shop](area.a);", server, () -> slow);
            CompletableFuture<Void> running = CompletableFuture.runAsync(t::realRun);
            assertTrue(inLookup.await(10, TimeUnit.SECONDS));
            t.cancel();
            running.get(10, TimeUnit.SECONDS);
            assertEquals(List.of("geocoder cancelled"), events, "Cancel reaches the geocoder");
            assertTrue(t.isCancelled());
            assertNull(t.getError(), "a cancel is not an error");
            assertNull(t.getResult());
            assertTrue(server.requests.isEmpty());
        } finally {
            release.countDown();
        }
    }

    @Test
    void queriesWithoutAreasNeverAskTheGeocoder() throws IOException {
        try (FakeServer server = server(1, 'R', ONE_NODE)) {
            PostpassQueryTask t = task("node[shop](49,8,49.1,8.1); out;", server, () -> {
                throw new AssertionError("no geocoder");
            });
            t.realRun();
            assertNull(t.getError());
            assertEquals(List.of("postpass query"), events);
        }
    }
}
