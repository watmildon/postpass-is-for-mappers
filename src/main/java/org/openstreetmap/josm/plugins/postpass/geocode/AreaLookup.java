// SPDX-License-Identifier: MIT
package org.openstreetmap.josm.plugins.postpass.geocode;

import static org.openstreetmap.josm.tools.I18n.tr;

import java.io.IOException;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

import jakarta.json.JsonNumber;
import jakarta.json.JsonObject;
import jakarta.json.JsonReader;
import jakarta.json.JsonString;
import jakarta.json.JsonValue;

import org.openstreetmap.josm.data.osm.OsmPrimitiveType;
import org.openstreetmap.josm.data.osm.PrimitiveId;
import org.openstreetmap.josm.io.NameFinder;
import org.openstreetmap.josm.plugins.postpass.JsonSupport;
import org.openstreetmap.josm.plugins.postpass.io.IdResultReader;
import org.openstreetmap.josm.plugins.postpass.overpass.OverpassQl;
import org.openstreetmap.josm.tools.Logging;

/**
 * Looks up the areas of a query's {@code {{geocodeArea:...}}} placeholders (PLAN.md D18), on the
 * worker thread, before the Postpass query:
 * <ol>
 * <li>each search text with the {@link Geocoder} (Nominatim): the way or relation. The answer is
 * kept for the JOSM session, per Nominatim server and search text (failures are not), so a query
 * asks Nominatim at most once per distinct name;</li>
 * <li>on every download, all of the query's ways and relations in one Postpass request
 * ({@link #boxQuery}): whether Postpass has a polygon for it (a relation only if it is a
 * multipolygon or boundary, a closed way only if osm2pgsql made it an area), and the polygon's
 * bounding box. The SQL uses that box as the indexable condition and the polygon itself for the
 * exact test, so the box must be as fresh as the polygon: it is never taken from a cache for a
 * download.</li>
 * </ol>
 * The boxes are also remembered, only so that {@link #cached} can give "Show SQL" what the last
 * download used without any network.
 */
public final class AreaLookup {

    /** Sends one SQL query to Postpass and returns the JSON answer (the task's client, so Cancel reaches it). */
    @FunctionalInterface
    public interface Postpass {
        String run(String sql) throws IOException;
    }

    /** A search text and the Nominatim server that was asked. */
    private record NameKey(String server, String name) {
    }

    private static final Map<NameKey, Geocoder.Hit> NAMES = new ConcurrentHashMap<>();
    /** The box each area had at its last download: for the "Show SQL" preview only, never for a download. */
    private static final Map<String, OverpassQl.Area> PREVIEW = new ConcurrentHashMap<>();

    private final Geocoder geocoder;
    private final Postpass postpass;

    /**
     * @param geocoder the name lookup
     * @param postpass sends the box query
     */
    public AreaLookup(Geocoder geocoder, Postpass postpass) {
        this.geocoder = geocoder;
        this.postpass = postpass;
    }

    /**
     * The area for {@code name} as the last download in this session found it, with the
     * Nominatim server now set in JOSM's preferences; else null. No network. For "Show SQL" only:
     * a download fetches the box again.
     */
    public static OverpassQl.Area cached(String name) {
        Geocoder.Hit hit = NAMES.get(new NameKey(NameFinder.NOMINATIM_URL_PROP.get(), name));
        return hit == null ? null : PREVIEW.get(key(hit.id()));
    }

    /** Forgets every lookup (tests). */
    static void clearCache() {
        NAMES.clear();
        PREVIEW.clear();
    }

    /**
     * The area of every name, with its polygon's box as Postpass has it now.
     *
     * @param names the search texts, each once
     * @param progress told what is being looked up (a short text for the progress dialog)
     * @return the area for each name, in the order given
     * @throws AreaLookupException with a message for the user
     * @throws IOException after a cancel, or when the Postpass request failed
     */
    public Map<String, OverpassQl.Area> lookUp(List<String> names, Consumer<String> progress) throws IOException {
        String server = geocoder.server();
        Map<String, Geocoder.Hit> hits = new LinkedHashMap<>();
        for (String name : names) {
            NameKey nk = new NameKey(server, name);
            Geocoder.Hit hit = NAMES.get(nk);
            if (hit == null) {
                progress.accept(tr("Looking up \"{0}\" with Nominatim", name));
                hit = geocoder.geocode(name);
                Logging.info("Postpass: area \"" + name + "\" is " + hit.id().getType().getAPIName() + " " + hit.id().getUniqueId());
                NAMES.put(nk, hit);
            }
            hits.put(name, hit);
        }
        Map<String, PrimitiveId> ids = new LinkedHashMap<>();
        for (Geocoder.Hit hit : hits.values()) {
            ids.putIfAbsent(key(hit.id()), hit.id());
        }
        progress.accept(tr("Looking up the areas in Postpass"));
        Map<String, OverpassQl.Area> boxes = readBoxes(postpass.run(boxQuery(ids.values())), ids.values());
        PREVIEW.putAll(boxes);
        Map<String, OverpassQl.Area> out = new LinkedHashMap<>();
        String missing = null;
        for (Map.Entry<String, Geocoder.Hit> e : hits.entrySet()) {
            String k = key(e.getValue().id());
            OverpassQl.Area a = boxes.get(k);
            if (a == null) {
                // Ask Nominatim again next time: the name may now stand for another object.
                NAMES.remove(new NameKey(server, e.getKey()));
                PREVIEW.remove(k);
                if (missing == null) {
                    missing = noPolygon(e.getKey(), e.getValue());
                }
            } else {
                out.put(e.getKey(), a);
            }
        }
        if (missing != null) {
            throw new AreaLookupException(missing);
        }
        return out;
    }

