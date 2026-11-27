// SPDX-License-Identifier: MIT
package org.openstreetmap.josm.plugins.postpass.task;

import java.awt.geom.Rectangle2D;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Predicate;

import org.openstreetmap.josm.data.Bounds;
import org.openstreetmap.josm.data.osm.DataSet;
import org.openstreetmap.josm.data.osm.Node;
import org.openstreetmap.josm.data.osm.OsmPrimitive;
import org.openstreetmap.josm.data.osm.OsmPrimitiveType;
import org.openstreetmap.josm.data.osm.PrimitiveId;
import org.openstreetmap.josm.data.osm.Relation;
import org.openstreetmap.josm.data.osm.RelationMember;
import org.openstreetmap.josm.data.osm.SimplePrimitiveId;
import org.openstreetmap.josm.data.osm.Way;

/**
 * Compares an Overpass dataset with a Postpass-plugin layer and puts every difference into a
 * cause bucket. Pure: no network. Keys are {@code n123}, {@code w123}, {@code r123}.
 */
final class ParityCompare {

    /** One row of the Postpass diagnostic query: where Postpass holds an object, and how its geometry meets the bbox. */
    static final class Diag {
        final String table; // point, line, polygon, rels (middle), ways (middle)
        final Map<String, String> tags;
        final Boolean hits;
        final Boolean edgeHits;
        final Boolean covers;

        Diag(String table, Map<String, String> tags, Boolean hits, Boolean edgeHits, Boolean covers) {
            this.table = table;
            this.tags = tags;
            this.hits = hits;
            this.edgeHits = edgeHits;
            this.covers = covers;
        }

        boolean isImported() {
            return "point".equals(table) || "line".equals(table) || "polygon".equals(table);
        }
    }

    /** What a query is, for classification. */
    static final class QueryDef {
        final String id;
        final String title;
        final String statement;
        final String sql;
        final Set<String> tables;
        final Set<Character> types;
        final Predicate<Map<String, String>> filter;
        /** The download area; null means the experiment's main bbox. */
        Bounds bounds;
        /** True for a query without any bbox (planet-wide); Overpass then runs without [bbox:...]. */
        boolean planetWide;
        /** The types as given to the constructor ({@code "NWR"}), to copy a definition. */
        final String typeLetters;

        QueryDef(String id, String title, String statement, String sql, Set<String> tables, String types,
                Predicate<Map<String, String>> filter) {
            this.id = id;
            this.title = title;
            this.statement = statement;
            this.sql = sql;
            this.tables = tables;
            Set<Character> t = new LinkedHashSet<>();
            for (char c : types.toCharArray()) {
                t.add(c);
            }
            this.types = t;
            this.filter = filter;
            this.typeLetters = types;
        }
    }

    /** The inputs for one comparison. */
    static final class Inputs {
        QueryDef query;
        Bounds bounds;
        DataSet overpass;
        Set<String> overpassMatched;
        Instant overpassTime;
        DataSet postpass;
        Set<String> postpassResults;
        Set<String> postpassParents;
        Instant postpassTime;
        /** A layer with complete relations (the fullRelations variant), for geometry tests; may be null. */
        DataSet complete;
        Map<String, List<Diag>> diag = new HashMap<>();
    }

    /** One classified difference. */
    static final class Diff {
        final String key;
        final String side; // overpass-only, postpass-only, both
        final String cause;
        final String detail;

        Diff(String key, String side, String cause, String detail) {
            this.key = key;
            this.side = side;
            this.cause = cause;
            this.detail = detail;
        }
    }

    /** The result of one comparison. */
    static final class Report {
        final Map<String, int[]> overpassCounts = new LinkedHashMap<>();
        final Map<String, int[]> postpassCounts = new LinkedHashMap<>();
        final Map<String, Integer> matchedOverpass = new LinkedHashMap<>();
        final Map<String, Integer> matchedPostpass = new LinkedHashMap<>();
        final List<Diff> matchDiffs = new ArrayList<>();
        final List<Diff> layerDiffs = new ArrayList<>();
        final Set<String> relationParents = new LinkedHashSet<>();
        int sharedSame;
        int matchedBoth;
        final List<String> relationMembership = new ArrayList<>();

