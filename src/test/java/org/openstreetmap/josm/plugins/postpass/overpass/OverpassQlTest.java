// SPDX-License-Identifier: MIT
package org.openstreetmap.josm.plugins.postpass.overpass;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.openstreetmap.josm.plugins.postpass.JosmTestSetup;

/**
 * Translation to SQL: which statements are delivered, and the exact SQL per shape. Runs under
 * {@link Locale#GERMANY} so that a decimal comma would show.
 */
class OverpassQlTest {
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

    private static String sql(String oql) {
        return OverpassQl.translate(oql).sql();
    }

    private static List<String> delivered(String oql) {
        return Translator.delivered(Parser.parse(oql)).stream().map(Ast.Query::text).collect(Collectors.toList());
    }

    private static final String CC = "ST_SetSRID(ST_MakeBox2D(ST_MakePoint(8.3980000,49.0060000),ST_MakePoint(8.4090000,49.0125000)),4326)";

    // ------------------------------------------------------------------ exact SQL per shape

    @Test
    void nodeWithBbox() {
        assertEquals("-- node[\"amenity\"=\"restaurant\"](49.006,8.398,49.0125,8.409)\n"
                + "SELECT osm_type, osm_id FROM postpass_point WHERE (tags @> '{\"amenity\":\"restaurant\"}'::jsonb) AND geom && " + CC,
                sql("node[amenity=restaurant](49.006,8.398,49.0125,8.409);out;"));
    }

    @Test
    void wayWithDownloadArea() {
        assertEquals("-- way[\"highway\"=\"pedestrian\"](bbox)\n"
                + "SELECT osm_type, osm_id FROM postpass_line WHERE osm_type = 'W' AND (tags @> '{\"highway\":\"pedestrian\"}'::jsonb)"
                + " AND ST_Intersects(geom, {{bbox}})\n"
                + "UNION ALL\n"
                + "SELECT osm_type, osm_id FROM postpass_polygon WHERE osm_type = 'W' AND (tags @> '{\"highway\":\"pedestrian\"}'::jsonb)"
                + " AND geom && {{bbox}} AND ST_Intersects(ST_Boundary(geom), {{bbox}})",
                sql("way[\"highway\"=\"pedestrian\"]({{bbox}});out;"));
    }

