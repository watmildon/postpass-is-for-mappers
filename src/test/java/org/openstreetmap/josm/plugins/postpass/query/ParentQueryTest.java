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
                + " WHERE planet_osm_member_ids(members, 'N'::character(1)) && (SELECT ARRAY[5,3]::bigint[])\n"
                + "UNION ALL\n"
                + "SELECT 'R' AS osm_type, id AS osm_id FROM planet_osm_rels"
                + " WHERE planet_osm_member_ids(members, 'W'::character(1)) && (SELECT ARRAY[7,2147483648]::bigint[])\n"
                + "LIMIT 20002",
                ParentQuery.build(List.of(w(7), n(5), r(9), n(3), w(2147483648L), n(5)), 10_000));
    }

    /** A type without ids gets no branch; a single id, which cannot be split, is sent in both branches. */
    @Test
    void typesWithoutIdsAreLeftOut() {
        String w1 = "SELECT 'R' AS osm_type, id AS osm_id FROM planet_osm_rels"
                + " WHERE planet_osm_member_ids(members, 'W'::character(1)) && (SELECT ARRAY[1]::bigint[])";
        assertEquals(w1 + "\nUNION ALL\n" + w1 + "\nLIMIT 6", ParentQuery.build(List.of(w(1)), 2));
        String n1 = "SELECT 'R' AS osm_type, id AS osm_id FROM planet_osm_rels"
                + " WHERE planet_osm_member_ids(members, 'N'::character(1)) && (SELECT ARRAY[1]::bigint[])";
        assertEquals(n1 + "\nUNION ALL\n" + n1 + "\nLIMIT 6", ParentQuery.build(List.of(n(1)), 2));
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

    /**
     * The plugin builds the request recorded live for about 900 ids, with each array in a sub-select.
     * The recording (S2) was sent in the earlier literal form, {@code && ARRAY[...]::bigint[]}; the
     * plugin now sends the same two branches with the same ids in the same order, each array as
     * {@code && (SELECT ARRAY[...]::bigint[])} (S3). Only that wrapping is applied to the recorded
     * text before comparing; the recording itself is unchanged.
     */
    @Test
    void matchesRecordedThousandIdRequestWithSubSelects() throws IOException {
        IdResultReader.Result ids = IdResultReader.read(text("06-thousand-ids.json"));
        assertEquals(908, ids.getIds().size());
        // Recorded with LIMIT 10001, before the limit became 2 * (max + 1), which is always even:
        // everything up to the LIMIT line is compared byte for byte, the LIMIT line on its own.
        String built = ParentQuery.build(ids.getIds(), 10_000);
        assertEquals(asSubSelects(withoutLimit(text("08-run-nw-thousand.sql"))), withoutLimit(built));
        assertTrue(built.endsWith("\nLIMIT 20002"), built.substring(built.lastIndexOf('\n')));
        assertEquals(asSubSelects(text("10-run-nw-thousand-limit50.sql")), ParentQuery.build(ids.getIds(), 24));
    }

    /**
     * A recorded S2 request (two literal-array branches) with each array wrapped in a sub-select,
     * the only difference to what the plugin sends now.
     */
    private static String asSubSelects(String recorded) {
        assertEquals(2, recorded.split("&& ARRAY\\[", -1).length - 1, "two literal branches recorded");
        assertEquals(2, recorded.split("\\]::bigint\\[\\]", -1).length - 1, "two literal branches recorded");
        return recorded.replace("&& ARRAY[", "&& (SELECT ARRAY[").replace("]::bigint[]", "]::bigint[])");
    }

    /** The SQL without its last line ({@code LIMIT n}). */
    private static String withoutLimit(String sql) {
        int i = sql.lastIndexOf("\nLIMIT ");
        return sql.substring(0, i);
    }

    /** ...and the one for the few dozen ids of the S1 answers (their relations are not sent), likewise. */
    @Test
    void matchesRecordedDozenIdRequestWithSubSelects() throws IOException {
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
        assertEquals(asSubSelects(withoutLimit(text("05-run-nw-dozens.sql"))), withoutLimit(built), "recorded with LIMIT 10001");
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
