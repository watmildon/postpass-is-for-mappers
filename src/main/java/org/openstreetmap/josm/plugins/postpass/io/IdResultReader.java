// SPDX-License-Identifier: MIT
package org.openstreetmap.josm.plugins.postpass.io;

import java.io.IOException;
import java.io.Reader;
import java.io.StringReader;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import jakarta.json.stream.JsonParser;
import jakarta.json.stream.JsonParser.Event;

import org.openstreetmap.josm.data.osm.OsmPrimitiveType;
import org.openstreetmap.josm.data.osm.PrimitiveId;
import org.openstreetmap.josm.data.osm.SimplePrimitiveId;
import org.openstreetmap.josm.plugins.postpass.JsonSupport;
import org.openstreetmap.josm.tools.Logging;

/**
 * Reads a Postpass {@code options[geojson]=false} answer,
 * {@code {"postpass_properties": {"timestamp": ...}, "result": [{"osm_type": "N", "osm_id": 1}, ...]}},
 * into object ids. Streams through the answer; only {@code osm_type} and {@code osm_id} of each
 * row are used, other columns and unknown top-level keys are skipped. Modeled on the wikipedia
 * plugin's {@code SophoxDownloadReader.getPrimitiveIds}.
 */
public final class IdResultReader {

    private IdResultReader() {
    }

    /** The ids of one answer, with what could not be used. */
    public static final class Result {
        private final List<PrimitiveId> ids;
        private final int rows;
        private final int skipped;
        private final String timestamp;

        Result(List<PrimitiveId> ids, int rows, int skipped, String timestamp) {
            this.ids = Collections.unmodifiableList(ids);
            this.rows = rows;
            this.skipped = skipped;
            this.timestamp = timestamp;
        }

        /** Distinct ids, in answer order. */
        public List<PrimitiveId> getIds() {
            return ids;
        }

        /** Rows in the answer, usable or not, duplicates included. */
        public int getRows() {
            return rows;
        }

        /** Rows without a usable type and id (null, non-positive or unparseable id, unknown type). */
        public int getSkipped() {
            return skipped;
        }

        /** Rows that repeated an id already seen. */
        public int getDuplicates() {
            return rows - skipped - ids.size();
        }

        /** The data timestamp Postpass reported (ISO 8601), or null when it sent none or an empty one. */
        public String getTimestamp() {
            return timestamp;
        }

        /** Distinct ids per type, for the confirmation dialog. */
        public Map<OsmPrimitiveType, Integer> countsByType() {
            Map<OsmPrimitiveType, Integer> counts = new EnumMap<>(OsmPrimitiveType.class);
            for (PrimitiveId id : ids) {
                counts.merge(id.getType(), 1, Integer::sum);
            }
            return counts;
        }
    }

    /** Parse an answer held as text. */
    public static Result read(String json) throws IOException {
        return read(new StringReader(json));
    }

    /**
     * Parse an answer.
     *
     * @throws PostpassException when the answer is not JSON or not a Postpass result
     */
    public static Result read(Reader in) throws IOException {
        Set<PrimitiveId> ids = new LinkedHashSet<>();
        int rows = 0;
        int skipped = 0;
        String timestamp = null;
        boolean sawResult = false;
        try (JsonParser p = JsonSupport.JSON.createParser(in)) {
            if (!p.hasNext() || p.next() != Event.START_OBJECT) {
                throw PostpassException.notJson(null);
            }
            while (p.next() != Event.END_OBJECT) {
                String key = p.getString(); // the event was KEY_NAME: we are inside the top-level object
                Event value = p.next();
                if ("postpass_properties".equals(key) && value == Event.START_OBJECT) {
                    timestamp = readTimestamp(p);
                } else if ("result".equals(key) && value == Event.START_ARRAY) {
                    sawResult = true;
                    Event row;
                    while ((row = p.next()) != Event.END_ARRAY) {
                        rows++;
                        PrimitiveId id = row == Event.START_OBJECT ? readRow(p) : null;
                        if (row != Event.START_OBJECT) {
                            skip(p, row);
                        }
                        if (id == null) {
                            skipped++;
                        } else {
                            ids.add(id);
                        }
                    }
                } else {
                    skip(p, value);
                }
            }
        } catch (RuntimeException e) {
            // JsonException, NoSuchElementException, and whatever else the JSON-P provider throws:
            // Parsson refuses over-long numbers (UnsupportedOperationException) and deep nesting
            // (a plain RuntimeException). Nothing unchecked may reach the caller.
            PostpassException notJson = PostpassException.notJson(null);
            notJson.initCause(e);
            throw notJson;
        }
        if (!sawResult) {
            throw PostpassException.noResult();
        }
        Logging.info(String.format(Locale.ROOT, "Postpass answered %d rows (%d distinct ids, %d skipped), data as of %s",
                rows, ids.size(), skipped, timestamp));
        return new Result(new ArrayList<>(ids), rows, skipped, timestamp);
    }