    @Test
    void relationWithBbox() {
        String p = "(r.tags @> '{\"public_transport\":\"stop_area\"}'::jsonb)";
        String b = "{{bbox}}";
        String expected = "-- relation[\"public_transport\"=\"stop_area\"]\n"
                + "WITH pp_w1 AS MATERIALIZED (\n"
                + "  SELECT osm_id, geom, false AS area FROM postpass_line WHERE osm_type = 'W' AND ST_Intersects(geom, " + b + ")\n"
                + "  UNION ALL\n"
                + "  SELECT osm_id, geom, true FROM postpass_polygon WHERE osm_type = 'W' AND geom && " + b
                + " AND ST_Intersects(ST_Boundary(geom), " + b + ")\n),\n"
                + "pp_n1 AS (\n"
                + "  SELECT osm_id AS id FROM postpass_point WHERE geom && " + b + "\n"
                + "  UNION\n"
                + "  SELECT pw.nodes[d.path[array_upper(d.path, 1)]] FROM pp_w1 AS w JOIN planet_osm_ways AS pw ON pw.id = w.osm_id,"
                + " ST_DumpPoints(w.geom) AS d\n"
                + "  WHERE NOT w.area AND ST_NPoints(w.geom) = array_length(pw.nodes, 1) AND d.geom && " + b + "\n"
                + "  UNION\n"
                + "  SELECT unnest(pw.nodes) FROM pp_w1 AS w JOIN planet_osm_ways AS pw ON pw.id = w.osm_id\n"
                + "  WHERE w.area OR ST_NPoints(w.geom) <> array_length(pw.nodes, 1)\n),\n"
                + "pp_nc1 AS (SELECT array_agg(id) AS ids FROM (SELECT id, (row_number() OVER ()) / 500 AS c FROM pp_n1) AS x GROUP BY c),\n"
                + "pp_wc1 AS (SELECT array_agg(osm_id) AS ids FROM (SELECT osm_id, (row_number() OVER ()) / 500 AS c FROM pp_w1) AS x GROUP BY c)\n"
                + "SELECT 'R' AS osm_type, r.id AS osm_id FROM postpass_line AS g JOIN planet_osm_rels AS r ON r.id = g.osm_id"
                + " WHERE g.osm_type = 'R' AND ST_Intersects(g.geom, " + b + ") AND " + p + "\n"
                + "UNION ALL\n"
                + "SELECT 'R' AS osm_type, r.id AS osm_id FROM postpass_polygon AS g JOIN planet_osm_rels AS r ON r.id = g.osm_id"
                + " WHERE g.osm_type = 'R' AND g.geom && " + b + " AND ST_Intersects(ST_Boundary(g.geom), " + b + ") AND " + p + "\n"
                + "UNION ALL\n"
                + "SELECT 'R' AS osm_type, r.id AS osm_id FROM pp_nc1 AS c, planet_osm_rels AS r WHERE "
                + "planet_osm_member_ids(r.members, 'N'::character(1)) && c.ids AND planet_osm_member_ids(r.members, 'N'::character(1)) && c.ids"
                + " AND planet_osm_member_ids(r.members, 'N'::character(1)) && c.ids AND " + p + "\n"
                + "UNION ALL\n"
                + "SELECT 'R' AS osm_type, r.id AS osm_id FROM pp_wc1 AS c, planet_osm_rels AS r WHERE "
                + "planet_osm_member_ids(r.members, 'W'::character(1)) && c.ids AND planet_osm_member_ids(r.members, 'W'::character(1)) && c.ids"
                + " AND planet_osm_member_ids(r.members, 'W'::character(1)) && c.ids AND " + p;
        assertEquals(expected, sql("[bbox:{{bbox}}];relation[\"public_transport\"=\"stop_area\"];out;"));
    }

    @Test
    void planetWide() {
        assertEquals("-- node[\"amenity\"=\"ticket_validator\"][\"operator\"~\"^VBK\"]\n"
                + "SELECT osm_type, osm_id FROM postpass_point WHERE (tags @> '{\"amenity\":\"ticket_validator\"}'::jsonb AND "
                + "tags ? 'operator' AND tags->>'operator' ~ '^VBK')",
                sql("node[amenity=ticket_validator][operator~\"^VBK\"];out;"), "no box: the regex gets a ? in front for the index");
        assertEquals("-- rel[\"type\"=\"site\"][\"name\"]\n"
                + "SELECT 'R' AS osm_type, r.id AS osm_id FROM planet_osm_rels AS r WHERE (r.tags @> '{\"type\":\"site\"}'::jsonb AND r.tags ? 'name')",
                sql("rel[type=site][name];out;"));
        String way = sql("way[building=pagoda];");
        assertTrue(way.contains("FROM postpass_line WHERE osm_type = 'W' AND (tags @> '{\"building\":\"pagoda\"}'::jsonb)\nUNION ALL\n"), way);
        assertTrue(way.endsWith("FROM postpass_polygon WHERE osm_type = 'W' AND (tags @> '{\"building\":\"pagoda\"}'::jsonb)"), way);
    }

