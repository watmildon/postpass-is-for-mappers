// SPDX-License-Identifier: MIT
package org.openstreetmap.josm.plugins.postpass.overpass;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.openstreetmap.josm.plugins.postpass.JosmTestSetup;

/**
 * {@code {{geocodeArea:...}}} areas (PLAN.md D18): which area a statement uses, and the exact
 * SQL, with a fake resolver (no network). Runs under {@link Locale#GERMANY} so that a decimal
 * comma would show in the boxes.
 */
class AreaTranslationTest {
    @RegisterExtension
    static JosmTestSetup josm = new JosmTestSetup();

    private static Locale saved;

    @BeforeAll
    static void german() {
        saved = Locale.getDefault();
        Locale.setDefault(Locale.GERMANY);
    }

    @AfterAll
    static void restore() {
        Locale.setDefault(saved);
    }

    static final OverpassQl.Area UTAH = new OverpassQl.Area('R', 161993, -114.0528506, 36.9978085, -109.0415767, 42.0019504);
    static final OverpassQl.Area PARK = new OverpassQl.Area('W', 8023823, 8.3984822, 49.013298, 8.4071193, 49.0178402);
    /** Utah's box with the 0.0001 degree margin, as the SQL writes it. */
    static final String UT = "ST_SetSRID(ST_MakeBox2D(ST_MakePoint(-114.0529506,36.9977085),ST_MakePoint(-109.0414767,42.0020504)),4326)";
    static final String PK = "ST_SetSRID(ST_MakeBox2D(ST_MakePoint(8.3983822,49.0131980),ST_MakePoint(8.4072193,49.0179402)),4326)";

    private static final Function<String, OverpassQl.Area> AREAS = Map.of("\"Utah ,United States\"", UTAH, "Utah", UTAH,
            "Schlossgarten, Karlsruhe", PARK)::get;

    private static String sql(String oql) {
        return OverpassQl.translate(oql, AREAS).sql();
    }

    private static OverpassQlException refused(String oql, int line, int column, String reasonPart) {
        OverpassQlException e = assertThrows(OverpassQlException.class, () -> OverpassQl.translate(oql, AREAS), oql);
        assertEquals(line, e.getLine(), oql + ": " + e.getMessage());
        assertEquals(column, e.getColumn(), oql + ": " + e.getMessage());
        assertTrue(e.getReason().contains(reasonPart), oql + ": " + e.getReason());
        return e;
    }

    static final String OWNER = "[out:json][timeout:180];\n{{geocodeArea:\"Utah ,United States\"}}->.searchArea;\n// gather results\n(\n"
            + "nwr[\"amenity\"=library](area.searchArea);\n);\nout body;\n>;\nout skel qt;";

