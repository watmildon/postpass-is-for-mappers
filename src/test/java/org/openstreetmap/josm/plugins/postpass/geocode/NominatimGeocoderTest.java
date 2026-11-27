// SPDX-License-Identifier: MIT
package org.openstreetmap.josm.plugins.postpass.geocode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.openstreetmap.josm.data.osm.OsmPrimitiveType;
import org.openstreetmap.josm.data.osm.SimplePrimitiveId;
import org.openstreetmap.josm.io.NameFinder;
import org.openstreetmap.josm.plugins.postpass.JosmTestSetup;
import org.openstreetmap.josm.plugins.postpass.io.FakeServer;
import org.openstreetmap.josm.spi.preferences.Config;

/**
 * The Nominatim lookup through JOSM's {@link NameFinder}, against a local stand-in set as JOSM's
 * {@code nominatim-url} preference, so no test reaches the real Nominatim.
 */
class NominatimGeocoderTest {
    @RegisterExtension
    static JosmTestSetup josm = new JosmTestSetup();

    /** An answer shaped like Nominatim's {@code format=xml} search (attributes as recorded on 2026-11-26). */
    static String places(String... places) {
        return "<?xml version=\"1.0\" encoding=\"UTF-8\" ?>\n<searchresults timestamp=\"Thu, 26 Nov 2026 07:22:38 +00:00\" "
                + "attribution=\"Data © OpenStreetMap contributors, ODbL 1.0. http://osm.org/copyright\" querystring=\"x\">"
                + String.join("", places) + "</searchresults>";
    }

    static String place(String type, long id, String name) {
        return "<place place_id=\"" + (id + 7) + "\" osm_type=\"" + type + "\" osm_id=\"" + id + "\" lat=\"39.4\" lon=\"-111.7\" "
                + "boundingbox=\"36.9978085,42.0019504,-114.0528506,-109.0415767\" place_rank=\"8\" display_name=\"" + name
                + "\" class=\"boundary\" type=\"administrative\" importance=\"0.8\"/>";
    }

    private static Object[] xml(String body) {
        return new Object[] {200, "text/xml; charset=UTF-8", body};
    }

    private static NominatimGeocoder geocoder(FakeServer server) {
        Config.getPref().put(NameFinder.NOMINATIM_URL_PROP.getKey(), server.url("/search?format=xml&q="));
        return new NominatimGeocoder(0);
    }

    @AfterEach
    void resetUrl() {
        Config.getPref().put(NameFinder.NOMINATIM_URL_PROP.getKey(), null);
    }

    @Test
    void sendsTheNameAsJosmDoesAndTakesTheFirstNonNode() throws IOException {
        try (FakeServer server = new FakeServer(r -> xml(places(place("node", 5, "Utah (place node)"),
                place("relation", 161993, "Utah, United States"), place("relation", 1744370, "Utah County"))))) {
            Geocoder.Hit hit = geocoder(server).geocode("\"Utah ,United States\"");
            assertEquals(new SimplePrimitiveId(161993, OsmPrimitiveType.RELATION), hit.id());
            assertEquals("Utah, United States", hit.displayName());
            FakeServer.Request r = server.requests.get(0);
            assertEquals("GET", r.method());
            assertTrue(r.pathAndQuery().startsWith("/search?format=xml&q="), r.pathAndQuery());
            assertEquals("\"Utah ,United States\"", URLDecoder.decode(r.pathAndQuery().substring("/search?format=xml&q=".length()),
                    StandardCharsets.UTF_8), "quotes, the space and the comma go to Nominatim as written, as from JOSM");
            assertEquals(NameFinder.buildNominatimURL("\"Utah ,United States\"").getFile(), r.pathAndQuery(), "JOSM's own URL");
            assertEquals("application/xml, */*;q=0.8", r.header("Accept"));
            assertTrue(r.header("User-Agent").startsWith("JOSM/"), "JOSM's User-Agent: " + r.header("User-Agent"));
        }
    }

    @Test
    void aWayIsAnArea() throws IOException {
        try (FakeServer server = new FakeServer(r -> xml(places(place("way", 8023823, "Schlossgarten"))))) {
            assertEquals(new SimplePrimitiveId(8023823, OsmPrimitiveType.WAY), geocoder(server).geocode("Schlossgarten, Karlsruhe").id());
        }
    }