    @Test
    void everyFilterKind() {
        assertEquals("tags ? 'k'", Translator.filter(f(Ast.FilterKind.HAS, "k", null, false), "tags", false));
        assertEquals("NOT (tags ? 'k')", Translator.filter(f(Ast.FilterKind.NOT_HAS, "k", null, false), "tags", false));
        assertEquals("tags @> '{\"k\":\"v\"}'::jsonb", Translator.filter(f(Ast.FilterKind.EQ, "k", "v", false), "tags", false));
        assertEquals("NOT (r.tags @> '{\"k\":\"v\"}'::jsonb)", Translator.filter(f(Ast.FilterKind.NEQ, "k", "v", false), "r.tags", false));
        assertEquals("tags->>'k' ~ '^v'", Translator.filter(f(Ast.FilterKind.REGEX, "k", "^v", false), "tags", false));
        assertEquals("tags ? 'k' AND tags->>'k' ~* '^v'", Translator.filter(f(Ast.FilterKind.REGEX, "k", "^v", true), "tags", true));
        assertEquals("NOT COALESCE(tags->>'k' ~* 'v', false)", Translator.filter(f(Ast.FilterKind.NOT_REGEX, "k", "v", true), "tags", true));
        assertEquals("EXISTS (SELECT 1 FROM jsonb_each_text(tags) AS t(k, v) WHERE t.k ~ '^addr:' AND t.v ~ 'x\\y')",
                Translator.filter(f(Ast.FilterKind.KEY_REGEX, "^addr:", "x\\b", false), "tags", false));
    }

    private static Ast.TagFilter f(Ast.FilterKind kind, String key, String value, boolean ci) {
        return new Ast.TagFilter(kind, key, value, ci, 1, 1);
    }

    @Test
    void escaping() {
        // Overpass resolves escapes twice: "\\\\" in the query text is one backslash in the value.
        String s = sql("node[\"it's\"=\"a\\\\\\\\b \\\"q\\\" ?\"][x~\"^O'Brien\\\\\\\\.\"];");
        assertTrue(s.contains("tags @> '{\"it''s\":\"a\\\\b \\\"q\\\" ?\"}'::jsonb"), s);
        assertTrue(s.contains("tags->>'x' ~ '^O''Brien\\.'"), s);
        String u = sql("node[name=\"Caf\\u00e9 \u4E2D\"];");
        assertTrue(u.contains("'{\"name\":\"Caf\u00E9 \u4E2D\"}'::jsonb"), u);
        String nl = sql("node[name=\"a\\nb\"];");
        assertTrue(nl.contains("'{\"name\":\"a\\u000ab\"}'::jsonb"), "control characters are JSON escapes: " + nl);
        String br = sql("node[name=\"{{bbox}}\"][\"{{x}}\"];");
        assertTrue(br.contains("('{\"name\":\"{' || '{bbox}' || '}\"}')::jsonb"), br);
        assertTrue(br.contains("tags ? ('{' || '{x}' || '}')"), br);
        assertFalse(br.substring(br.indexOf('\n')).contains("{{"), "no placeholder survives in the SQL: " + br);
        assertEquals("node[\"name\"=\"{ {bbox} }\"][\"{ {x} }\"]", OverpassQl.translate("node[name=\"{{bbox}}\"][\"{{x}}\"];").label());
    }

    @Test
    void injectionAttemptsStayLiterals() {
        String s = sql("node[\"a'); DROP TABLE x; --\"=\"'' OR 1=1 --\"];");
        assertTrue(s.contains("tags @> '{\"a''); DROP TABLE x; --\":\"'''' OR 1=1 --\"}'::jsonb"), s);
        String r = sql("node[a~\"x' OR tags ? 'b\"];");
        assertTrue(r.contains("tags->>'a' ~ 'x'' OR tags ? ''b'"), r);
    }

    @Test
    void sameBoxAndTypeShareABranch() {
        String s = sql("(node[shop]({{bbox}}); node[amenity=cafe]({{bbox}}); node[craft](1,2,3,4););");
        assertEquals(2, s.split("\nUNION ALL\n").length, "one branch per box: " + s);
        assertTrue(s.contains("WHERE ((tags ? 'shop') OR (tags @> '{\"amenity\":\"cafe\"}'::jsonb)) AND geom && {{bbox}}"), s);
        String rel = sql("(rel[a]({{bbox}}); rel[b]({{bbox}}); way[c];); out;");
        assertEquals(1, rel.split("pp_w1 AS MATERIALIZED").length - 1, "one member lookup for one box");
        assertFalse(rel.contains("pp_w2"), rel);
        String two = sql("rel[a](1,2,3,4); out; rel[b]({{bbox}}); out;");
        assertTrue(two.contains("pp_w2 AS MATERIALIZED"), "two boxes, two lookups");
    }

