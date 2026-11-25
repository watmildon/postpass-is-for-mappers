// SPDX-License-Identifier: MIT
package org.openstreetmap.josm.plugins.postpass.io;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URL;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.openstreetmap.josm.data.osm.OsmPrimitiveType;
import org.openstreetmap.josm.data.osm.SimplePrimitiveId;
import org.openstreetmap.josm.plugins.postpass.JosmTestSetup;
import org.openstreetmap.josm.plugins.postpass.gui.PostpassPreferences;
import org.openstreetmap.josm.spi.preferences.Config;

/** Regression tests for the review of M2 and M3. */
class ReviewRegressionTest {
    @RegisterExtension
    static JosmTestSetup josm = new JosmTestSetup();

    @Test
    void overlongNumberRowIsSkipped() throws IOException {
        String json = "{\"result\":[{\"osm_type\":\"N\",\"osm_id\":" + "9".repeat(1200) + "},{\"osm_type\":\"N\",\"osm_id\":5}]}";
        IdResultReader.Result r = IdResultReader.read(json);
        assertEquals(2, r.getRows());
        assertEquals(1, r.getSkipped());
        assertEquals(java.util.List.of(new SimplePrimitiveId(5, OsmPrimitiveType.NODE)), r.getIds());
    }

    @Test
    void deepNestingIsNotJson() {
        String deep = "[".repeat(1100) + "]".repeat(1100);
        PostpassException e = assertThrows(PostpassException.class,
                () -> IdResultReader.read("{\"extra\":" + deep + ",\"result\":[]}"));
        assertEquals(200, e.getStatus());
        PostpassException inRow = assertThrows(PostpassException.class,
                () -> IdResultReader.read("{\"result\":[{\"osm_type\":\"N\",\"osm_id\":1,\"x\":" + deep + "}]}"));
        assertEquals(200, inRow.getStatus());
    }

    @Test
    void missingResultIsAPostpassException() {
        PostpassException e = assertThrows(PostpassException.class,
                () -> IdResultReader.read("{\"postpass_properties\":{},\"features\":[]}"));
        assertEquals("Postpass sent no result list.", e.getMessage());
        assertEquals(200, e.getStatus());
    }

    /** The refusal above the maximum always comes before the 16 MB answer cap could fire. */
    @Test
    void largestAllowedAnswerFitsTheAnswerCap() throws IOException {
        // The longest real row: a relation with the largest possible id, plus line break and comma.
        String longestRow = "{\"osm_type\":\"R\",\"osm_id\":" + Long.MAX_VALUE + "},\n";
        int generousRow = 100;
        assertTrue(longestRow.length() < generousRow, longestRow);
        int header = 200;
        long rows = PostpassPreferences.MAX_MAX + 1L; // the id query's LIMIT max+1
        assertTrue(header + rows * generousRow < PostpassClient.MAX_ANSWER_CHARS,
                "MAX_MAX " + PostpassPreferences.MAX_MAX + " would let an answer reach the 16 MB cap");
        // The preference cannot be set past MAX_MAX either.
        try {
            Config.getPref().putInt(PostpassPreferences.PREF_MAX, PostpassPreferences.MAX_MAX * 10);
            assertEquals(PostpassPreferences.MAX_MAX, PostpassPreferences.max());
        } finally {
            Config.getPref().put(PostpassPreferences.PREF_MAX, null);
        }
    }

    @Test
    void hostWithUnderscoreIsAccepted() throws IOException {
        URL u = PostpassClient.toUrl(PostpassClient.interpreterUrl("http://postpass_api:8080/api/"));
        assertEquals("postpass_api", u.getHost());
        assertEquals(8080, u.getPort());
        assertEquals("/api/interpreter", u.getPath());
    }

    @Test
    void onlyAnExactInterpreterSegmentIsStripped() {
        assertEquals("https://example.org/myinterpreter/interpreter", PostpassClient.interpreterUrl("https://example.org/myinterpreter"));
        assertEquals("https://example.org/interpreter", PostpassClient.interpreterUrl("https://example.org/interpreter"));
        assertEquals("https://example.org/api/interpreter", PostpassClient.interpreterUrl("https://example.org/api/interpreter//"));
    }
}