    /** The owner's query, written by Overpass Turbo: every shape at once (node, way, relation). */
    @Test
    void ownerQueryExactSql() {
        String p = "(%s.tags @> '{\"amenity\":\"library\"}'::jsonb)";
        String expected = "-- gather results\n"
                + "-- area 1: \"Utah ,United States\" = relation 161993\n"
                + "WITH pp_a1 AS MATERIALIZED (SELECT geom FROM postpass_polygon WHERE osm_type = 'R' AND osm_id = 161993),\n"
                + "pp_r1 AS MATERIALIZED (SELECT r.id, planet_osm_member_ids(r.members, 'N'::character(1)) AS n, "
                + "planet_osm_member_ids(r.members, 'W'::character(1)) AS w FROM planet_osm_rels AS r WHERE " + p.formatted("r") + ")\n"
                + "SELECT p.osm_type, p.osm_id FROM postpass_point AS p, pp_a1 AS a WHERE " + p.formatted("p") + " AND p.geom && " + UT
                + " AND ST_Intersects(a.geom, ST_Force2D(p.geom))\n"
                + "UNION ALL\n"
                + "SELECT l.osm_type, l.osm_id FROM postpass_line AS l, pp_a1 AS a WHERE l.osm_type = 'W' AND " + p.formatted("l")
                + " AND l.geom && " + UT + " AND ST_Intersects(a.geom, ST_Force2D(l.geom)) AND (ST_ContainsProperly(a.geom, l.geom) "
                + "OR NOT ST_Touches(a.geom, l.geom))\n"
                + "UNION ALL\n"
                + "SELECT p.osm_type, p.osm_id FROM postpass_polygon AS p, pp_a1 AS a WHERE p.osm_type = 'W' AND " + p.formatted("p")
                + " AND p.geom && " + UT + " AND ST_Intersects(a.geom, ST_Boundary(p.geom)) AND (ST_ContainsProperly(a.geom, "
                + "ST_Boundary(p.geom)) OR NOT ST_Touches(a.geom, ST_Boundary(p.geom)))\n"
                + "UNION ALL\n"
                + "SELECT 'R' AS osm_type, c.id AS osm_id FROM pp_r1 AS c JOIN postpass_line AS g ON g.osm_type = 'R' AND g.osm_id = c.id, "
                + "pp_a1 AS a WHERE g.geom && " + UT + " AND ST_Intersects(a.geom, ST_Force2D(g.geom)) AND (ST_ContainsProperly(a.geom, "
                + "g.geom) OR NOT ST_Touches(a.geom, g.geom))\n"
                + "UNION ALL\n"
                + "SELECT 'R' AS osm_type, c.id AS osm_id FROM pp_r1 AS c JOIN postpass_polygon AS g ON g.osm_type = 'R' AND g.osm_id = c.id, "
                + "pp_a1 AS a WHERE g.geom && " + UT + " AND ST_Intersects(a.geom, ST_Boundary(g.geom)) AND (ST_ContainsProperly(a.geom, "
                + "ST_Boundary(g.geom)) OR NOT ST_Touches(a.geom, ST_Boundary(g.geom)))\n"
                + "UNION ALL\n"
                + "SELECT 'R' AS osm_type, c.id AS osm_id FROM (SELECT id, unnest(n) AS mid FROM pp_r1) AS c JOIN postpass_point AS n "
                + "ON n.osm_type = 'N' AND n.osm_id = c.mid, pp_a1 AS a WHERE n.geom && " + UT + " AND ST_Intersects(a.geom, ST_Force2D(n.geom))\n"
                + "UNION ALL\n"
                + "SELECT 'R' AS osm_type, c.id AS osm_id FROM (SELECT id, n, unnest(w) AS mid FROM pp_r1) AS c JOIN postpass_line AS l "
                + "ON l.osm_type = 'W' AND l.osm_id = c.mid, pp_a1 AS a WHERE l.geom && " + UT + " AND (ST_Intersects(a.geom, "
                + "ST_Force2D(l.geom)) AND (ST_ContainsProperly(a.geom, l.geom) OR NOT ST_Touches(a.geom, l.geom)) OR c.n IS NOT NULL "
                + "AND EXISTS (SELECT 1 FROM planet_osm_ways AS pw, ST_DumpPoints(l.geom) AS d WHERE pw.id = l.osm_id AND "
                + "ST_NPoints(l.geom) = array_length(pw.nodes, 1) AND pw.nodes[d.path[array_upper(d.path, 1)]] = ANY (c.n) AND "
                + "ST_Intersects(a.geom, d.geom)))\n"
                + "UNION ALL\n"
                + "SELECT 'R' AS osm_type, c.id AS osm_id FROM (SELECT id, unnest(w) AS mid FROM pp_r1) AS c JOIN postpass_polygon AS p "
                + "ON p.osm_type = 'W' AND p.osm_id = c.mid, pp_a1 AS a WHERE p.geom && " + UT + " AND ST_Intersects(a.geom, "
                + "ST_Boundary(p.geom)) AND (ST_ContainsProperly(a.geom, ST_Boundary(p.geom)) OR NOT ST_Touches(a.geom, ST_Boundary(p.geom)))";
        OverpassQl.Translation t = OverpassQl.translate(OWNER, AREAS);
        assertEquals(expected, t.sql());
        assertEquals("gather results", t.label());
        assertEquals(List.of("\"Utah ,United States\""), t.areas());
        assertTrue(t.complete());
    }