    @Test
    void explicitBboxOverridesGlobal() {
        String s = sql("[bbox:1,2,3,4];node[a](5,6,7,8);out;node[b];out;");
        assertTrue(s.contains("ST_MakePoint(6.0000000,5.0000000),ST_MakePoint(8.0000000,7.0000000)"), s);
        assertTrue(s.contains("ST_MakePoint(2.0000000,1.0000000),ST_MakePoint(4.0000000,3.0000000)"), s);
    }

    @Test
    void keyRegexNeedsBboxOrIndexableFilter() {
        OverpassQlException e = assertThrows(OverpassQlException.class, () -> sql("node[~\"^addr\"~\".\"];"));
        assertEquals(1, e.getColumn());
        assertTrue(sql("node[~\"^addr\"~\".\"][amenity];").contains("jsonb_each_text"));
        assertTrue(sql("node[~\"^addr\"~\".\"]({{bbox}});").contains("jsonb_each_text"));
    }

    // ------------------------------------------------------------------ what is delivered

    @Test
    void sequenceKeepsOnlyPrintedSets() {
        assertEquals(List.of("way[\"b\"]"), delivered("node[a]; way[b]; out;"), "as in Overpass, the second statement replaces _");
        assertEquals(List.of("node[\"a\"]", "way[\"b\"]"), delivered("node[a]; out; way[b]; out;"));
        assertEquals(List.of("node[\"a\"]", "way[\"b\"]"), delivered("(node[a]; way[b];); out;"));
        assertEquals(List.of("way[\"b\"]"), delivered("node[a]; way[b];"), "no out: the final set counts");
        assertEquals(List.of("node[\"a\"]", "node[\"b\"]"), delivered("node[a]; (._; node[b];); out;"), "._ inside a union");
        assertEquals(List.of("node[\"a\"]"), delivered("node[a]; ._; out;"));
    }

    @Test
    void recursionForms() {
        assertEquals(List.of("way[\"a\"]"), delivered("way[a];(._;>;);out meta;"));
        assertEquals(List.of("way[\"a\"]"), delivered("way[a];out body;>;out skel qt;"));
        assertEquals(List.of("way[\"a\"]"), delivered("(way[a];>;);out;"));
        OverpassQlException e = assertThrows(OverpassQlException.class, () -> delivered("way[a];\n>;\nout;"));
        assertEquals(3, e.getLine(), "reported at the out that prints only members");
        assertTrue(e.getReason().contains("only the members"), e.getReason());
        assertThrows(OverpassQlException.class, () -> delivered("(way[a];>;);>;out;"));
    }

    @Test
    void outBeforeAnyQuery() {
        OverpassQlException e = assertThrows(OverpassQlException.class, () -> delivered("out; node[a];"));
        assertTrue(e.getReason().contains("prints no objects"), e.getReason());
    }

    @Test
    void labels() {
        assertEquals("cafes in town", OverpassQl.translate("[out:json];\n// cafes in town\nnode[amenity=cafe]({{bbox}});out;").label());
        assertEquals("node[\"amenity\"=\"cafe\"](bbox); way[\"amenity\"=\"cafe\"](bbox)",
                OverpassQl.translate("(node[amenity=cafe]({{bbox}});way[amenity=cafe]({{bbox}}););out;").label());
        assertEquals("a b", OverpassQl.translate("// a\u0007b\nnode[x];").label());
    }

    @Test
    void emptyQuery() {
        assertEquals("The query is empty.", assertThrows(IllegalArgumentException.class, () -> sql(" // only a comment\n")).getMessage());
    }