    /** Skip the value whose first event was {@code first}. */
    private static void skip(JsonParser p, Event first) {
        if (first != Event.START_OBJECT && first != Event.START_ARRAY) {
            return;
        }
        int depth = 1;
        while (depth > 0) {
            Event e = p.next();
            if (e == Event.START_OBJECT || e == Event.START_ARRAY) {
                depth++;
            } else if (e == Event.END_OBJECT || e == Event.END_ARRAY) {
                depth--;
            }
        }
    }

    /** The {@code timestamp} of {@code postpass_properties}, read up to its end; null when missing or empty. */
    private static String readTimestamp(JsonParser p) {
        String timestamp = null;
        Event e;
        while ((e = p.next()) != Event.END_OBJECT) {
            String key = p.getString();
            e = p.next();
            if ("timestamp".equals(key) && e == Event.VALUE_STRING) {
                String t = p.getString().strip();
                timestamp = t.isEmpty() ? null : t;
            } else {
                skip(p, e);
            }
        }
        return timestamp;
    }

    /**
     * One row, read event by event up to its end: the id, or null when its type or id is
     * unusable. Other columns are skipped without being converted, so a value the JSON
     * provider would refuse to convert (an over-long number) only costs its own row.
     */
    private static PrimitiveId readRow(JsonParser p) {
        OsmPrimitiveType type = null;
        long id = -1;
        while (p.next() != Event.END_OBJECT) {
            String key = p.getString();
            Event v = p.next();
            if ("osm_type".equals(key)) {
                type = v == Event.VALUE_STRING ? type(p.getString()) : null;
            } else if ("osm_id".equals(key)) {
                id = v == Event.VALUE_NUMBER ? id(p) : v == Event.VALUE_STRING ? id(p.getString()) : -1;
            }
            skip(p, v);
        }
        return type == null || id <= 0 ? null : new SimplePrimitiveId(id, type);
    }

    /** {@code N}/{@code W}/{@code R} or {@code node}/{@code way}/{@code relation}, in any case; null for anything else. */
    public static OsmPrimitiveType type(String s) {
        switch (s.strip().toLowerCase(Locale.ROOT)) {
        case "n":
        case "node":
            return OsmPrimitiveType.NODE;
        case "w":
        case "way":
            return OsmPrimitiveType.WAY;
        case "r":
        case "relation":
            return OsmPrimitiveType.RELATION;
        default:
            return null;
        }
    }

    /** The current JSON number if it is a whole {@code long}; -1 otherwise. */
    private static long id(JsonParser p) {
        try {
            return p.getBigDecimal().longValueExact();
        } catch (RuntimeException e) {
            // ArithmeticException, or the provider refusing the number (Parsson: over 1100 digits).
            Logging.trace(e);
            return -1;
        }
    }

    /** A numeric string that is a whole {@code long}; -1 otherwise. */
    public static long id(String s) {
        try {
            return new BigDecimal(s.strip()).longValueExact();
        } catch (RuntimeException e) {
            // ArithmeticException, NumberFormatException
            Logging.trace(e);
            return -1;
        }
    }
}