    @Test
    void nodeAndWayInAWayArea() {
        assertEquals("-- node[\"amenity\"=\"bench\"](area)\n"
                + "-- area 1: Schlossgarten, Karlsruhe = way 8023823\n"
                + "WITH pp_a1 AS MATERIALIZED (SELECT geom FROM postpass_polygon WHERE osm_type = 'W' AND osm_id = 8023823)\n"
                + "SELECT p.osm_type, p.osm_id FROM postpass_point AS p, pp_a1 AS a WHERE (p.tags @> '{\"amenity\":\"bench\"}'::jsonb) "
                + "AND p.geom && " + PK + " AND ST_Intersects(a.geom, ST_Force2D(p.geom))",
                sql("{{geocodeArea:Schlossgarten, Karlsruhe}};\nnode[amenity=bench](area);\nout;"));
        String way = sql("{{geocodeArea:Schlossgarten, Karlsruhe}}->.p; way[highway~\"^foot\"](area.p); out geom;");
        assertTrue(way.contains("FROM postpass_line AS l, pp_a1 AS a WHERE l.osm_type = 'W' AND (l.tags ? 'highway' AND "
                + "l.tags->>'highway' ~ '^foot') AND l.geom && " + PK), "regexes get the index-friendly ? in front: " + way);
        assertFalse(way.contains("postpass_point"), way);
    }

    @Test
    void twoAreasAndABoxInOneQuery() {
        String s = sql("{{geocodeArea:Utah}}->.u;\n{{geocodeArea:Schlossgarten, Karlsruhe}}->.k;\n"
                + "(node[shop](area.u); node[amenity](area.u); node[shop](area.k); node[shop](49,8,49.1,8.1); rel[route=bus](area.k););\nout;");
        assertTrue(s.startsWith("-- node[\"shop\"](area.u); node[\"amenity\"](area.u); node[\"shop\"](area.k); node[\"shop\"](49,8,49.1,8.1); "
                + "rel[\"route\"=\"bus\"](area.k)\n-- area 1: Utah = relation 161993\n-- area 2: Schlossgarten, Karlsruhe = way 8023823\n"
                + "WITH pp_a1 AS MATERIALIZED (SELECT geom FROM postpass_polygon WHERE osm_type = 'R' AND osm_id = 161993),\n"
                + "pp_a2 AS MATERIALIZED (SELECT geom FROM postpass_polygon WHERE osm_type = 'W' AND osm_id = 8023823),\n"
                + "pp_r1 AS MATERIALIZED ("), s);
        assertTrue(s.contains("FROM postpass_point AS p, pp_a1 AS a WHERE ((p.tags ? 'shop') OR (p.tags ? 'amenity')) AND p.geom && " + UT),
                "statements of one type in one area share a branch: " + s);
        assertTrue(s.contains("FROM postpass_point AS p, pp_a2 AS a WHERE (p.tags ? 'shop') AND p.geom && " + PK), s);
        assertTrue(s.contains("SELECT osm_type, osm_id FROM postpass_point WHERE (tags ? 'shop') AND geom && "
                + "ST_SetSRID(ST_MakeBox2D(ST_MakePoint(8.0000000,49.0000000),ST_MakePoint(8.1000000,49.1000000)),4326)"), s);
        assertTrue(s.contains("WHERE (r.tags @> '{\"route\":\"bus\"}'::jsonb))"), s);
        assertTrue(s.contains("FROM pp_r1 AS c JOIN postpass_line AS g ON g.osm_type = 'R' AND g.osm_id = c.id, pp_a2 AS a"), s);
        assertEquals(List.of("Utah", "Schlossgarten, Karlsruhe"), OverpassQl.translate("{{geocodeArea:Utah}}->.u;\n"
                + "{{geocodeArea:Schlossgarten, Karlsruhe}}->.k;\n(node[a](area.u); node[a](area.k); node[a](area.u););").areas());
    }