        Map<String, Integer> causeCounts(List<Diff> diffs, String side) {
            Map<String, Integer> m = new TreeMap<>();
            for (Diff d : diffs) {
                if (side == null || side.equals(d.side)) {
                    m.merge(d.cause, 1, Integer::sum);
                }
            }
            return m;
        }
    }

    private ParityCompare() {
    }

    static String key(OsmPrimitive p) {
        return key(p.getType(), p.getUniqueId());
    }

    static String key(OsmPrimitiveType t, long id) {
        return Character.toLowerCase(t.getAPIName().charAt(0)) + Long.toString(id);
    }

    static String key(PrimitiveId id) {
        return key(id.getType(), id.getUniqueId());
    }

    static PrimitiveId id(String key) {
        long n = Long.parseLong(key.substring(1));
        switch (key.charAt(0)) {
        case 'n':
            return new SimplePrimitiveId(n, OsmPrimitiveType.NODE);
        case 'w':
            return new SimplePrimitiveId(n, OsmPrimitiveType.WAY);
        default:
            return new SimplePrimitiveId(n, OsmPrimitiveType.RELATION);
        }
    }

    static OsmPrimitive get(DataSet ds, String key) {
        return ds == null ? null : ds.getPrimitiveById(id(key));
    }

    /** absent, complete or incomplete. */
    static String state(DataSet ds, String key) {
        OsmPrimitive p = get(ds, key);
        return p == null ? "absent" : p.isIncomplete() ? "incomplete" : "complete";
    }

    /** Counts per type: [complete, incomplete]. */
    static Map<String, int[]> counts(DataSet ds) {
        Map<String, int[]> m = new LinkedHashMap<>();
        m.put("node", new int[2]);
        m.put("way", new int[2]);
        m.put("relation", new int[2]);
        for (OsmPrimitive p : ds.allPrimitives()) {
            m.get(p.getType().getAPIName())[p.isIncomplete() ? 1 : 0]++;
        }
        return m;
    }

    static Map<String, Integer> byType(Collection<String> keys) {
        Map<String, Integer> m = new LinkedHashMap<>();
        m.put("node", 0);
        m.put("way", 0);
        m.put("relation", 0);
        for (String k : keys) {
            m.merge(k.charAt(0) == 'n' ? "node" : k.charAt(0) == 'w' ? "way" : "relation", 1, Integer::sum);
        }
        return m;
    }

    // ------------------------------------------------------------------ geometry (Overpass rules)

    /**
     * Overpass's bbox rule: a node inside; a way with a node inside or a segment crossing; a
     * relation with a member node inside or a member way that passes. Null when it cannot be
     * decided from this dataset (incomplete objects).
     */
    static Boolean overpassBbox(OsmPrimitive p, Bounds b) {
        Rectangle2D r = new Rectangle2D.Double(b.getMinLon(), b.getMinLat(), b.getMaxLon() - b.getMinLon(),
                b.getMaxLat() - b.getMinLat());
        return overpassBbox(p, r, new HashSet<>());
    }

    private static Boolean overpassBbox(OsmPrimitive p, Rectangle2D r, Set<OsmPrimitive> seen) {
        if (p == null || p.isIncomplete()) {
            return null;
        }
        if (p instanceof Node) {
            Node n = (Node) p;
            return n.isLatLonKnown() && inside(r, n.lon(), n.lat());
        }
        if (p instanceof Way) {
            Way w = (Way) p;
            if (w.hasIncompleteNodes()) {
                return null;
            }
            List<Node> nodes = w.getNodes();
            for (int i = 0; i < nodes.size(); i++) {
                Node a = nodes.get(i);
                if (inside(r, a.lon(), a.lat())) {
                    return true;
                }
                if (i > 0) {
                    Node z = nodes.get(i - 1);
                    if (r.intersectsLine(z.lon(), z.lat(), a.lon(), a.lat())) {
                        return true;
                    }
                }
            }
            return false;
        }
        if (!seen.add(p)) {
            return false;
        }
        boolean unknown = false;
        for (RelationMember m : ((Relation) p).getMembers()) {
            if (m.getMember() instanceof Relation) {
                continue; // Overpass's bbox does not look into member relations
            }
            Boolean in = overpassBbox(m.getMember(), r, seen);
            if (in == null) {
                unknown = true;
            } else if (in) {
                return true;
            }
        }
        return unknown ? null : false;
    }

