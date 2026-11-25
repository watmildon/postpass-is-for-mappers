// SPDX-License-Identifier: MIT
package org.openstreetmap.josm.plugins.postpass.io;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.openstreetmap.josm.data.osm.OsmPrimitiveType;
import org.openstreetmap.josm.data.osm.PrimitiveId;
import org.openstreetmap.josm.data.osm.SimplePrimitiveId;
import org.openstreetmap.josm.plugins.postpass.JosmTestSetup;

/** Reading ids from recorded Postpass answers and hand-written edge cases. */
class IdResultReaderTest {
    @RegisterExtension
    static JosmTestSetup josm = new JosmTestSetup();

    private static IdResultReader.Result read(String resource) throws IOException {
        try (InputStream in = JosmTestSetup.resource("postpass/" + resource);
             Reader r = new InputStreamReader(in, StandardCharsets.UTF_8)) {
            return IdResultReader.read(r);
        }
    }

    private static String ids(IdResultReader.Result result) {
        return result.getIds().stream().map(id -> id.getType().getAPIName().charAt(0) + Long.toString(id.getUniqueId()))
                .collect(Collectors.joining(" "));
    }

    private static PrimitiveId node(long id) {
        return new SimplePrimitiveId(id, OsmPrimitiveType.NODE);
    }

    @Test
    void liveDefaultQueryAnswer() throws IOException {
        IdResultReader.Result r = read("live/01-default.json");
        assertEquals(21, r.getRows());
        assertEquals(21, r.getIds().size());
        assertEquals(0, r.getSkipped());
        assertEquals(0, r.getDuplicates());
        assertEquals("2026-11-25T22:29:38Z", r.getTimestamp());
        assertEquals(node(29949102), r.getIds().get(0));
        assertEquals(node(1482293745), r.getIds().get(20));
        assertEquals(Map.of(OsmPrimitiveType.NODE, 21), r.countsByType());
    }

    @Test
    void liveWaysAndRelations() throws IOException {
        IdResultReader.Result r = read("live/05-trailing-comment.json");
        assertEquals(21, r.getIds().size());
        assertEquals(Map.of(OsmPrimitiveType.RELATION, 3, OsmPrimitiveType.WAY, 18), r.countsByType());
        assertEquals(new SimplePrimitiveId(1333212, OsmPrimitiveType.RELATION), r.getIds().get(0));
        assertEquals(new SimplePrimitiveId(85580651, OsmPrimitiveType.WAY), r.getIds().get(3));
    }

    @Test
    void liveIdsAboveIntRange() throws IOException {
        IdResultReader.Result r = read("live/04-orderby-limit.json");
        assertEquals(List.of(node(13546755244L), node(14252783797L), node(14252783798L)), r.getIds());
    }

    @Test
    void everyLiveAnswerParses() throws IOException {
        for (String name : new String[] {"02-plain", "03-cte", "09-select-star", "10-union"}) {
            IdResultReader.Result r = read("live/" + name + ".json");
            assertTrue(r.getIds().size() > 0, name);
            assertEquals(0, r.getSkipped(), name);
            assertEquals(r.getRows(), r.getIds().size(), name);
            assertTrue(r.getTimestamp().matches("\\d{4}-\\d\\d-\\d\\dT\\d\\d:\\d\\d:\\d\\dZ"), r.getTimestamp());
        }
    }

    @Test
    void liveEmptyResult() throws IOException {
        IdResultReader.Result r = read("live/07-empty.json");
        assertEquals(List.of(), r.getIds());
        assertEquals(0, r.getRows());
        assertEquals(0, r.getSkipped());
        assertEquals("2026-11-25T22:27:35Z", r.getTimestamp());
        assertEquals(Map.of(), r.countsByType());
    }

    @Test
    void typeLettersAndWordsInAnyCaseAndStringOrBigIds() throws IOException {
        IdResultReader.Result r = read("handmade/types-and-ids.json");
        assertEquals("n1 w2 r3 n4 w5 r6 n7 n2147483649 n14252783798 w1234567890123 r9", ids(r));
        assertEquals(0, r.getSkipped());
        assertEquals(11, r.getRows());
    }

    @Test
    void unusableRowsAreSkippedAndCounted() throws IOException {
        IdResultReader.Result r = read("handmade/unusable-rows.json");
        assertEquals("n10 w20", ids(r));
        assertEquals(25, r.getRows());
        assertEquals(23, r.getSkipped());
        assertEquals(0, r.getDuplicates());
    }

    @Test
    void duplicatesRemovedAndExtraColumnsIgnored() throws IOException {
        IdResultReader.Result r = read("handmade/duplicates-and-extra-columns.json");
        assertEquals("n100 w200 r300 n101", ids(r));
        assertEquals(6, r.getRows());
        assertEquals(0, r.getSkipped());
        assertEquals(2, r.getDuplicates());
        assertEquals("2026-11-25T22:29:38Z", r.getTimestamp(), "unknown keys around postpass_properties are skipped");
    }

    @Test
    void timestampMissingOrEmpty() throws IOException {
        assertNull(read("handmade/timestamp-missing.json").getTimestamp());
        assertNull(read("handmade/timestamp-empty.json").getTimestamp());
        IdResultReader.Result none = read("handmade/no-properties.json");
        assertNull(none.getTimestamp());
        assertEquals("w1", ids(none));
    }

    @Test
    void answersThatAreNotJsonOrNotAResult() {
        for (String bad : new String[] {"", "<html><title>Oops</title></html>", "[1,2]",
            "{\"result\":[{\"osm_type\":\"N\",\"osm_id\":1},", "{\"result\":[{\"osm_type\":\"N\" \"osm_id\":1}]}"}) {
            PostpassException e = assertThrows(PostpassException.class, () -> IdResultReader.read(bad), bad);
            assertEquals(200, e.getStatus(), bad);
            assertTrue(e.getMessage().startsWith("Postpass sent an answer that is not JSON"), e.getMessage());
        }
        IOException noResult = assertThrows(IOException.class,
                () -> IdResultReader.read("{\"postpass_properties\":{},\"type\":\"FeatureCollection\",\"features\":[]}"));
        assertEquals("Postpass sent no result list.", noResult.getMessage());
    }
}