    @Test
    void areasWithTheSameRelationTagsShareOneScanOfTheRelations() {
        String s = sql("{{geocodeArea:Utah}}->.u; {{geocodeArea:Schlossgarten, Karlsruhe}}->.k;\n"
                + "(rel[type=restriction](area.u); rel[type=restriction](area.k); rel[route=bus](area.k););");
        assertEquals(1, s.split("FROM planet_osm_rels AS r WHERE \\(r.tags @> '\\{\"type\":\"restriction\"\\}'::jsonb\\)\\)", -1).length - 1, s);
        assertTrue(s.contains("pp_r2 AS MATERIALIZED (SELECT r.id, planet_osm_member_ids(r.members, 'N'::character(1)) AS n, "
                + "planet_osm_member_ids(r.members, 'W'::character(1)) AS w FROM planet_osm_rels AS r WHERE ((r.tags @> "
                + "'{\"type\":\"restriction\"}'::jsonb) OR (r.tags @> '{\"route\":\"bus\"}'::jsonb)))"), s);
        assertTrue(s.contains("FROM pp_r1 AS c JOIN postpass_line AS g ON g.osm_type = 'R' AND g.osm_id = c.id, pp_a1 AS a"), s);
        assertTrue(s.contains("FROM pp_r2 AS c JOIN postpass_line AS g ON g.osm_type = 'R' AND g.osm_id = c.id, pp_a2 AS a"), s);
        String same = sql("{{geocodeArea:Utah}}->.u; {{geocodeArea:Schlossgarten, Karlsruhe}}->.k;\n"
                + "(nwr[amenity=library](area.u); nwr[amenity=library](area.k););");
        assertEquals(1, same.split("FROM planet_osm_rels", -1).length - 1, "one candidate scan for both areas: " + same);
        assertTrue(same.contains("FROM pp_r1 AS c JOIN postpass_line AS g ON g.osm_type = 'R' AND g.osm_id = c.id, pp_a2 AS a"), same);
    }

    @Test
    void unusedAndRedefinedSets() {
        OverpassQl.Translation t = OverpassQl.translate("{{geocodeArea:Unused}}->.x; {{geocodeArea:Utah}}->.a; node[a](area.a);", AREAS);
        assertEquals(List.of("Utah"), t.areas(), "only areas a printed statement uses are looked up");
        assertTrue(t.complete());
        assertEquals(List.of("Schlossgarten, Karlsruhe", "Utah"), OverpassQl.translate("{{geocodeArea:Schlossgarten, Karlsruhe}}->.a; "
                + "node[a](area.a); out; {{geocodeArea:Utah}}->.a; way[b](area.a); out;").areas(), "a set holds the latest area written to it");
        assertEquals(List.of("Utah"), OverpassQl.translate("{{geocodeArea:Utah}}->.a; {{geocodeArea:Schlossgarten, Karlsruhe}}; "
                + "node[a](area.a); out;").areas(), "{{geocodeArea}}; does not change a named set");
    }

    @Test
    void defaultSet() {
        assertTrue(sql("{{geocodeArea:Utah}};\nnode[a](area);").contains("pp_a1 AS MATERIALIZED (SELECT geom FROM postpass_polygon WHERE "
                + "osm_type = 'R' AND osm_id = 161993)"));
        assertTrue(sql("{{geocodeArea:Utah}}; ._; (node[a](area););").contains("161993"), "._ keeps the area in _");
        assertTrue(sql("{{geocodeArea:Utah}}->._; node[a](area._);").contains("161993"));
        // measured on Overpass: in ( node(area); way(area); ) the way statement reads the nodes, finds no area and nothing
        refused("{{geocodeArea:Utah}};\n(node[a](area); way[a](area););", 2, 23, "Overpass would find nothing");
        refused("{{geocodeArea:Utah}}; node[a](area); way[a](area);", 1, 44, "not an area");
        refused("node[x](49,8,49.1,8.1); node[a](area);", 1, 32, "reads the default set");
        refused("{{geocodeArea:Utah}}; out;", 1, 23, "prints an area");
        refused("{{geocodeArea:Utah}}->.a; {{geocodeArea:Utah}}; (._; node[a](area.a);); out;", 1, 73, "prints an area");
        refused("{{geocodeArea:Utah}};", 1, 1, "prints no objects");
        refused("{{geocodeArea:Utah}}; way[a](area); >; out;", 1, 40, "only the members");
        // > of an area gives nothing; ( ._; >; ) leaves only the area in _
        assertTrue(sql("{{geocodeArea:Utah}}; (._; >;); node[a](area); out;").contains("osm_id = 161993"));
    }