    private static boolean inside(Rectangle2D r, double x, double y) {
        return x >= r.getMinX() && x <= r.getMaxX() && y >= r.getMinY() && y <= r.getMaxY();
    }

    // ------------------------------------------------------------------ classification

    static Report compare(Inputs in) {
        Report rep = new Report();
        rep.overpassCounts.putAll(counts(in.overpass));
        rep.postpassCounts.putAll(counts(in.postpass));
        rep.matchedOverpass.putAll(byType(in.overpassMatched));
        rep.matchedPostpass.putAll(byType(in.postpassResults));

        // Parents of result relations: relations in the layer, not results, not Postpass parents,
        // with a result relation among their members (DownloadReferrersTask brought them).
        for (Relation r : in.postpass.getRelations()) {
            if (r.isIncomplete()) {
                continue;
            }
            String k = key(r);
            if (in.postpassResults.contains(k) || in.postpassParents.contains(k)) {
                continue;
            }
            for (RelationMember m : r.getMembers()) {
                if (m.isRelation() && in.postpassResults.contains(key(m.getMember()))) {
                    rep.relationParents.add(k);
                    break;
                }
            }
        }
        Set<String> parents = new LinkedHashSet<>(in.postpassParents);
        parents.addAll(rep.relationParents);

        // Level 1: what the query found.
        Set<String> onlyO = new LinkedHashSet<>(in.overpassMatched);
        onlyO.removeAll(in.postpassResults);
        Set<String> onlyP = new LinkedHashSet<>(in.postpassResults);
        onlyP.removeAll(in.overpassMatched);
        Set<String> both = new LinkedHashSet<>(in.overpassMatched);
        both.retainAll(in.postpassResults);
        rep.matchedBoth = both.size();
        for (String k : onlyO) {
            String[] c = classifyOnlyOverpass(in, k);
            rep.matchDiffs.add(new Diff(k, "overpass-only", c[0], c[1]));
        }
        for (String k : onlyP) {
            String[] c = classifyOnlyPostpass(in, k);
            rep.matchDiffs.add(new Diff(k, "postpass-only", c[0], c[1]));
        }

        // Dependencies of the objects only one side matched.
        Set<String> depOnlyO = new HashSet<>();
        for (String k : onlyO) {
            dependencies(get(in.overpass, k), depOnlyO, true);
        }
        Set<String> depOnlyP = new HashSet<>();
        for (String k : onlyP) {
            dependencies(get(in.postpass, k), depOnlyP, false);
        }

        // Level 2: what the layer holds.
        Set<String> all = new LinkedHashSet<>();
        for (OsmPrimitive p : in.overpass.allPrimitives()) {
            all.add(key(p));
        }
        for (OsmPrimitive p : in.postpass.allPrimitives()) {
            all.add(key(p));
        }
        for (String k : all) {
            String so = state(in.overpass, k);
            String sp = state(in.postpass, k);
            OsmPrimitive o = get(in.overpass, k);
            OsmPrimitive p = get(in.postpass, k);
            if (so.equals(sp)) {
                if ("complete".equals(so) && o.getVersion() != p.getVersion()) {
                    String newer = o.getVersion() < p.getVersion() ? "OSM API newer" : "Overpass newer";
                    boolean tagsDiffer = !o.getKeys().equals(p.getKeys());
                    rep.layerDiffs.add(new Diff(k, "both", "LAG_VERSION_DIFFERS",
                            "v" + o.getVersion() + " (Overpass) vs v" + p.getVersion() + " (OSM API), " + newer
                                    + ", edited " + p.getInstant() + (tagsDiffer ? ", tags differ" : ", same tags")));
                } else if ("complete".equals(so) && !o.getKeys().equals(p.getKeys())) {
                    rep.layerDiffs.add(new Diff(k, "both", "UNEXPLAINED_TAGS_DIFFER_SAME_VERSION", "v" + o.getVersion()));
                } else {
                    rep.sharedSame++;
                }
                continue;
            }
            String side = "absent".equals(so) ? "postpass-only" : "absent".equals(sp) ? "overpass-only" : "both";
            String cause = layerCause(in, k, so, sp, o, p, onlyO, onlyP, depOnlyO, depOnlyP, parents);
            rep.layerDiffs.add(new Diff(k, side, cause, "Overpass " + so + ", Postpass " + sp));
        }

        // Relation membership completeness of relations both sides hold complete.
        for (Relation r : in.overpass.getRelations()) {
            OsmPrimitive p = get(in.postpass, key(r));
            if (r.isIncomplete() || p == null || p.isIncomplete()) {
                continue;
            }
            Relation pr = (Relation) p;
            rep.relationMembership.add(key(r) + ": members " + r.getMembersCount() + "/" + pr.getMembersCount()
                    + ", complete members Overpass " + completeMembers(r) + ", Postpass " + completeMembers(pr)
                    + (in.overpassMatched.contains(key(r)) ? " (Overpass match)" : " (Overpass dependency)")
                    + (in.postpassResults.contains(key(r)) ? " (Postpass result)"
                            : parents.contains(key(r)) ? " (Postpass parent)" : " (Postpass dependency)"));
        }
        return rep;
    }

