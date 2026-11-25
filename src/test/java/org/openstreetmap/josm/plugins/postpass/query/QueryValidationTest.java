// SPDX-License-Identifier: MIT
package org.openstreetmap.josm.plugins.postpass.query;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.openstreetmap.josm.data.Bounds;
import org.openstreetmap.josm.plugins.postpass.JosmTestSetup;

/** The pre-flight checks behind the Download dialog's checkDownload. */
class QueryValidationTest {
    @RegisterExtension
    static JosmTestSetup josm = new JosmTestSetup();

    private static final Bounds AREA = new Bounds(49.0085, 8.403, 49.01, 8.4055, false);
    private static final String WITH_PLACEHOLDER = "SELECT osm_type, osm_id FROM postpass_point WHERE geom && {{bbox}}";
    private static final String WITHOUT_PLACEHOLDER = "SELECT osm_type, osm_id FROM postpass_point WHERE tags @> '{\"ref\":\"15398\"}'";

    @Test
    void boundsAndPlaceholder() {
        assertNull(QueryValidation.problem(WITH_PLACEHOLDER, AREA));
        assertFalse(QueryValidation.prepare(WITH_PLACEHOLDER, AREA).contains("{{"));
    }

    @Test
    void boundsWithoutPlaceholder() {
        assertNull(QueryValidation.problem(WITHOUT_PLACEHOLDER, AREA));
        assertEquals(WITHOUT_PLACEHOLDER, QueryValidation.prepare(WITHOUT_PLACEHOLDER, AREA));
    }

    @Test
    void noBoundsWithPlaceholder() {
        assertEquals("Select a download area first.", QueryValidation.problem(WITH_PLACEHOLDER, null));
        assertThrows(IllegalArgumentException.class, () -> QueryValidation.prepare(WITH_PLACEHOLDER, null));
    }

    @Test
    void noBoundsWithoutPlaceholder() {
        assertNull(QueryValidation.problem(WITHOUT_PLACEHOLDER, null), "a worldwide query needs no area");
        assertEquals(WITHOUT_PLACEHOLDER, QueryValidation.prepare(WITHOUT_PLACEHOLDER, null));
    }

    @Test
    void emptyQueriesAreRejected() {
        for (String q : new String[] {"", "   ", ";", "-- just a comment", "{{data:sql,server=https://postpass.geofabrik.de/api/}}\n"}) {
            assertEquals("The query is empty.", QueryValidation.problem(q, AREA), q);
            assertEquals("The query is empty.", QueryValidation.problem(q, null), q);
        }
    }

    @Test
    void antimeridianAndUnknownPlaceholders() {
        Bounds fiji = new Bounds(-20, 177, -15, -178, false);
        assertTrue(QueryValidation.problem(WITH_PLACEHOLDER, fiji).contains("180th meridian"));
        assertNull(QueryValidation.problem(WITHOUT_PLACEHOLDER, fiji), "the area does not matter without placeholders");
        assertEquals("Unknown placeholder {{center}}", QueryValidation.problem("SELECT {{center}}", AREA));
        assertEquals("Unknown placeholder {{center}}", QueryValidation.problem("SELECT {{center}}", null),
                "an unknown placeholder is reported before the missing area");
    }

    @Test
    void preparationRunsInOrder() {
        String pasted = "{{data:sql,server=https://postpass.geofabrik.de/api/}}\n"
                + "SELECT osm_type, osm_id FROM postpass_point WHERE geom && ST_MakeEnvelope({{wsen}},4326);\n";
        assertEquals("SELECT osm_type, osm_id FROM postpass_point WHERE geom && ST_MakeEnvelope(8.4030000,49.0085000,8.4055000,49.0100000,4326)",
                QueryValidation.prepare(pasted, AREA));
    }

    @Test
    void postpassQueryDelegatesAndCopiesBounds() {
        Bounds area = new Bounds(49.0085, 8.403, 49.01, 8.4055, false);
        PostpassQuery q = new PostpassQuery(QueryText.DEFAULT_QUERY, area, true, false, true, false, null);
        area.extend(50, 9);
        assertEquals(49.01, q.getBounds().getMaxLat(), "later changes to the caller's bounds do not leak in");
        q.getBounds().extend(60, 10);
        assertEquals(49.01, q.getBounds().getMaxLat(), "changes to a returned copy do not leak in");
        assertNull(q.problem());
        assertTrue(q.preparedSql().contains("ST_MakePoint(8.4030000,49.0085000)"), q.preparedSql());
        assertEquals("Objects with a fixme tag in the selected area", q.label());
        assertTrue(q.isNewLayer());
        assertFalse(q.isZoom());
        assertTrue(q.isReferrers());
        assertFalse(q.isFullRelations());
        assertNull(q.getOnSuccess());
        assertEquals("Select a download area first.", new PostpassQuery(QueryText.DEFAULT_QUERY, null, false, false, false, false, null).problem());
    }
}
