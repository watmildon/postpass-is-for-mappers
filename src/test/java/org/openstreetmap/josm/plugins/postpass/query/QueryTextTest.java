// SPDX-License-Identifier: MIT
package org.openstreetmap.josm.plugins.postpass.query;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.openstreetmap.josm.plugins.postpass.JosmTestSetup;

/** Clean-up of pasted query text, labels and the default query. */
class QueryTextTest {
    @RegisterExtension
    static JosmTestSetup josm = new JosmTestSetup();

    private static final String BODY = "SELECT osm_type, osm_id FROM postpass_point\nWHERE tags ? 'amenity' AND geom && {{bbox}}";

    @Test
    void stripsTurboHeaderLine() {
        String pasted = "{{data:sql,server=https://postpass.geofabrik.de/api/}}\n" + BODY;
        assertEquals(BODY, QueryText.normalise(pasted));
        assertEquals(BODY, QueryText.normalise("{{data:sql}}\r\n" + BODY));
        assertEquals(BODY, QueryText.normalise("{{data:sql,server=https://postpass.geofabrik.de/api/,geojson=false}}\n" + BODY));
    }

    @Test
    void stripsUltraFrontMatter() {
        String pasted = "---\ntype: postpass\nserver: https://postpass.geofabrik.de/api/0.2/interpreter\n---\n" + BODY;
        assertEquals(BODY, QueryText.normalise(pasted));
        assertEquals(BODY, QueryText.normalise("---\r\ntype: postpass\r\n---\r\n" + BODY));
    }

    @Test
    void keepsQueriesWithoutHeader() {
        assertEquals(BODY, QueryText.stripHeader(BODY));
        // A comment line of dashes is SQL, not front matter, unless a closing line follows.
        String dashes = "---\n" + BODY;
        assertEquals(dashes, QueryText.stripHeader(dashes));
        // A Turbo header later in the text is not a header.
        String later = BODY + "\n{{data:sql}}";
        assertEquals(later, QueryText.stripHeader(later));
    }

    @Test
    void stripsTrailingSemicolonsAndWhitespace() {
        assertEquals(BODY, QueryText.normalise("  \n" + BODY + ";  \n\n"));
        assertEquals(BODY, QueryText.normalise(BODY + " ; ;\t"));
        assertEquals(BODY, QueryText.normalise(BODY + "\n;\n"));
        assertEquals("SELECT 1", QueryText.normalise("SELECT 1;"));
    }

    @Test
    void stripsSemicolonBeforeTrailingComment() {
        assertEquals(BODY + " -- done", QueryText.normalise(BODY + "; -- done"));
        assertEquals(BODY + "\n-- the end\n-- really", QueryText.normalise(BODY + ";\n-- the end\n-- really\n"));
        assertEquals(BODY + "\n -- end", QueryText.normalise(BODY + "\n; -- end"));
    }

    @Test
    void keepsSemicolonsAndDashesInsideStrings() {
        String q = "SELECT osm_type, osm_id FROM postpass_point WHERE tags->>'name' = 'a;b -- c;'";
        assertEquals(q, QueryText.normalise(q));
        assertEquals(q, QueryText.normalise(q + ";"));
    }

    @Test
    void labelFromFirstCommentLine() {
        assertEquals("Objects with a fixme tag in the selected area", QueryText.label(QueryText.DEFAULT_QUERY));
        assertEquals("benches", QueryText.label("{{data:sql}}\n--\n--   benches  \nSELECT 1"));
        assertEquals("second", QueryText.label("SELECT osm_type, osm_id -- not a comment line\nFROM x\n-- second"));
    }

    @Test
    void labelFromTruncatedSql() {
        String q = "SELECT   osm_type,\n  osm_id\nFROM postpass_pointlinepolygon WHERE tags ? 'fixme';";
        assertEquals("SELECT osm_type, osm_id FROM postpass_po", QueryText.label(q));
        assertEquals(QueryText.LABEL_LENGTH, QueryText.label(q).length());
        assertEquals("SELECT 1", QueryText.label("SELECT 1;"));
    }

    @Test
    void commentOnlyQueryIsEmpty() {
        assertTrue(QueryText.isEmpty(""));
        assertTrue(QueryText.isEmpty(null));
        assertTrue(QueryText.isEmpty("  \n\t"));
        assertTrue(QueryText.isEmpty("-- nothing here\n  -- or here\n"));
        assertTrue(QueryText.isEmpty("/* block\ncomment */\n;"));
        assertTrue(QueryText.isEmpty("{{data:sql,server=https://postpass.geofabrik.de/api/}}\n-- only a comment"));
        assertFalse(QueryText.isEmpty("-- a comment\nSELECT 1"));
        assertFalse(QueryText.isEmpty(BODY));
    }

    @Test
    void defaultQueryHasTheRequiredShape() {
        String q = QueryText.DEFAULT_QUERY;
        assertTrue(q.contains("{{bbox}}"), q);
        assertTrue(q.contains("osm_type"), q);
        assertTrue(q.contains("osm_id"), q);
        assertFalse(q.strip().endsWith(";"), q);
        assertEquals(q, QueryText.normalise(q), "the default query needs no clean-up");
    }

    @Test
    void findsPlaceholders() {
        assertTrue(QueryText.hasPlaceholder(BODY));
        assertFalse(QueryText.hasPlaceholder("SELECT 1"));
        assertFalse(QueryText.hasPlaceholder(null));
        assertEquals(List.of("{{wsen}}", "{{foo}}"), QueryText.placeholders("ST_MakeEnvelope({{wsen}},4326) {{foo}}"));
    }
}