    @Test
    void nothingFound() throws IOException {
        try (FakeServer server = new FakeServer(r -> xml(places()))) {
            AreaLookupException e = assertThrows(AreaLookupException.class, () -> geocoder(server).geocode("Nowhere at all"));
            assertEquals("Nominatim found nothing for \"Nowhere at all\".", e.getMessage());
            assertEquals(0, e.getStatus());
        }
    }

    @Test
    void onlyNodes() throws IOException {
        try (FakeServer server = new FakeServer(r -> xml(places(place("node", 5, "A peak"), place("node", 6, "Another"))))) {
            AreaLookupException e = assertThrows(AreaLookupException.class, () -> geocoder(server).geocode("Peak"));
            assertEquals("Nominatim found only nodes for \"Peak\" (such as A peak), no way or relation that could be an area.",
                    e.getMessage());
        }
    }

    /** Review finding 2: only a way or a relation is taken; a type JOSM does not know is skipped. */
    @Test
    void onlyWaysAndRelationsAreTaken() throws IOException {
        try (FakeServer server = new FakeServer(r -> xml(places(place("street", 5, "Odd type"), place("closedway", 6, "Odder"),
                place("relation", 161993, "Utah"))))) {
            assertEquals(new SimplePrimitiveId(161993, OsmPrimitiveType.RELATION), geocoder(server).geocode("Utah").id());
        }
        try (FakeServer server = new FakeServer(r -> xml(places(place("street", 5, "Odd type"), place("node", 6, "A node"))))) {
            AreaLookupException e = assertThrows(AreaLookupException.class, () -> geocoder(server).geocode("Odd"));
            assertEquals("Nominatim found no way or relation that could be an area for \"Odd\" (the first result: Odd type).",
                    e.getMessage());
        }
    }

    /** Review finding 3: a nominatim-url that is not a URL is a lookup error with a message, and nothing is sent. */
    @Test
    void aMalformedServerSettingIsALookupError() {
        Config.getPref().put(NameFinder.NOMINATIM_URL_PROP.getKey(), "nominatim.example/search?q=");
        AreaLookupException e = assertThrows(AreaLookupException.class, () -> new NominatimGeocoder(60_000).geocode("Utah"));
        assertEquals("The Nominatim server set in the advanced preferences (nominatim-url) is not a valid URL: "
                + "nominatim.example/search?q=", e.getMessage());
        assertEquals(0, e.getStatus());
    }

    /** Review finding 7: two threads never send together; the turn is taken before the request, not when it ends. */
    @Test
    void twoThreadsNeverSendTogether() throws Exception {
        java.util.concurrent.atomic.AtomicInteger active = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger most = new java.util.concurrent.atomic.AtomicInteger();
        try (FakeServer server = new FakeServer(r -> {
            most.accumulateAndGet(active.incrementAndGet(), Math::max);
            Thread.sleep(300);
            active.decrementAndGet();
            return xml(places(place("relation", 1, "x")));
        })) {
            geocoder(server); // sets the server
            CountDownLatch start = new CountDownLatch(1);
            java.util.List<CompletableFuture<Geocoder.Hit>> runs = new java.util.ArrayList<>();
            for (int i = 0; i < 3; i++) {
                String name = "n" + i;
                runs.add(CompletableFuture.supplyAsync(() -> {
                    try {
                        start.await();
                        return new NominatimGeocoder(0).geocode(name);
                    } catch (IOException e) {
                        throw new java.io.UncheckedIOException(e);
                    } catch (InterruptedException e) {
                        throw new IllegalStateException(e);
                    }
                }));
            }
            start.countDown();
            for (CompletableFuture<Geocoder.Hit> run : runs) {
                assertEquals(1, run.get(10, TimeUnit.SECONDS).id().getUniqueId());
            }
            assertEquals(3, server.requests.size());
            assertEquals(1, most.get(), "one request at a time");
        }
    }

    /** Review finding 7: an interrupt that is not a cancel is a lookup failure (not "Cancelled"), and the flag is set again. */
    @Test
    void anInterruptIsALookupFailureNotACancel() throws Exception {
        try (FakeServer server = new FakeServer(r -> xml(places(place("relation", 1, "x"))))) {
            geocoder(server).geocode("first"); // a request has just ended: the next one waits
            Object[] outcome = new Object[2];
            Thread t = new Thread(() -> {
                try {
                    new NominatimGeocoder(60_000).geocode("second");
                } catch (IOException e) {
                    outcome[0] = e;
                }
                outcome[1] = Thread.currentThread().isInterrupted();
            });
            t.start();
            long until = System.nanoTime() + 10_000_000_000L;
            while (t.getState() != Thread.State.TIMED_WAITING && System.nanoTime() < until) {
                Thread.onSpinWait();
            }
            t.interrupt();
            t.join(10_000);
            AreaLookupException e = assertInstanceOf(AreaLookupException.class, outcome[0]);
            assertEquals("The Nominatim lookup of \"second\" was interrupted.", e.getMessage());
            assertEquals(Boolean.TRUE, outcome[1], "the interrupt flag is set again");
            assertEquals(1, server.requests.size(), "nothing was sent");
        }
    }