    private static int completeMembers(Relation r) {
        int n = 0;
        for (RelationMember m : r.getMembers()) {
            if (!m.getMember().isIncomplete()) {
                n++;
            }
        }
        return n;
    }

    /** Way nodes and relation members (and, for Overpass's {@code >}, the nodes of member ways). */
    private static void dependencies(OsmPrimitive p, Set<String> out, boolean overpassRecursion) {
        if (p instanceof Way) {
            for (Node n : ((Way) p).getNodes()) {
                out.add(key(n));
            }
        } else if (p instanceof Relation) {
            for (RelationMember m : ((Relation) p).getMembers()) {
                out.add(key(m.getMember()));
                if (overpassRecursion && m.isWay() && !m.getMember().isIncomplete()) {
                    for (Node n : m.getWay().getNodes()) {
                        out.add(key(n));
                    }
                }
            }
        }
    }

    private static boolean memberOfCompleteRelation(OsmPrimitive p, DataSet ds) {
        for (OsmPrimitive ref : p.getReferrers()) {
            if (ref instanceof Relation && !ref.isIncomplete() && ref.getDataSet() == ds) {
                return true;
            }
        }
        return false;
    }

    private static String layerCause(Inputs in, String k, String so, String sp, OsmPrimitive o, OsmPrimitive p,
            Set<String> onlyO, Set<String> onlyP, Set<String> depOnlyO, Set<String> depOnlyP, Set<String> parents) {
        boolean postpassHasMore = "absent".equals(so) || ("incomplete".equals(so) && "complete".equals(sp));
        if (postpassHasMore) {
            if (onlyP.contains(k)) {
                return "MATCH_ONLY_POSTPASS";
            }
            if (parents.contains(k)) {
                return in.postpassParents.contains(k) ? "PIPELINE_PARENT_RELATION" : "PIPELINE_PARENT_OF_RESULT_RELATION";
            }
            if ("incomplete".equals(sp)) {
                boolean onlyParentReferrers = true;
                for (OsmPrimitive ref : p.getReferrers()) {
                    if (!parents.contains(key(ref))) {
                        onlyParentReferrers = false;
                    }
                }
                if (onlyParentReferrers && !p.getReferrers().isEmpty()) {
                    return "PIPELINE_PARENT_MEMBER_PLACEHOLDER";
                }
            }
            if (depOnlyP.contains(k)) {
                return "FOLLOWS_MATCH_ONLY_POSTPASS";
            }
            if ("incomplete".equals(so) && "complete".equals(sp)) {
                if (o instanceof Relation) {
                    return "OVERPASS_NO_MEMBER_RELATION_RECURSION";
                }
                return "OVERPASS_INCOMPLETE_DEPENDENCY";
            }
            if ("absent".equals(so) && "incomplete".equals(sp)) {
                return "PIPELINE_MEMBER_PLACEHOLDER";
            }
            return "UNEXPLAINED";
        }
        // Overpass holds more.
        if (onlyO.contains(k)) {
            return "MATCH_ONLY_OVERPASS";
        }
        if ("complete".equals(so) && "incomplete".equals(sp)) {
            if (memberOfCompleteRelation(p, in.postpass)) {
                return "PIPELINE_RELATION_MEMBERS_NOT_DOWNLOADED";
            }
            return "UNEXPLAINED";
        }
        if ("complete".equals(so) && "absent".equals(sp)) {
            // a node of a way that is complete in Overpass and only a placeholder in the layer
            for (OsmPrimitive ref : o.getReferrers()) {
                if (ref instanceof Way && "incomplete".equals(state(in.postpass, key(ref)))) {
                    return "PIPELINE_RELATION_MEMBERS_NOT_DOWNLOADED";
                }
            }
            if (depOnlyO.contains(k)) {
                return "FOLLOWS_MATCH_ONLY_OVERPASS";
            }
            for (OsmPrimitive ref : o.getReferrers()) {
                if (ref instanceof Way && "absent".equals(state(in.postpass, key(ref)))) {
                    return "FOLLOWS_MATCH_ONLY_OVERPASS";
                }
            }
            return "UNEXPLAINED";
        }
        if ("incomplete".equals(so) && "absent".equals(sp)) {
            if (depOnlyO.contains(k)) {
                return "FOLLOWS_MATCH_ONLY_OVERPASS";
            }
            return "OVERPASS_MEMBER_PLACEHOLDER";
        }
        return "UNEXPLAINED";
    }

