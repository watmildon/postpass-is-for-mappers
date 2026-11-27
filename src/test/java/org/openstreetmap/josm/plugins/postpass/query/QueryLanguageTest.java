// SPDX-License-Identifier: MIT
package org.openstreetmap.josm.plugins.postpass.query;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.openstreetmap.josm.plugins.postpass.query.QueryLanguage.OVERPASS_QL;
import static org.openstreetmap.josm.plugins.postpass.query.QueryLanguage.SQL;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.openstreetmap.josm.data.Bounds;
import org.openstreetmap.josm.plugins.postpass.JosmTestSetup;

/** Telling SQL from Overpass QL, and the Overpass QL path through the pre-flight checks. */
class QueryLanguageTest {
    @RegisterExtension
    static JosmTestSetup josm = new JosmTestSetup();

    private static final Bounds AREA = new Bounds(49.0085, 8.403, 49.01, 8.4055, false);

    @Test
    void sqlStarts() {
        for (String q : new String[] {"SELECT 1", "select osm_type", "  WITH x AS (SELECT 1) SELECT * FROM x", "VALUES ('N', 1)",
            "TABLE postpass_point", "(SELECT 1) UNION (SELECT 2)", "((\n select 1))", "-- label\nSELECT 1", "/* c */ SELECT 1",
            "// c\nSELECT 1", "\uFEFF\u00A0SELECT 1", "{{data:sql,server=x}}\nSELECT 1", "---\ntype: postpass\n---\nSELECT 1",
            QueryText.DEFAULT_QUERY, "Select\t1", "", "   ", "-- only a comment"}) {
            assertEquals(SQL, QueryLanguage.detect(q), q);
        }
    }

    @Test
    void overpassStarts() {
        for (String q : new String[] {"node[amenity=cafe];out;", "[out:json];nwr[shop];out;", "(node[a];way[a];);out;", "( node[a]; );",
            "// cafes\nnode[amenity=cafe];", "/* x */ way[highway];", "rel[type=route];", "nwr[name=SELECT];", "selection[a];",
            "SELECTED", "{{geocodeArea:x}}->.a;", "area[name=x];", ".a out;", "-- sql comment then\nnode[a];"}) {
            assertEquals(OVERPASS_QL, QueryLanguage.detect(q), q);
        }
    }

    @Test
    void blank() {
        assertTrue(QueryLanguage.isBlank("// only\n/* comments */ -- here"));
        assertFalse(QueryLanguage.isBlank("node[a];"));
        assertFalse(QueryLanguage.isBlank("("));
    }

    @Test
    void overpassGoesThroughTheSamePreflight() {
        String q = "[out:xml][timeout:25];\nnode[amenity=cafe]({{bbox}});\nout meta;";
        assertNull(QueryValidation.problem(q, AREA));
        String sql = QueryValidation.prepare(q, AREA);
        assertEquals("-- node[\"amenity\"=\"cafe\"](bbox)\nSELECT osm_type, osm_id FROM postpass_point WHERE "
                + "(tags @> '{\"amenity\":\"cafe\"}'::jsonb) AND geom && ST_SetSRID(ST_MakeBox2D(ST_MakePoint(8.4030000,49.0085000),"
                + "ST_MakePoint(8.4055000,49.0100000)),4326)", sql);
        assertEquals("Select a download area first.", QueryValidation.problem(q, null));
        assertTrue(QueryValidation.problem(q, new Bounds(-20, 177, -15, -178, false)).contains("180th meridian"));
        assertNull(QueryValidation.problem("node[amenity=cafe];out;", null), "no box anywhere: a planet-wide query needs no area");
        assertEquals("The query is empty.", QueryValidation.problem("// nothing here\n", AREA));
        assertEquals("node[\"amenity\"=\"cafe\"](bbox)", QueryValidation.label(q));
        assertEquals("node[\"amenity\"=\"cafe\"](bbox)", new PostpassQuery(q, AREA, true, false, false, true, true, null).label());
    }

    @Test
    void translationErrorsAreProblems() {
        String p = QueryValidation.problem("node[amenity=cafe](around:100,49,8);out;", AREA);
        assertEquals("Overpass QL, line 1, column 20: (around:...) is not supported. Use a bounding box.", p);
        assertEquals("node[amenity=cafe](around:100,49,8);out",
                QueryValidation.label("node[amenity=cafe](around:100,49,8);out;"), "a label even for a query that cannot be sent");
    }

    @Test
    void nestedCommentsFollowEachLanguage() {
        String sql = "/* a /* b */ c */ SELECT osm_type, osm_id FROM postpass_point WHERE tags ? 'x'";
        assertEquals(SQL, QueryLanguage.detect(sql), "PostgreSQL comments nest");
        assertNull(QueryValidation.problem(sql, AREA));
        assertEquals(SQL, QueryLanguage.detect("(/* a /* b */ c */ (WITH x AS (SELECT 1) SELECT 'N', 1))"));
        String oql = "/* see /* below */ node[a](49,8,49.1,8.1);";
        assertEquals(OVERPASS_QL, QueryLanguage.detect(oql), "Overpass QL comments end at the first */");
        assertNull(QueryValidation.problem(oql, AREA), "not reported as empty");
        assertTrue(QueryValidation.prepare(oql, AREA).contains("FROM postpass_point WHERE (tags ? 'a')"));
        assertEquals("The query is empty.", QueryValidation.problem("/* see /* below */ ;", AREA));        assertTrue(QueryLanguage.isBlank("/* a /* b */ c */"));
    }

