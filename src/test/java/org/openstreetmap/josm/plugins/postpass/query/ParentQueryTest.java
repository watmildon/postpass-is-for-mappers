// SPDX-License-Identifier: MIT
package org.openstreetmap.josm.plugins.postpass.query;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import jakarta.json.JsonArray;
import jakarta.json.JsonObject;
import jakarta.json.JsonReader;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.openstreetmap.josm.data.osm.OsmPrimitiveType;
import org.openstreetmap.josm.data.osm.PrimitiveId;
import org.openstreetmap.josm.data.osm.SimplePrimitiveId;
import org.openstreetmap.josm.plugins.postpass.JosmTestSetup;
import org.openstreetmap.josm.plugins.postpass.JsonSupport;
import org.openstreetmap.josm.plugins.postpass.io.IdResultReader;

/** The parent-relation query (PLAN.md D16), against the requests recorded in spike S2. */
class ParentQueryTest {
    @RegisterExtension
    static JosmTestSetup josm = new JosmTestSetup();

    private static String text(String name) throws IOException {
        try (InputStream in = JosmTestSetup.resource("postpass/parents/" + name)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static PrimitiveId n(long id) {
        return new SimplePrimitiveId(id, OsmPrimitiveType.NODE);
    }

    private static PrimitiveId w(long id) {
        return new SimplePrimitiveId(id, OsmPrimitiveType.WAY);
    }

    private static PrimitiveId r(long id) {
        return new SimplePrimitiveId(id, OsmPrimitiveType.RELATION);
    }

    @Test
    void exactSqlForMixedList() {
        assertEquals("SELECT 'R' AS osm_type, id AS osm_id FROM planet_osm_rels"
                + " WHERE planet_osm_member_ids(members, 'N'::character(1)) && ARRAY[5,3]::bigint[]\n"
                + "UNION ALL\n"
                + "SELECT 'R' AS osm_type, id AS osm_id FROM planet_osm_rels"
                + " WHERE planet_osm_member_ids(members, 'W'::character(1)) && ARRAY[7,2147483648]::bigint[]\n"
                + "LIMIT 20002",
                ParentQuery.build(List.of(w(7), n(5), r(9), n(3), w(2147483648L), n(5)), 10_000));
    }

    @Test
    void typesWithoutIdsAreLeftOut() {
        assertEquals("SELECT 'R' AS osm_type, id AS osm_id FROM planet_osm_rels"
                + " WHERE planet_osm_member_ids(members, 'W'::character(1)) && ARRAY[1]::bigint[]\nLIMIT 6",
                ParentQuery.build(List.of(w(1)), 2));
        assertEquals("SELECT 'R' AS osm_type, id AS osm_id FROM planet_osm_rels"
                + " WHERE planet_osm_member_ids(members, 'N'::character(1)) && ARRAY[1]::bigint[]\nLIMIT 6",
                ParentQuery.build(List.of(n(1)), 2));
        assertNull(ParentQuery.build(List.of(r(1), r(2)), 10), "relations are not looked up as members");
        assertNull(ParentQuery.build(List.of(), 10));
    }

    @Test
    void orderIsTheAnswerOrderPerType() {
        String a = ParentQuery.build(List.of(n(3), w(2), n(1), w(1)), 5);
        String b = ParentQuery.build(List.of(w(2), n(3), w(1), n(1), n(3)), 5);
        assertEquals(a, b, "only the order within a type matters, and duplicates are dropped");
        assertEquals(true, a.contains("ARRAY[3,1]") && a.contains("ARRAY[2,1]"), a);
    }

    /** The plugin builds byte for byte the request recorded live for about 900 ids. */
    @Test
    void matchesRecordedThousandIdRequest() throws IOException {
        IdResultReader.Result ids = IdResultReader.read(text("06-thousand-ids.json"));
        assertEquals(908, ids.getIds().size());
        // Recorded with LIMIT 10001, before the limit became 2 * (max + 1), which is always even:
        // everything up to the LIMIT line is compared byte for byte, the LIMIT line on its own.
        String built = ParentQuery.build(ids.getIds(), 10_000);
        assertEquals(withoutLimit(text("08-run-nw-thousand.sql")), withoutLimit(built));
        assertTrue(built.endsWith("\nLIMIT 20002"), built.substring(built.lastIndexOf('\n')));
        assertEquals(text("10-run-nw-thousand-limit50.sql"), ParentQuery.build(ids.getIds(), 24));
    }

    /** The SQL without its last line ({@code LIMIT n}). */
    private static String withoutLimit(String sql) {
        int i = sql.lastIndexOf("\nLIMIT ");
        return sql.substring(0, i);
    }

    /** ...and the one for the few dozen ids of the S1 answers (their relations are not sent). */
    @Test
    void matchesRecordedDozenIdRequest() throws IOException {
        List<PrimitiveId> ids = new ArrayList<>();
        try (JsonReader reader = JsonSupport.JSON.createReader(new java.io.StringReader(text("input-ids-from-s1-fixtures.json")))) {
            JsonObject o = reader.readObject();
            for (String t : new String[] {"N", "W", "R"}) {
                JsonArray a = o.getJsonArray(t);
                for (int i = 0; i < a.size(); i++) {
                    long id = a.getJsonNumber(i).longValue();
                    ids.add("N".equals(t) ? n(id) : "W".equals(t) ? w(id) : r(id));
                }
            }
        }
        String built = ParentQuery.build(ids, 10_000);
        assertEquals(withoutLimit(text("05-run-nw-dozens.sql")), withoutLimit(built), "recorded with LIMIT 10001");
        assertTrue(built.endsWith("\nLIMIT 20002"));
    }

    /** Each relation comes back at most twice, so the limit is 2 * (max + 1) rows. */
    @Test
    void limitAllowsTwoRowsPerRelation() {
        assertTrue(ParentQuery.build(List.of(n(1), w(2)), 30).endsWith("\nLIMIT 62"));
        assertTrue(ParentQuery.build(List.of(n(1)), Integer.MAX_VALUE).endsWith("\nLIMIT 4294967296"), "no int overflow");
    }

    @Test
    void parentAnswersRead() throws IOException {
        IdResultReader.Result many = IdResultReader.read(text("08-run-nw-thousand.json"));
        assertEquals(119, many.getRows(), "a relation with several matching members comes back once per member type match");
        assertEquals(108, many.getIds().size());
        assertEquals(true, many.getIds().stream().allMatch(id -> id.getType() == OsmPrimitiveType.RELATION));
        assertEquals(r(140104), many.getIds().get(0));
        assertEquals(50, IdResultReader.read(text("10-run-nw-thousand-limit50.json")).getRows());
        assertEquals(0, IdResultReader.read(text("05-run-nw-dozens.json")).getRows());
    }
}
