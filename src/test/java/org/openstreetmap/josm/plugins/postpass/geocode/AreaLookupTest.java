// SPDX-License-Identifier: MIT
package org.openstreetmap.josm.plugins.postpass.geocode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.openstreetmap.josm.data.osm.OsmPrimitiveType;
import org.openstreetmap.josm.data.osm.PrimitiveId;
import org.openstreetmap.josm.data.osm.SimplePrimitiveId;
import org.openstreetmap.josm.plugins.postpass.JosmTestSetup;
import org.openstreetmap.josm.plugins.postpass.overpass.OverpassQl;

/** Looking up areas: one geocode per name, one Postpass request for the polygons, the session cache, the errors. */
class AreaLookupTest {
    @RegisterExtension
    static JosmTestSetup josm = new JosmTestSetup();

    static final String UTAH_BOX = "{\"postpass_properties\":{\"timestamp\":\"2026-11-26T07:20:25Z\"},\"result\":["
            + "{\"osm_type\":\"R\",\"osm_id\":161993,\"w\":-114.0528506,\"s\":36.9978085,\"e\":-109.0415767,\"n\":42.0019504},"
            + "{\"osm_type\":\"W\",\"osm_id\":8023823,\"w\":8.3984822,\"s\":49.013298,\"e\":8.4071193,\"n\":49.0178402}]}";

    /** A geocoder that answers from a map and counts its calls. */
    static final class FakeGeocoder implements Geocoder {
        final Map<String, PrimitiveId> answers;
        final List<String> asked = new ArrayList<>();
        /** The server it stands for, or null for the default (JOSM's nominatim-url). */
        final String server;

        FakeGeocoder(Map<String, PrimitiveId> answers) {
            this(answers, null);
        }

        FakeGeocoder(Map<String, PrimitiveId> answers, String server) {
            this.answers = answers;
            this.server = server;
        }

        @Override
        public String server() {
            return server == null ? Geocoder.super.server() : server;
        }

        @Override
        public Hit geocode(String name) throws IOException {
            asked.add(name);
            PrimitiveId id = answers.get(name);
            if (id == null) {
                throw new AreaLookupException("Nominatim found nothing for \"" + name + "\".");
            }
            return new Hit(id, name + " (display)");
        }

        @Override
        public void cancel() {
        }
    }

    private final PrimitiveId utah = new SimplePrimitiveId(161993, OsmPrimitiveType.RELATION);
    private final PrimitiveId park = new SimplePrimitiveId(8023823, OsmPrimitiveType.WAY);
    private final PrimitiveId street = new SimplePrimitiveId(4242, OsmPrimitiveType.WAY);

    private final List<String> sql = new ArrayList<>();
    private final List<String> progress = new ArrayList<>();

    @BeforeEach
    void clear() {
        AreaLookup.clearCache();
    }

    private AreaLookup lookup(FakeGeocoder g, String answer) {
        return new AreaLookup(g, s -> {
            sql.add(s);
            return answer;
        });
    }

    @Test
    void oneGeocodePerNameAndOnePostpassRequest() throws IOException {
        FakeGeocoder g = new FakeGeocoder(Map.of("Utah", utah, "\"Utah\"", utah, "Schlossgarten", park));
        Map<String, OverpassQl.Area> areas = lookup(g, UTAH_BOX).lookUp(List.of("Utah", "Schlossgarten", "\"Utah\""), progress::add);
        assertEquals(List.of("Utah", "Schlossgarten", "\"Utah\""), g.asked, "each distinct name once");
        assertEquals(1, sql.size(), "one Postpass request for all polygons");
        assertEquals("SELECT osm_type, osm_id, ST_XMin(geom) AS w, ST_YMin(geom) AS s, ST_XMax(geom) AS e, ST_YMax(geom) AS n "
                + "FROM postpass_polygon WHERE (osm_type = 'R' AND osm_id IN (161993)) OR (osm_type = 'W' AND osm_id IN (8023823))", sql.get(0));
        assertEquals(new OverpassQl.Area('R', 161993, -114.0528506, 36.9978085, -109.0415767, 42.0019504), areas.get("Utah"));
        assertEquals(areas.get("Utah"), areas.get("\"Utah\""));
        assertEquals(new OverpassQl.Area('W', 8023823, 8.3984822, 49.013298, 8.4071193, 49.0178402), areas.get("Schlossgarten"));
        assertEquals(List.of("Looking up \"Utah\" with Nominatim", "Looking up \"Schlossgarten\" with Nominatim",
                "Looking up \"\"Utah\"\" with Nominatim", "Looking up the areas in Postpass"), progress);
    }