    @Test
    void errorPositionsCountTheHeaderLines() {
        String front = "---\ntype: postpass\n---\nnode[amenity=cafe](around:100,49,8);";
        assertEquals("Overpass QL, line 4, column 20: (around:...) is not supported. Use a bounding box.", QueryValidation.problem(front, AREA));
        String crlf = "\r\n---\r\ntitle: x\r\n---\r\n\r\nnode[a]\r\n  (around:1,2,3);";
        assertEquals("Overpass QL, line 7, column 4: (around:...) is not supported. Use a bounding box.", QueryValidation.problem(crlf, AREA));
        String turbo = "{{data:sql,server=https://postpass.geofabrik.de/api/}}\nnode[a](poly:\"1 2 3\");";
        assertEquals("Overpass QL, line 2, column 9: (poly:...) is not supported. Use a bounding box.", QueryValidation.problem(turbo, AREA));
        assertEquals("node[\"a\"]", QueryValidation.label("---\ntitle: x\n---\nnode[a];"), "the header leaves no trace in the label");
        assertEquals(QueryValidation.sqlWithPlaceholders("node[a];"), QueryValidation.sqlWithPlaceholders("---\ntitle: x\n---\nnode[a];"));
    }

    @Test
    void sqlCommentAboveOverpass() {
        assertEquals("Overpass QL, line 1, column 1: -- starts a comment in SQL, not in Overpass QL. Use // for a comment in Overpass QL "
                + "(an SQL query starts with SELECT, WITH, VALUES or TABLE).", QueryValidation.problem("-- cafes\nnode[amenity=cafe];", AREA));
    }

    @Test
    void repeatedChecksGiveTheSameAnswers() {
        String bad = "node[a](around:1,2,3);";
        String first = QueryValidation.problem(bad, AREA);
        assertEquals(first, QueryValidation.problem(bad, AREA));
        assertEquals(first, QueryValidation.problem(bad, null));
        String good = "node[a]({{bbox}});";
        assertNull(QueryValidation.problem(good, AREA));
        assertEquals("node[\"a\"](bbox)", QueryValidation.label(good));
        assertEquals("Select a download area first.", QueryValidation.problem(good, null));
        assertTrue(QueryValidation.prepare(good, AREA).contains("ST_MakePoint(8.4030000,49.0085000)"));
        assertEquals(first, QueryValidation.problem(bad, AREA), "and back");
        assertEquals("The query is empty.", QueryValidation.problem(";", AREA));
        assertEquals("The query is empty.", QueryValidation.problem(";", AREA));
    }

    @Test
    void editorStartsWithAnOverpassQueryThatTranslates() {
        String q = QueryText.DEFAULT_OVERPASS_QUERY;
        assertEquals(OVERPASS_QL, QueryLanguage.detect(q));
        assertNull(QueryValidation.problem(q, AREA));
        assertEquals("Select a download area first.", QueryValidation.problem(q, null));
        assertEquals("Objects with a fixme tag in the selected area", QueryValidation.label(q));
        assertTrue(QueryValidation.prepare(q, AREA).contains("ST_MakePoint(8.4030000,49.0085000)"));
    }

    @Test
    void sqlIsUnchanged() {
        String sql = "SELECT osm_type, osm_id FROM postpass_point WHERE geom && {{bbox}};";
        assertEquals("SELECT osm_type, osm_id FROM postpass_point WHERE geom && {{bbox}}", QueryValidation.sqlWithPlaceholders(sql));
        assertEquals(QueryText.label(QueryText.DEFAULT_QUERY), QueryValidation.label(QueryText.DEFAULT_QUERY));
    }

    /** The mailbox example of the wiki's "Overpass API by Example", with its MapCSS block. */
    @Test
    void turboStyleBlockDoesNotChangeTheQuery() {
        String plain = "node[amenity=post_box]\n  ({{bbox}});\nout;";
        String styled = plain + "\n{{style:\nnode\n{ color:red; fill-color: red;}\nnode[collection_times]\n"
                + "{ color:green; fill-color:green; }\n}}";
        assertEquals(QueryLanguage.OVERPASS_QL, QueryLanguage.detect(styled));
        assertNull(QueryValidation.problem(styled, AREA));
        assertEquals(QueryValidation.prepare(plain, AREA), QueryValidation.prepare(styled, AREA));
        assertEquals(QueryValidation.label(plain), QueryValidation.label(styled));
        assertEquals("The query is empty.", QueryValidation.problem("{{style: node { color:red; } }}", AREA));
    }
}