    @Test
    void httpErrorsByStatus() throws IOException {
        try (FakeServer server = new FakeServer(r -> new Object[] {403, "text/html", "<html><title>Forbidden</title></html>"})) {
            AreaLookupException e = assertThrows(AreaLookupException.class, () -> geocoder(server).geocode("Utah"));
            assertEquals("Nominatim answered the search for \"Utah\" with HTTP 403.", e.getMessage());
            assertEquals(403, e.getStatus());
        }
        try (FakeServer server = new FakeServer(r -> new Object[] {503, "text/plain", "busy"})) {
            assertEquals(503, assertThrows(AreaLookupException.class, () -> geocoder(server).geocode("Utah")).getStatus());
        }
    }

    @Test
    void unreadableAnswer() throws IOException {
        try (FakeServer server = new FakeServer(r -> xml("<searchresults><place osm_type=\"relation\" lat=\"x\""))) {
            AreaLookupException e = assertThrows(AreaLookupException.class, () -> geocoder(server).geocode("Utah"));
            assertEquals("Nominatim sent an answer to the search for \"Utah\" that could not be read.", e.getMessage());
        }
    }

    @Test
    void unreachable() throws IOException {
        int port;
        try (java.net.ServerSocket s = new java.net.ServerSocket(0)) {
            port = s.getLocalPort();
        }
        Config.getPref().put(NameFinder.NOMINATIM_URL_PROP.getKey(), "http://127.0.0.1:" + port + "/search?format=xml&q=");
        AreaLookupException e = assertThrows(AreaLookupException.class, () -> new NominatimGeocoder(0).geocode("Utah"));
        assertEquals("Nominatim could not be reached to look up \"Utah\": could not connect to the server", e.getMessage());
    }

    @Test
    void requestsAreAtLeastTheIntervalApart() throws IOException {
        try (FakeServer server = new FakeServer(r -> xml(places(place("relation", 1, "x"))))) {
            NominatimGeocoder g = geocoder(server);
            g.geocode("a");
            NominatimGeocoder slow = new NominatimGeocoder(400);
            long t0 = System.nanoTime();
            slow.geocode("b");
            slow.geocode("c");
            long ms = (System.nanoTime() - t0) / 1_000_000;
            assertTrue(ms >= 780, "two waits of 400 ms, took " + ms + " ms");
            assertEquals(3, server.requests.size());
            assertEquals(1000, NominatimGeocoder.MIN_INTERVAL_MS, "Nominatim's usage policy: at most one request per second");
        }
    }

    @Test
    void cancelEndsTheWaitAndTheRequest() throws Exception {
        CountDownLatch arrived = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (FakeServer server = new FakeServer(r -> {
            arrived.countDown();
            release.await(60, TimeUnit.SECONDS);
            return xml(places(place("relation", 1, "x")));
        })) {
            NominatimGeocoder g = geocoder(server);
            CompletableFuture<Geocoder.Hit> running = CompletableFuture.supplyAsync(() -> {
                try {
                    return g.geocode("slow");
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            });
            assertTrue(arrived.await(10, TimeUnit.SECONDS));
            g.cancel();
            java.util.concurrent.ExecutionException e = assertThrows(java.util.concurrent.ExecutionException.class,
                    () -> running.get(5, TimeUnit.SECONDS));
            assertFalse(e.getCause().getCause() instanceof AreaLookupException, "a cancel is not an error to show: " + e.getCause());
        } finally {
            release.countDown();
        }
        NominatimGeocoder waiting = new NominatimGeocoder(60_000);
        CompletableFuture<Void> w = CompletableFuture.runAsync(() -> {
            try {
                waiting.geocode("x");
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        });
        Thread.sleep(200);
        waiting.cancel();
        java.util.concurrent.ExecutionException e = assertThrows(java.util.concurrent.ExecutionException.class, () -> w.get(5, TimeUnit.SECONDS));
        assertInstanceOf(java.io.UncheckedIOException.class, e.getCause(), "the one-second wait ends at once");
    }
}