    /** Review finding 8: the messages say what is really wrong. */
    @Test
    void messagesForAnAreaWithoutAQueryAndAnEmptyDefaultSet() {
        String noQuery = "The query prints no objects: it defines an area ({{geocodeArea:...}}) but has no query statement that uses it, "
                + "such as node[amenity=library](%s).";
        assertEquals(noQuery.formatted("area"), refused("{{geocodeArea:Utah}};", 1, 1, "prints no objects").getReason());
        assertEquals(noQuery.formatted("area.a"), refused("{{geocodeArea:Utah}}->.a;", 1, 1, "defines an area").getReason());
        assertEquals(noQuery.formatted("area.a"), refused("{{geocodeArea:Utah}}->.a;\nout;", 2, 1, "defines an area").getReason());
        assertEquals(noQuery.formatted("area"), refused("{{geocodeArea:Utah}}; (._; >;);", 1, 23, "defines an area").getReason());
        assertTrue(refused("{{geocodeArea:Utah}}->.a; out; node[a](area.a);", 1, 32, "prints no objects").getReason()
                .contains("out comes before any query statement"), "a query statement exists: the old message");
        String empty = "(area) reads the default set, which is empty here: Overpass would find nothing. Name the area instead: write "
                + "{{geocodeArea:...}}->.a; and use (area.a).";
        assertEquals(empty, refused("{{geocodeArea:Utah}}->.a; ._; node[a](area);", 1, 38, "empty here").getReason());
        assertEquals(empty, refused("node[a](area);", 1, 8, "empty here").getReason());
        assertFalse(refused("node[x](49,8,49.1,8.1); node[a](area);", 1, 32, "reads the default set").getReason().contains("empty"));
    }

    @Test
    void unresolvedAreasAreMarkedAndIncomplete() {
        OverpassQl.Translation t = OverpassQl.translate(OWNER);
        assertFalse(t.complete());
        assertEquals(List.of("\"Utah ,United States\""), t.areas());
        assertTrue(t.sql().startsWith("-- gather results\n"
                + "-- area 1: \"Utah ,United States\" = looked up when the query runs (Nominatim, then Postpass); shown as ? until then\n"
                + "WITH pp_a1 AS MATERIALIZED (SELECT geom FROM postpass_polygon WHERE osm_type = '?' AND osm_id = ?),\n"), t.sql());
        assertTrue(t.sql().contains("p.geom && ?bbox of area 1? AND"), t.sql());
        assertFalse(t.sql().contains("{{"), "nothing that BboxPlaceholders would read as a placeholder");
    }

    @Test
    void areaNamesStayOneHarmlessLineInTheSql() {
        OverpassQl.Area a = new OverpassQl.Area('R', 1, 0, 0, 1, 1);
        String s = OverpassQl.translate("{{geocodeArea:x -- y */ 'z'}}->.a; node[a](area.a);", n -> a).sql();
        assertTrue(s.contains("\n-- area 1: x -- y */ 'z' = relation 1\nWITH"), s);
    }

    @Test
    void areaKeepsKeyRegexAllowed() {
        assertTrue(sql("{{geocodeArea:Utah}}->.a; node[~\"^addr\"~\".\"](area.a);").contains("EXISTS (SELECT 1 FROM jsonb_each_text(p.tags)"),
                "a key regex alone needs a box; the area's box is one");
    }

    @Test
    void areaRecordChecks() {
        assertThrows(IllegalArgumentException.class, () -> new OverpassQl.Area('N', 1, 0, 0, 1, 1));
        assertThrows(IllegalArgumentException.class, () -> new OverpassQl.Area('R', 0, 0, 0, 1, 1));
        assertThrows(IllegalArgumentException.class, () -> new OverpassQl.Area('R', 1, 2, 0, 1, 1));
        assertEquals("ST_SetSRID(ST_MakeBox2D(ST_MakePoint(-180.0000000,-90.0000000),ST_MakePoint(180.0000000,90.0000000)),4326)",
                new OverpassQl.Area('R', 1, -180, -90, 180, 90).box(), "clamped");
    }
}