    @Test
    void theSessionCacheSavesNominatimButNotTheBox() throws IOException {
        FakeGeocoder g = new FakeGeocoder(Map.of("Utah", utah));
        assertNull(AreaLookup.cached("Utah"));
        lookup(g, UTAH_BOX).lookUp(List.of("Utah"), progress::add);
        assertEquals(161993, AreaLookup.cached("Utah").id(), "Show SQL can fill it in now");
        FakeGeocoder again = new FakeGeocoder(Map.of());
        Map<String, OverpassQl.Area> areas = lookup(again, UTAH_BOX).lookUp(List.of("Utah"), progress::add);
        assertEquals(161993, areas.get("Utah").id());
        assertTrue(again.asked.isEmpty(), "no second Nominatim request in the session");
        assertEquals(2, sql.size(), "but Postpass is asked for the box on every lookup");
        assertNull(AreaLookup.cached("Karlsruhe"));
    }

    /** Review finding 1: a box from an earlier lookup would drop objects in a polygon that has grown since. */
    @Test
    void theBoxIsAlwaysTheCurrentOne() throws IOException {
        FakeGeocoder g = new FakeGeocoder(Map.of("Utah", utah));
        assertEquals(-109.0415767, lookup(g, UTAH_BOX).lookUp(List.of("Utah"), progress::add).get("Utah").east());
        String grown = "{\"result\":[{\"osm_type\":\"R\",\"osm_id\":161993,\"w\":-114.0528506,\"s\":36.9978085,\"e\":-100.5,\"n\":42.5}]}";
        OverpassQl.Area now = lookup(g, grown).lookUp(List.of("Utah"), progress::add).get("Utah");
        assertEquals(new OverpassQl.Area('R', 161993, -114.0528506, 36.9978085, -100.5, 42.5), now, "the box Postpass has now");
        assertEquals(now, AreaLookup.cached("Utah"), "Show SQL shows the box of the last download");
        assertEquals(List.of("Utah"), g.asked);
        assertEquals(2, sql.size());
    }

    /** Review finding 1: an area deleted since the last lookup is an area error, not "no objects". */
    @Test
    void anAreaGoneSinceTheLastLookupIsAnError() throws IOException {
        FakeGeocoder g = new FakeGeocoder(Map.of("Utah", utah));
        lookup(g, UTAH_BOX).lookUp(List.of("Utah"), progress::add);
        AreaLookupException e = assertThrows(AreaLookupException.class,
                () -> lookup(g, "{\"result\":[]}").lookUp(List.of("Utah"), progress::add));
        assertTrue(e.getMessage().startsWith("Nominatim found relation 161993 (Utah (display)) for \"Utah\", but Postpass has no area"),
                e.getMessage());
        assertNull(AreaLookup.cached("Utah"));
        lookup(g, UTAH_BOX).lookUp(List.of("Utah"), progress::add);
        assertEquals(List.of("Utah", "Utah"), g.asked, "Nominatim is asked again: the name may stand for another object now");
    }

    /** Review finding 4: the cache key includes the Nominatim server. */
    @Test
    void theNominatimCacheIsPerServer() throws IOException {
        FakeGeocoder a = new FakeGeocoder(Map.of("Utah", utah), "https://a.example/search?q=");
        lookup(a, UTAH_BOX).lookUp(List.of("Utah"), progress::add);
        lookup(a, UTAH_BOX).lookUp(List.of("Utah"), progress::add);
        assertEquals(List.of("Utah"), a.asked);
        FakeGeocoder b = new FakeGeocoder(Map.of("Utah", park), "https://b.example/search?q=");
        assertEquals(8023823, lookup(b, UTAH_BOX).lookUp(List.of("Utah"), progress::add).get("Utah").id(), "the other server's answer");
        assertEquals(List.of("Utah"), b.asked);
        assertNull(AreaLookup.cached("Utah"), "Show SQL uses the server now set in the preferences, which answered nothing yet");
        FakeGeocoder current = new FakeGeocoder(Map.of("Utah", utah));
        lookup(current, UTAH_BOX).lookUp(List.of("Utah"), progress::add);
        assertEquals(161993, AreaLookup.cached("Utah").id());
    }

    @Test
    void noPolygonInPostpass() {
        FakeGeocoder g = new FakeGeocoder(Map.of("Some Street", street));
        AreaLookupException e = assertThrows(AreaLookupException.class,
                () -> lookup(g, UTAH_BOX).lookUp(List.of("Some Street"), progress::add));
        assertEquals("Nominatim found way 4242 (Some Street (display)) for \"Some Street\", but Postpass has no area for it: only "
                + "multipolygon and boundary relations and closed ways that are areas have one (and Postpass cannot build some broken "
                + "ones). Overpass would find nothing in it either. Try a more specific name.", e.getMessage());
        assertNull(AreaLookup.cached("Some Street"), "a missing polygon is not remembered as an area");
    }