    static String noPolygon(String name, Geocoder.Hit hit) {
        String what = (hit.id().getType() == OsmPrimitiveType.RELATION ? tr("relation {0}", Long.toString(hit.id().getUniqueId()))
                : tr("way {0}", Long.toString(hit.id().getUniqueId()))) + (hit.displayName() == null ? "" : " (" + hit.displayName() + ")");
        return tr("Nominatim found {0} for \"{1}\", but Postpass has no area for it: only multipolygon and boundary relations and "
                + "closed ways that are areas have one (and Postpass cannot build some broken ones). Overpass would find nothing "
                + "in it either. Try a more specific name.", what, name);
    }

    private static String key(PrimitiveId id) {
        return key(id.getType(), id.getUniqueId());
    }

    private static String key(OsmPrimitiveType type, long id) {
        return (type == OsmPrimitiveType.RELATION ? "R" : "W") + id;
    }

    /**
     * The Postpass query for the bounding boxes of the polygons of {@code ids} (ways and
     * relations): {@code osm_type}, {@code osm_id} and {@code w}, {@code s}, {@code e}, {@code n}.
     */
    static String boxQuery(Collection<PrimitiveId> ids) {
        List<String> ways = new ArrayList<>();
        List<String> rels = new ArrayList<>();
        for (PrimitiveId id : ids) {
            (id.getType() == OsmPrimitiveType.RELATION ? rels : ways).add(Long.toString(id.getUniqueId()));
        }
        List<String> where = new ArrayList<>();
        if (!rels.isEmpty()) {
            where.add("(osm_type = 'R' AND osm_id IN (" + String.join(", ", rels) + "))");
        }
        if (!ways.isEmpty()) {
            where.add("(osm_type = 'W' AND osm_id IN (" + String.join(", ", ways) + "))");
        }
        return "SELECT osm_type, osm_id, ST_XMin(geom) AS w, ST_YMin(geom) AS s, ST_XMax(geom) AS e, ST_YMax(geom) AS n "
                + "FROM postpass_polygon WHERE " + String.join(" OR ", where);
    }

    /**
     * The areas in the answer to {@link #boxQuery} for {@code requested}, by {@code R123}/{@code W123}.
     * Type and id are read as {@link IdResultReader} reads them ({@code R} or {@code relation} in
     * any case, the id as a number or a numeric string); rows without a usable type and id, or for
     * an object not asked for, are ignored. Several rows for one object are joined into one box
     * (defensive: Postpass sends one row per polygon).
     *
     * @throws IOException when the answer is not JSON with a {@code result} array, or a requested
     *         object's row has no usable box
     */
    static Map<String, OverpassQl.Area> readBoxes(String body, Collection<PrimitiveId> requested) throws IOException {
        Set<String> wanted = new HashSet<>();
        for (PrimitiveId id : requested) {
            wanted.add(key(id));
        }
        Map<String, OverpassQl.Area> out = new LinkedHashMap<>();
        try (JsonReader r = JsonSupport.JSON.createReader(new StringReader(body))) {
            for (JsonValue v : r.readObject().getJsonArray("result")) {
                if (v.getValueType() != JsonValue.ValueType.OBJECT) {
                    continue;
                }
                JsonObject row = v.asJsonObject();
                OsmPrimitiveType type = row.get("osm_type") instanceof JsonString t ? IdResultReader.type(t.getString()) : null;
                long id = id(row.get("osm_id"));
                if ((type != OsmPrimitiveType.WAY && type != OsmPrimitiveType.RELATION) || id <= 0 || !wanted.contains(key(type, id))) {
                    continue;
                }
                double w = number(row, "w");
                double s = number(row, "s");
                double e = number(row, "e");
                double n = number(row, "n");
                String k = key(type, id);
                OverpassQl.Area before = out.get(k);
                if (before != null) {
                    w = Math.min(w, before.west());
                    s = Math.min(s, before.south());
                    e = Math.max(e, before.east());
                    n = Math.max(n, before.north());
                }
                out.put(k, new OverpassQl.Area(type == OsmPrimitiveType.RELATION ? 'R' : 'W', id, w, s, e, n));
            }
        } catch (RuntimeException e) {
            throw new IOException(tr("Postpass sent an answer to the area lookup that could not be read."), e);
        }
        return out;
    }

    /** {@code osm_id} as a number or a numeric string, as {@link IdResultReader} takes it; -1 when unusable. */
    private static long id(JsonValue v) {
        if (v instanceof JsonNumber n) {
            try {
                return n.bigDecimalValue().longValueExact();
            } catch (RuntimeException e) {
                Logging.trace(e);
                return -1;
            }
        }
        return v instanceof JsonString s ? IdResultReader.id(s.getString()) : -1;
    }

    /** A box column: a JSON number, or a numeric string; anything else is an unreadable answer. */
    private static double number(JsonObject row, String name) {
        JsonValue v = row.get(name);
        if (v instanceof JsonNumber n) {
            return n.doubleValue();
        }
        if (v instanceof JsonString s) {
            return Double.parseDouble(s.getString().strip());
        }
        throw new IllegalArgumentException("no " + name + " in an area row");
    }
}