    @Test
    void emptyByOverpassCommentRules() {
        for (String q : new String[] {";", " ;; /* x */ ;", "/* a /* b */ ;"}) {
            assertEquals("The query is empty.", assertThrows(IllegalArgumentException.class, () -> sql(q)).getMessage(), q);
        }
        assertTrue(sql("/* see /* below */ node[a](49,8,49.1,8.1);").contains("FROM postpass_point"),
                "Overpass QL comments do not nest: the statement after the first */ runs");
    }

    @Test
    void labelsComeFromRealCommentsOnly() {
        assertEquals("node[\"a\"]", OverpassQl.translate("/*\n// not a label\n*/\nnode[a];").label());
        assertEquals("node[\"name\"=\"x // y\"]", OverpassQl.translate("node[name=\"x\n// y\"];").label());
        assertEquals("real", OverpassQl.translate("/* // no */\n// real\nnode[a];").label());
        assertTrue(sql("/*\n// not a label\n*/\nnode[a];").startsWith("-- node[\"a\"]\n"));
    }

    @Test
    void stackedQuantifierIsRefusedWithPosition() {
        OverpassQlException e = assertThrows(OverpassQlException.class, () -> sql("node[name~\"ab+?c\"];"));
        assertEquals(11, e.getColumn());
        assertTrue(e.getReason().contains("directly after"), e.getReason());
        // Four backslashes in the query are one in the regex (Overpass unescapes twice).
        assertTrue(sql("node[phone~\"^\\\\\\\\(?[0-9]\"];").contains("tags->>'phone' ~ '^\\(?[0-9]'"), "an optional literal ( is fine");
    }

    @Test
    void deepNestingIsRefusedNotOverflowing() {
        OverpassQlException e = assertThrows(OverpassQlException.class,
                () -> sql("(".repeat(3000) + "node[a];" + ");".repeat(3000) + "out;"));
        assertTrue(e.getReason().contains("nested more than 100 deep"), e.getReason());
        // Translator's own guard, for a tree the parser would not build.
        Ast.Statement s = new Ast.Query(java.util.EnumSet.of(Ast.Type.NODE), List.of(f(Ast.FilterKind.HAS, "a", null, false)), null,
                "node[\"a\"]", 1, 1);
        for (int i = 0; i < 5000; i++) {
            s = new Ast.Union(List.of(s), 1, 1);
        }
        Ast.Program deep = new Ast.Program(null, List.of(s));
        e = assertThrows(OverpassQlException.class, () -> Translator.delivered(deep));
        assertTrue(e.getReason().contains("nested more than 100 deep"), e.getReason());
    }

    @Test
    void unionMembersThatPassTheSetOn() {
        assertEquals(List.of("node[\"a\"]", "node[\"b\"]", "way[\"c\"]"), delivered("node[a]; (._; ._; node[b]; ._; ._; way[c];); out;"));
        assertEquals(List.of("node[\"a\"]"), delivered("node[a]; (._; (._; ._;); ._;); out;"));
    }

    /** Was quadratic: 40,000 statements took about 3.3 s on the EDT. */
    @Test
    void manyStatementsAreLinear() {
        StringBuilder q = new StringBuilder();
        for (int i = 0; i < 40_000; i++) {
            q.append("node[k").append(i).append("](1,2,3,4);out;\n");
        }
        long start = System.nanoTime();
        String s = sql(q.toString());
        long ms = (System.nanoTime() - start) / 1_000_000;
        assertTrue(s.contains("(tags ? 'k39999')"), "every statement is translated");
        assertEquals(1, s.split("\nUNION ALL\n").length, "one box, one branch");
        assertTrue(ms < 2_000, "40,000 statements took " + ms + " ms");
        String dup = sql("node[a](1,2,3,4);out;\n".repeat(40_000));
        assertTrue(dup.endsWith("WHERE (tags ? 'a') AND geom && ST_SetSRID(ST_MakeBox2D(ST_MakePoint(2.0000000,1.0000000),"
                + "ST_MakePoint(4.0000000,3.0000000)),4326)"), "identical statements share one predicate");
    }
}