    @Test
    void failuresAreNotCached() throws IOException {
        FakeGeocoder g = new FakeGeocoder(Map.of());
        assertThrows(AreaLookupException.class, () -> lookup(g, UTAH_BOX).lookUp(List.of("Utah"), progress::add));
        FakeGeocoder later = new FakeGeocoder(Map.of("Utah", utah));
        assertEquals(161993, lookup(later, UTAH_BOX).lookUp(List.of("Utah"), progress::add).get("Utah").id());
        assertEquals(List.of("Utah"), later.asked, "asked again after a failure");
        IOException postpass = assertThrows(IOException.class, () -> new AreaLookup(new FakeGeocoder(Map.of("K", street)), s -> {
            throw new IOException("HTTP 504");
        }).lookUp(List.of("K"), progress::add));
        assertEquals("HTTP 504", postpass.getMessage());
    }

    private static List<PrimitiveId> ids(PrimitiveId... ids) {
        return List.of(ids);
    }

    @Test
    void boxesAreRead() throws IOException {
        Map<String, OverpassQl.Area> m = AreaLookup.readBoxes(UTAH_BOX, ids(utah, park));
        assertEquals(2, m.size());
        PrimitiveId r1 = new SimplePrimitiveId(1, OsmPrimitiveType.RELATION);
        Map<String, OverpassQl.Area> two = AreaLookup.readBoxes("{\"result\":[{\"osm_type\":\"R\",\"osm_id\":1,\"w\":1,\"s\":2,\"e\":3,\"n\":4},"
                + "{\"osm_type\":\"R\",\"osm_id\":1,\"w\":0,\"s\":3,\"e\":5,\"n\":3.5}]}", ids(r1));
        assertEquals(new OverpassQl.Area('R', 1, 0, 2, 5, 4), two.get("R1"), "several rows for one object: one box around them");
        assertEquals(Map.of(), AreaLookup.readBoxes("{\"result\":[{\"osm_type\":\"R\"}]}", ids(r1)), "a row without an id is ignored");
        assertThrows(IOException.class, () -> AreaLookup.readBoxes("{\"result\":[{\"osm_type\":\"R\",\"osm_id\":1}]}", ids(r1)),
                "a requested object without a box");
        assertThrows(IOException.class, () -> AreaLookup.readBoxes("not json", ids(r1)));
        assertThrows(IOException.class, () -> AreaLookup.readBoxes("{\"error\":\"x\"}", ids(r1)));
        assertEquals("SELECT osm_type, osm_id, ST_XMin(geom) AS w, ST_YMin(geom) AS s, ST_XMax(geom) AS e, ST_YMax(geom) AS n "
                + "FROM postpass_polygon WHERE (osm_type = 'W' AND osm_id IN (1, 2))",
                AreaLookup.boxQuery(new LinkedHashSet<>(List.of(new SimplePrimitiveId(1, OsmPrimitiveType.WAY),
                        new SimplePrimitiveId(2, OsmPrimitiveType.WAY)))));
    }

    /** Review finding 5: rows as IdResultReader takes them; rows for objects not asked for are ignored. */
    @Test
    void boxRowsAreReadLikeIdRows() throws IOException {
        Map<String, OverpassQl.Area> m = AreaLookup.readBoxes("{\"result\":["
                + "{\"osm_type\":\"relation\",\"osm_id\":\"161993\",\"w\":-114.0528506,\"s\":36.9978085,\"e\":-109.0415767,\"n\":42.0019504},"
                + "{\"osm_type\":\"w\",\"osm_id\":8023823,\"w\":\"8.3984822\",\"s\":49.013298,\"e\":8.4071193,\"n\":49.0178402},"
                + "{\"osm_type\":\"R\",\"osm_id\":999,\"w\":0,\"s\":0,\"e\":1,\"n\":1},"
                + "{\"osm_type\":\"W\",\"osm_id\":161993,\"w\":0,\"s\":0,\"e\":1,\"n\":1},"
                + "{\"osm_type\":\"N\",\"osm_id\":8023823,\"w\":0,\"s\":0,\"e\":1,\"n\":1},"
                + "{\"osm_type\":\"X\",\"osm_id\":161993,\"w\":0,\"s\":0,\"e\":1,\"n\":1},"
                + "{\"osm_type\":\"R\",\"osm_id\":999,\"w\":null},"
                + "\"not a row\", 5]}", ids(utah, park));
        assertEquals(Map.of("R161993", new OverpassQl.Area('R', 161993, -114.0528506, 36.9978085, -109.0415767, 42.0019504),
                "W8023823", new OverpassQl.Area('W', 8023823, 8.3984822, 49.013298, 8.4071193, 49.0178402)), m,
                "string id, lowercase or long type, string number; other ids and types ignored");
        assertEquals(new OverpassQl.Area('R', 161993, -114.0528506, 36.9978085, -109.0415767, 42.0019504),
                new AreaLookup(new FakeGeocoder(Map.of("Utah", utah)), s -> "{\"result\":[{\"osm_type\":\"r\",\"osm_id\":\"161993\","
                        + "\"w\":-114.0528506,\"s\":36.9978085,\"e\":-109.0415767,\"n\":42.0019504}]}").lookUp(List.of("Utah"), progress::add)
                        .get("Utah"));
    }
}