    private static String meta(OsmPrimitive p) {
        return p == null ? "not in dataset" : "v" + p.getVersion() + " " + p.getInstant();
    }

    private static boolean typeAllowed(QueryDef q, String k) {
        return q.types.contains(Character.toUpperCase(k.charAt(0)));
    }

    /** Overpass found it, Postpass did not. */
    static String[] classifyOnlyOverpass(Inputs in, String k) {
        OsmPrimitive o = get(in.overpass, k);
        List<Diag> rows = in.diag.getOrDefault(k, List.of());
        List<Diag> imported = new ArrayList<>();
        Diag middle = null;
        for (Diag d : rows) {
            if (d.isImported()) {
                imported.add(d);
            } else {
                middle = d;
            }
        }
        boolean newerThanPostpass = o != null && o.getInstant() != null && in.postpassTime != null
                && o.getInstant().isAfter(in.postpassTime);
        if (imported.isEmpty()) {
            if (newerThanPostpass) {
                return new String[] {"LAG_CHANGED_AFTER_POSTPASS_DATA", meta(o)};
            }
            if (k.charAt(0) == 'r') {
                String type = o == null ? null : o.get("type");
                if (type == null || !(type.equals("multipolygon") || type.equals("boundary") || type.equals("route"))) {
                    return new String[] {"MODEL_RELATION_TYPE_NOT_IMPORTED", "type=" + type
                            + (middle != null ? ", present in planet_osm_rels" : "")};
                }
                return new String[] {"MODEL_NO_GEOMETRY", "type=" + type + ", no row in the postpass tables"
                        + (middle != null ? ", present in planet_osm_rels" : "")};
            }
            if (k.charAt(0) == 'w') {
                return new String[] {"MODEL_NO_GEOMETRY", "no row in the postpass tables"
                        + (middle != null ? ", present in planet_osm_ways" : ", not in planet_osm_ways either")};
            }
            return new String[] {"UNEXPLAINED", "node not in postpass_point, " + meta(o)};
        }
        List<Diag> allowed = new ArrayList<>();
        for (Diag d : imported) {
            if (in.query.tables.contains(d.table) && typeAllowed(in.query, k)) {
                allowed.add(d);
            }
        }
        if (allowed.isEmpty()) {
            StringBuilder t = new StringBuilder();
            for (Diag d : imported) {
                t.append(d.table).append(' ');
            }
            String area = o == null ? null : o.get("area");
            return new String[] {"QUERY_TABLE_CHOICE", "in postpass_" + t.toString().strip()
                    + (area != null ? ", area=" + area : "")
                    + (o instanceof Way ? (((Way) o).isClosed() ? ", closed way" : ", open way") : "")};
        }
        Diag d = allowed.get(0);
        if (!in.query.filter.test(d.tags)) {
            if (newerThanPostpass) {
                return new String[] {"LAG_CHANGED_AFTER_POSTPASS_DATA", "Postpass tags fail the filter, " + meta(o)};
            }
            return new String[] {"UNEXPLAINED", "Postpass tags fail the filter, " + meta(o)};
        }
        if (Boolean.FALSE.equals(d.hits)) {
            return new String[] {"SEMANTICS_OVERPASS_BBOX_WIDER", "Postpass geometry (" + d.table
                    + ") does not intersect the bbox; Overpass matched it by a member or node"};
        }
        if (newerThanPostpass) {
            return new String[] {"LAG_CHANGED_AFTER_POSTPASS_DATA", meta(o)};
        }
        return new String[] {"UNEXPLAINED", "Postpass row in " + d.table + " satisfies filter and bbox, " + meta(o)};
    }

