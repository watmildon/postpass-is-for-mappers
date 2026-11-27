// SPDX-License-Identifier: MIT
package org.openstreetmap.josm.plugins.postpass.query;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.openstreetmap.josm.data.Bounds;
import org.openstreetmap.josm.plugins.postpass.JosmTestSetup;
import org.openstreetmap.josm.plugins.postpass.overpass.OverpassQl;

/** The pre-flight path for {@code {{geocodeArea:...}}} queries (PLAN.md D18): no network, no download area needed. */
class AreaValidationTest {
    @RegisterExtension
    static JosmTestSetup josm = new JosmTestSetup();

    private static final Bounds AREA = new Bounds(49.0085, 8.403, 49.01, 8.4055, false);
    private static final OverpassQl.Area KA = new OverpassQl.Area('R', 62518, 8.2774334, 48.9404481, 8.5417299, 49.0912838);

    static final String TURBO = "[out:json][timeout:180];\n{{geocodeArea:\"Utah ,United States\"}}->.searchArea;\n// gather results\n(\n"
            + "nwr[\"amenity\"=library](area.searchArea);\n);\nout body;\n>;\nout skel qt;";

    @Test
    void anAreaQueryNeedsNoDownloadArea() {
        assertNull(QueryValidation.problem(TURBO, null), "like a query without any box");
        assertNull(QueryValidation.problem(TURBO, AREA), "a selected area is simply not used");
        assertEquals(List.of("\"Utah ,United States\""), QueryValidation.areaNames(TURBO));
        assertEquals("gather results", QueryValidation.label(TURBO), "the first // comment, as for other queries");
        assertEquals("gather results", new PostpassQuery(TURBO, null, true, false, false, true, true, null).label());
    }

    @Test
    void mixingWithTheDownloadAreaStillNeedsIt() {
        String q = "{{geocodeArea:Karlsruhe}}->.a;\n(node[shop](area.a); way[shop]({{bbox}}););";
        assertEquals("Select a download area first.", QueryValidation.problem(q, null));
        assertNull(QueryValidation.problem(q, AREA));
        String sql = QueryValidation.prepare(q, AREA, Map.of("Karlsruhe", KA)::get);
        assertTrue(sql.contains("ST_MakePoint(8.4030000,49.0085000)") && sql.contains("osm_id = 62518"), sql);
    }

    @Test
    void theQueryIsNeverPreparedWithoutItsAreas() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> QueryValidation.prepare(TURBO, null));
        assertEquals("The areas of this query have not been looked up.", e.getMessage());
        assertThrows(IllegalArgumentException.class, () -> QueryValidation.prepare(TURBO, null, n -> null));
        assertThrows(IllegalArgumentException.class, () -> new PostpassQuery(TURBO, null, false, false, false, false, null).preparedSql());
        String sql = new PostpassQuery("{{geocodeArea:Karlsruhe}};node[shop](area);", null, false, false, false, false, null)
                .preparedSql(Map.of("Karlsruhe", KA)::get);
        assertTrue(sql.startsWith("-- node[\"shop\"](area)\n-- area 1: Karlsruhe = relation 62518\nWITH pp_a1"), sql);
        assertFalse(sql.contains("osm_id = ?") || sql.contains("?bbox"), sql);
    }

    @Test
    void showSqlMarksAreasNotLookedUp() {
        String open = QueryValidation.sqlWithPlaceholders(TURBO);
        assertTrue(open.contains("osm_type = '?' AND osm_id = ?") && open.contains("?bbox of area 1?"), open);
        String known = QueryValidation.sqlWithPlaceholders("{{geocodeArea:Karlsruhe}}->.a; node[a](area.a);", Map.of("Karlsruhe", KA)::get);
        assertTrue(known.contains("osm_id = 62518") && !known.contains("?bbox"), known);
        assertEquals(List.of(), QueryValidation.areaNames("SELECT osm_type, osm_id FROM postpass_point"));
        assertEquals(List.of(), QueryValidation.areaNames("node[a](49,8,49.1,8.1);"));
    }

    @Test
    void refusalsCarryTheirPositionInTheEditor() {
        assertEquals("Overpass QL, line 3, column 8: An area filter cannot be combined with the [bbox:...] setting: Overpass would "
                + "apply both. Remove the setting or the area filter.",
                QueryValidation.problem("[bbox:{{bbox}}];\n{{geocodeArea:Karlsruhe}}->.a;\nnode[a](area.a);", AREA));
        assertEquals("Overpass QL, line 5, column 7: (area) reads the default set, which here holds the result of the statement before "
                + "it, not an area: Overpass would find nothing. Name the area instead: write {{geocodeArea:...}}->.a; and use (area.a).",
                QueryValidation.problem("---\ntitle: x\n---\n{{geocodeArea:Karlsruhe}}; node[a](area);\nway[b](area);", AREA),
                "the Ultra header lines count");
        assertTrue(QueryValidation.problem("{{geocodeBbox:Karlsruhe}}; node[a];", null).startsWith("Overpass QL, line 1, column 1: "
                + "{{geocodeBbox:Karlsruhe}} is not supported"));
    }

    /** Review finding 8, as the Download dialog shows it. */
    @Test
    void anAreaWithoutAQueryAndAnEmptyDefaultSetAreExplained() {
        assertEquals("Overpass QL, line 2, column 1: The query prints no objects: it defines an area ({{geocodeArea:...}}) but has no "
                + "query statement that uses it, such as node[amenity=library](area.searchArea).",
                QueryValidation.problem("{{geocodeArea:Karlsruhe}}->.searchArea;\nout;", null));
        assertEquals("Overpass QL, line 2, column 12: (area) reads the default set, which is empty here: Overpass would find nothing. "
                + "Name the area instead: write {{geocodeArea:...}}->.a; and use (area.a).",
                QueryValidation.problem("{{geocodeArea:Karlsruhe}}->.a;\n._; node[a](area);", null));
    }
}
