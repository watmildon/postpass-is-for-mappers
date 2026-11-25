// SPDX-License-Identifier: MIT
package org.openstreetmap.josm.plugins.postpass.query;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.openstreetmap.josm.plugins.postpass.JosmTestSetup;

/** Regression tests for the second review of the query clean-up. */
class QueryTextFinalReviewTest {
    @RegisterExtension
    static JosmTestSetup josm = new JosmTestSetup();

    private static final char NBSP = 0x00A0;
    private static final char BOM = 0xFEFF;
    private static final char ZWSP = 0x200B;

    @Test
    void frontMatterMayHoldYamlLists() {
        assertEquals("SELECT 1", QueryText.stripHeader("---\ntype: postpass\nstyle:\n  - a\n---\nSELECT 1"));
        assertEquals("SELECT 1", QueryText.stripHeader("---\ntags:\n- a\n- b: c\n---\nSELECT 1"));
        // A '-' that does not start a list item is still not YAML.
        String sql = "---\n-1 AS x\n---\nSELECT 1";
        assertEquals(sql, QueryText.stripHeader(sql));
    }

    @Test
    void invisibleCharactersInCodeBecomeSpaces() {
        String pasted = BOM + "SELECT" + NBSP + "osm_type," + ZWSP + "osm_id FROM postpass_point" + NBSP;
        assertEquals("SELECT osm_type, osm_id FROM postpass_point", QueryText.normalise(pasted));
    }

    @Test
    void invisibleCharactersInsideLiteralsAndCommentsStay() {
        String q = "SELECT osm_type, osm_id FROM t WHERE tags->>'name' = 'a" + NBSP + "b" + ZWSP + "' AND \"x" + BOM
                + "\" = $$" + NBSP + "$$ -- note" + NBSP + "here";
        assertEquals(q, QueryText.normalise(q));
        assertEquals("SELECT 1 /*" + NBSP + "*/", QueryText.normalise("SELECT" + NBSP + "1 /*" + NBSP + "*/"));
    }

    @Test
    void onlyInvisibleCharactersIsEmpty() {
        assertTrue(QueryText.isEmpty("" + NBSP + BOM + ZWSP + "\n" + NBSP));
        assertEquals("The query is empty.", QueryValidation.problem("" + BOM + ZWSP + ";" + NBSP, null));
        assertFalse(QueryText.isEmpty("'" + NBSP + "'"), "a literal is code even if it looks blank");
    }

    @Test
    void placeholdersNeverSpanLines() {
        assertFalse(QueryText.hasPlaceholder("{{a\n<html><b>b</b>}}"));
        assertFalse(QueryText.hasPlaceholder("{{a\r\nb}}"));
        assertFalse(QueryText.hasPlaceholder("{{a" + (char) 0x2028 + "b}}"));
        String problem = QueryValidation.problem("SELECT {{x}} {{a\n<html><b>b</b>}}", null);
        assertEquals("Unknown placeholder {{x}}", problem);
        assertFalse(problem.contains("\n"));
    }

    @Test
    void commentLabelsKeepUpToEightyCharacters() {
        assertEquals("Objects with a fixme tag in the selected area", QueryText.label(QueryText.DEFAULT_QUERY));
        assertEquals("SELECT osm_type, osm_id FROM postpass_po",
                QueryText.label("SELECT osm_type, osm_id FROM postpass_pointlinepolygon"), "the SQL fallback stays at 40");
    }
}