    /** Postpass found it, Overpass did not. */
    static String[] classifyOnlyPostpass(Inputs in, String k) {
        OsmPrimitive o = get(in.overpass, k);
        OsmPrimitive p = get(in.postpass, k);
        Diag d = null;
        for (Diag x : in.diag.getOrDefault(k, List.of())) {
            if (x.isImported() && in.query.tables.contains(x.table)) {
                d = x;
                break;
            }
        }
        if (d != null && Boolean.TRUE.equals(d.hits) && Boolean.FALSE.equals(d.edgeHits)) {
            return new String[] {"SEMANTICS_AREA_COVERS_BBOX", "postpass_polygon geometry intersects the bbox but its outline "
                    + "does not" + (Boolean.TRUE.equals(d.covers) ? " (the area covers the whole bbox)" : "")};
        }
        OsmPrimitive geomSource = p;
        if (k.charAt(0) == 'r' && in.complete != null) {
            geomSource = get(in.complete, k);
        }
        Boolean opBbox = overpassBbox(geomSource, in.bounds);
        if (Boolean.FALSE.equals(opBbox)) {
            return new String[] {"SEMANTICS_POSTPASS_BBOX_WIDER", "no node, segment or member way in the bbox by Overpass's rule"
                    + (d != null ? "; Postpass " + d.table + " hits=" + d.hits + " edge=" + d.edgeHits : "")};
        }
        // Overpass would see it in the bbox: was it different in Overpass's data?
        if (o != null && !o.isIncomplete() && !in.query.filter.test(o.getKeys())) {
            return new String[] {"LAG_TAGS_DIFFER", "Overpass copy fails the filter: Overpass " + meta(o) + ", OSM API " + meta(p)};
        }
        if (p != null && p.getInstant() != null && in.overpassTime != null && p.getInstant().isAfter(in.overpassTime)) {
            return new String[] {"LAG_CHANGED_AFTER_OVERPASS_DATA", "OSM API " + meta(p)};
        }
        return new String[] {"UNEXPLAINED", "Overpass rule says in bbox=" + opBbox + ", OSM API " + meta(p)
                + (d != null ? "; Postpass " + d.table + " hits=" + d.hits + " edge=" + d.edgeHits : "; no diag row")};
    }
}
