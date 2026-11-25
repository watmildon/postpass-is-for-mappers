// SPDX-License-Identifier: MIT
package org.openstreetmap.josm.plugins.postpass.query;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.LogRecord;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.openstreetmap.josm.data.Bounds;
import org.openstreetmap.josm.plugins.postpass.JosmTestSetup;
import org.openstreetmap.josm.tools.Logging;

/** Regression tests for the review of M1: the SQL scanner, front matter, labels and logging. */
class QueryTextReviewTest {
    @RegisterExtension
    static JosmTestSetup josm = new JosmTestSetup();

    @Test
    void semicolonBeforeBlockComment() {
        assertEquals("SELECT 1 /* end */", QueryText.normalise("SELECT 1; /* end */"));
        assertEquals("SELECT 1\n/* note\n   more */", QueryText.normalise("SELECT 1;\n/* note\n   more */"));
        assertEquals("SELECT 1 /* a -- b */", QueryText.normalise("SELECT 1 /* a -- b */;"));
        assertEquals("SELECT 1 /* a /* nested */ ; */", QueryText.normalise("SELECT 1 /* a /* nested */ ; */;"));
    }

    @Test
    void semicolonsInsideLiteralsStay() {
        String escaped = "SELECT osm_type, osm_id FROM postpass_point WHERE tags->>'name' = E'it\\'s; -- x'";
        assertEquals(escaped, QueryText.normalise(escaped));
        assertEquals(escaped, QueryText.normalise(escaped + ";"));
        String dollar = "SELECT osm_type, osm_id FROM postpass_point WHERE tags->>'name' = $$a; -- b$$";
        assertEquals(dollar, QueryText.normalise(dollar));
        assertEquals(dollar, QueryText.normalise(dollar + " ;"));
        String tagged = "SELECT $q$x;$q$ AS v, \"odd;name\" AS w, 'it''s; ok' AS z";
        assertEquals(tagged, QueryText.normalise(tagged + ";\n"));
        // $1 is a parameter, not a dollar quote; the semicolon after it is trailing.
        assertEquals("SELECT $1", QueryText.normalise("SELECT $1;"));
    }

    @Test
    void unusualCharactersArePreservedExactly() {
        String q = "SELECT osm_type, osm_id FROM t WHERE tags->>'a' = 'x y\u0085z\fw\u000Bv\rq'\r\n  AND true";
        assertEquals(q, QueryText.normalise(q));
        assertEquals(q, QueryText.normalise(q + ";\r\n"));
        assertEquals(q, QueryText.stripTrailingSemicolons(q));
    }

    @Test
    void toggleIdiomIsNotEmpty() {
        assertFalse(QueryText.isEmpty("-- /*\nSELECT osm_type, osm_id FROM postpass_point\n-- */"));
        assertTrue(QueryText.isEmpty("/* -- */ ; /* a /* b */ c */"));
        assertFalse(QueryText.isEmpty("'just a literal'"));
    }

    @Test
    void frontMatterMustLookLikeYaml() {
        String sql = "---\nSELECT osm_type, osm_id FROM t\n---\nWHERE true";
        assertEquals(sql, QueryText.stripHeader(sql));
        assertEquals("SELECT 1", QueryText.stripHeader("---\n# a comment\n\ntype: postpass\n  server: x\n---\nSELECT 1"));
    }

    @Test
    void commentLabelsAreCapped() {
        String emoji = new String(Character.toChars(0x1F600)); // a surrogate pair
        String longComment = "-- " + "x".repeat(100) + "\nSELECT 1";
        assertEquals("x".repeat(80), QueryText.label(longComment), "comment labels stop at 80 characters");
        String pair = "-- " + "a".repeat(79) + emoji + " more\nSELECT 1";
        String label = QueryText.label(pair);
        assertEquals("a".repeat(79), label, "the emoji's surrogate pair is not cut in half");
        String sqlPair = "SELECT '" + "b".repeat(31) + emoji + "'";
        String sqlLabel = QueryText.label(sqlPair);
        assertFalse(Character.isHighSurrogate(sqlLabel.charAt(sqlLabel.length() - 1)), sqlLabel);
    }

    @Test
    void preparingDoesNotLogTheIgnoredServer() {
        List<LogRecord> records = new CopyOnWriteArrayList<>();
        Handler h = new Handler() {
            @Override
            public void publish(LogRecord r) {
                records.add(r);
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        Logging.getLogger().addHandler(h);
        try {
            String pasted = "{{data:sql,server=https://postpass.geofabrik.de/api/}}\nSELECT osm_type, osm_id FROM t WHERE geom && {{bbox}}";
            Bounds b = new Bounds(1, 2, 3, 4, false);
            QueryValidation.problem(pasted, b);
            QueryValidation.prepare(pasted, b);
            QueryText.label(pasted);
            assertEquals(0, records.stream().filter(r -> String.valueOf(r.getMessage()).contains("server")).count(),
                    "the task logs it once per download, not every check");
            assertTrue(QueryText.namesServer(pasted));
            assertTrue(QueryText.namesServer("---\ntype: postpass\nserver: https://x/\n---\nSELECT 1"));
            assertFalse(QueryText.namesServer("{{data:sql,geojson=false}}\nSELECT 1"));
            assertFalse(QueryText.namesServer("SELECT 1 -- server=x"));
        } finally {
            Logging.getLogger().removeHandler(h);
        }
    }
}
