// SPDX-License-Identifier: MIT
package org.openstreetmap.josm.plugins.postpass.overpass;

import static org.openstreetmap.josm.tools.I18n.tr;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import org.openstreetmap.josm.data.Bounds;
import org.openstreetmap.josm.plugins.postpass.overpass.Ast.Bbox;
import org.openstreetmap.josm.plugins.postpass.overpass.Ast.Query;
import org.openstreetmap.josm.plugins.postpass.overpass.Ast.Statement;
import org.openstreetmap.josm.plugins.postpass.overpass.Ast.TagFilter;
import org.openstreetmap.josm.plugins.postpass.overpass.Ast.Type;
import org.openstreetmap.josm.plugins.postpass.query.BboxPlaceholders;

/**
 * Turns a parsed Overpass QL query into one Postpass SQL query returning
 * {@code (osm_type, osm_id)} rows for the objects Overpass would match. The rules, and the
 * measurements behind them, are in PLAN.md (D17) and the README.
 *
 * <p><b>Which objects.</b> The statements are run symbolically, as Overpass runs them: a query
 * statement replaces the default set {@code _}, a union block collects what its members
 * produce, {@code ._} is {@code _}, {@code >} replaces {@code _} by the members of its objects,
 * and {@code out} prints {@code _}. The objects to download are the query results that are
 * printed. Members are never searched for: the plugin downloads ways with their nodes and
 * relations with their members anyway, so a printed members set is accepted only together with
 * the objects themselves ({@code (._;>;);} or {@code out; >; out;}). Without any {@code out}
 * the final {@code _} counts as printed.
 *
 * <p><b>Translation</b> per object type, with the statement's tag predicate P:
 * <ul>
 * <li>node: {@code postpass_point} where P and {@code geom && B};</li>
 * <li>way: {@code postpass_line} (osm_type W) where P and {@code ST_Intersects(geom, B)}, plus
 * {@code postpass_polygon} (osm_type W) where P and {@code geom && B AND
 * ST_Intersects(ST_Boundary(geom), B)}: like Overpass, a way matches when its outline meets the
 * box, not when it encloses it;</li>
 * <li>relation: tags are tested on {@code planet_osm_rels.tags} (the geometry tables drop the
 * {@code type} tag and hold only routes, multipolygons and boundaries). With a box: relations in
 * {@code postpass_line} / {@code postpass_polygon} whose geometry meets the box as above, plus
 * every relation with a member node or way in the box, found through the member index
 * (ids in arrays of 500, the {@code &&} written three times to keep Postgres's estimate and
 * Postpass's queue down). Member nodes in the box are tagged nodes in the box and the vertices
 * of line ways that lie in the box (mapped to node ids by position, which is exact for lines);
 * of an area way all nodes count. Without a box: a scan of {@code planet_osm_rels}.</li>
 * </ul>
 * Statements with the same type and box share one branch (their predicates joined by OR), and
 * relation statements with the same box share one member lookup.
 *
 * <p><b>Areas</b> ({@code {{geocodeArea:...}}} with {@code (area.a)} or {@code (area)}; PLAN.md
 * D18, measured on Overpass 0.7.62). Area A is the way's or relation's geometry in
 * {@code postpass_polygon}, B its bounding box (looked up beforehand, so the planner sees real
 * numbers; the exact tests are written so that they cannot become index conditions, see
 * {@link #inside}):
 * <ul>
 * <li>node: in A or on its border ({@code ST_Intersects});</li>
 * <li>way: a part of the way lies strictly inside A (interiors intersect: a way that only
 * touches the border, or runs along it, or encloses A, does not match); for closed ways in
 * {@code postpass_polygon} this is tested on the outline;</li>
 * <li>relation: tag-first. The relations matching the tags (a scan of {@code planet_osm_rels})
 * with a member node in A, a member way matching the way rule, an untagged member node that is
 * a vertex inside A of one of its member line ways, or a route, multipolygon or boundary
 * geometry matching the way rule.</li>
 * </ul>
 */
final class Translator {
    /** Ids per array in the member lookup (relations research, recipe A). */
    static final int CHUNK = 500;

    /**
     * One set as the evaluation sees it: a query statement's result, the members of its objects,
     * or (with {@code area} set) the area of a geocodeArea statement.
     */
    private record Term(Query query, boolean members, Ast.GeocodeArea area) {
        Term(Query query, boolean members) {
            this(query, members, null);
        }
    }

    /**
     * What a program prints.
     *
     * @param queries the queries whose results are printed, in order
     * @param areas for each of them with an area filter, the geocodeArea statement whose area it uses
     */
    record Delivered(List<Query> queries, Map<Query, Ast.GeocodeArea> areas) {
        /** The distinct search texts of the areas used, in order of first use. */
        List<String> areaNames() {
            Set<String> names = new LinkedHashSet<>();
            for (Query q : queries) {
                Ast.GeocodeArea g = areas.get(q);
                if (g != null) {
                    names.add(g.name());
                }
            }
            return new ArrayList<>(names);
        }
    }

    private final Ast.Program program;
    private final Map<Term, Statement> printedBy = new LinkedHashMap<>();
    private final Map<String, Ast.GeocodeArea> namedAreas = new HashMap<>();
    private final Map<Query, Ast.GeocodeArea> areaOf = new LinkedHashMap<>();
    private boolean anyOut;

    private Translator(Ast.Program program) {
        this.program = program;
    }

    /** The queries whose results are printed, in order; throws when the output cannot be honoured. */
    static List<Query> delivered(Ast.Program program) {
        return evaluate(program).queries();
    }

    /** The queries whose results are printed and the areas they use; throws when the output cannot be honoured. */
    static Delivered evaluate(Ast.Program program) {
        Translator t = new Translator(program);
        List<Query> queries = t.run();
        Map<Query, Ast.GeocodeArea> areas = new LinkedHashMap<>();
        for (Query q : queries) {
            if (t.areaOf.containsKey(q)) {
                areas.put(q, t.areaOf.get(q));
            }
        }
        return new Delivered(queries, areas);
    }

    private List<Query> run() {
        Set<Term> current = new LinkedHashSet<>();
        for (Statement s : program.statements()) {
            current = eval(s, current, 0);
        }
        if (!anyOut) {
            for (Term t : current) {
                if (t.area() == null) {
                    printedBy.putIfAbsent(t, null);
                }
            }
        }
        Set<Query> out = new LinkedHashSet<>();
        for (Map.Entry<Term, Statement> e : printedBy.entrySet()) {
            Term t = e.getKey();
            if (t.area() != null) {
                Statement at = e.getValue();
                throw new OverpassQlException(at.line(), at.column(), tr("This prints an area ({0}), not OSM objects. The plugin "
                        + "downloads objects only; use the area in an (area.a) filter.", "{{geocodeArea:...}}"));
            }
            if (t.members() && !printedBy.containsKey(new Term(t.query(), false))) {
                Statement at = e.getValue() != null ? e.getValue() : t.query();
                throw new OverpassQlException(at.line(), at.column(), tr("This prints only the members of the objects found "
                        + "(nodes of ways, members of relations), not the objects themselves. The plugin downloads the objects "
                        + "with their members; write (._;>;); or out; >; out; instead."));
            }
            if (!t.members()) {
                out.add(t.query());
            }
        }
        if (out.isEmpty()) {
            Statement last = program.statements().get(program.statements().size() - 1);
            Ast.GeocodeArea area = null;
            for (Statement s : program.statements()) {
                if (s instanceof Ast.GeocodeArea g) {
                    area = g;
                }
            }
            if (area != null && !hasQuery(program.statements())) {
                throw new OverpassQlException(last.line(), last.column(), tr("The query prints no objects: it defines an area ({0}) "
                        + "but has no query statement that uses it, such as {1}.", "{{geocodeArea:...}}",
                        "node[amenity=library](" + (area.set() == null ? "area" : "area." + area.set()) + ")"));
            }
            throw new OverpassQlException(last.line(), last.column(), tr("The query prints no objects: out comes before any query statement."));
        }
        return new ArrayList<>(out);
    }

    /** True when {@code statements} hold a query statement, also inside a union. */
    private static boolean hasQuery(List<Statement> statements) {
        for (Statement s : statements) {
            if (s instanceof Query || s instanceof Ast.Union u && hasQuery(u.members())) {
                return true;
            }
        }
        return false;
    }

    /**
     * The set {@code s} leaves in {@code _}. The sets returned are never changed afterwards, so
     * a union member that hands back the set it was given ({@code ._}, {@code out}) adds nothing.
     */
    private Set<Term> eval(Statement s, Set<Term> current, int depth) {
        if (s instanceof Ast.GeocodeArea g) {
            if (g.set() != null) {
                namedAreas.put(g.set(), g);
                return current; // ->.a leaves _ as it was
            }
            Set<Term> r = new LinkedHashSet<>();
            r.add(new Term(null, false, g));
            return r;
        }
        if (s instanceof Query q) {
            if (q.area() != null) {
                areaOf.put(q, areaFor(q, current));
            }
            Set<Term> r = new LinkedHashSet<>();
            r.add(new Term(q, false));
            return r;
        }
        if (s instanceof Ast.Union u) {
            if (depth >= Parser.MAX_DEPTH) {
                // The parser already refuses this; a second guard so that eval cannot overflow the stack.
                throw new OverpassQlException(u.line(), u.column(), tr("The ( ... ); blocks are nested more than {0} deep. "
                        + "That is not supported.", Parser.MAX_DEPTH));
            }
            Set<Term> result = new LinkedHashSet<>();
            Set<Term> inner = current;
            Set<Term> added = null;
            for (Statement m : u.members()) {
                inner = eval(m, inner, depth + 1);
                if (inner != added) {
                    result.addAll(inner);
                    added = inner;
                }
            }
            return result;
        }
        if (s instanceof Ast.Item) {
            return current;
        }
        if (s instanceof Ast.RecurseDown) {
            Set<Term> r = new LinkedHashSet<>();
            for (Term t : current) {
                if (t.area() == null) { // an area has no members
                    r.add(new Term(t.query(), true));
                }
            }
            return r;
        }
        // out
        anyOut = true;
        for (Term t : current) {
            printedBy.putIfAbsent(t, s);
        }
        return current;
    }

    /**
     * The geocodeArea statement whose area {@code q}'s area filter reads: the latest one written
     * to the named set (the parser has checked that there is one), or for {@code (area)} the one
     * in the default set, which must hold nothing else.
     */
    private Ast.GeocodeArea areaFor(Query q, Set<Term> current) {
        Ast.AreaFilter f = q.area();
        if (f.set() != null) {
            return namedAreas.get(f.set());
        }
        Ast.GeocodeArea found = null;
        boolean other = false;
        for (Term t : current) {
            if (t.area() != null) {
                found = t.area();
            } else {
                other = true;
            }
        }
        if (found == null && !other) {
            throw new OverpassQlException(f.line(), f.column(), tr("(area) reads the default set, which is empty here: Overpass "
                    + "would find nothing. Name the area instead: write {0} and use (area.a).", "{{geocodeArea:...}}->.a;"));
        }
        if (found == null || other) {
            throw new OverpassQlException(f.line(), f.column(), tr("(area) reads the default set, which here holds the result of "
                    + "the statement before it, not an area: Overpass would find nothing. Name the area instead: write {0} and "
                    + "use (area.a).", "{{geocodeArea:...}}->.a;"));
        }
        return found;
    }

    // ------------------------------------------------------------------ SQL

    /** The statements of one type with the same box, or the same area (then {@link #area} is its number, from 1). */
    private static final class Group {
        final Bbox bbox;
        final int area;
        final List<Query> queries = new ArrayList<>();

        Group(Bbox bbox, int area) {
            this.bbox = bbox;
            this.area = area;
        }
    }

    /**
     * The SQL for the queries, with {@code {{bbox}}} left for the download area.
     *
     * @param queries the printed query statements
     * @param global the {@code [bbox:...]} setting, or null
     * @param label the label for the first line (already one line)
     */
    static String sql(List<Query> queries, Bbox global, String label) {
        return sql(new Delivered(queries, Map.of()), global, label, name -> null);
    }

    /**
     * The SQL for the printed queries, with {@code {{bbox}}} left for the download area.
     *
     * @param delivered the printed query statements and the areas they use
     * @param global the {@code [bbox:...]} setting, or null
     * @param label the label for the first line (already one line)
     * @param areas the looked-up area for a search text, or null when it has not been looked up:
     *        the SQL then shows {@code ?} for its id and box and must not be sent
     */
    static String sql(Delivered delivered, Bbox global, String label, Function<String, OverpassQl.Area> areas) {
        List<String> areaNames = delivered.areaNames();
        Map<String, Group> nodes = new LinkedHashMap<>();
        Map<String, Group> ways = new LinkedHashMap<>();
        Map<String, Group> rels = new LinkedHashMap<>();
        for (Query q : delivered.queries()) {
            Ast.GeocodeArea ga = delivered.areas().get(q);
            int area = ga == null ? 0 : areaNames.indexOf(ga.name()) + 1;
            Bbox b = area > 0 ? null : q.bbox() != null ? q.bbox() : global;
            if (b == null && area == 0) {
                checkPlanetWide(q);
            }
            String key = area > 0 ? "area " + area : b == null ? "" : b.key();
            if (q.types().contains(Type.NODE)) {
                nodes.computeIfAbsent(key, k -> new Group(b, area)).queries.add(q);
            }
            if (q.types().contains(Type.WAY)) {
                ways.computeIfAbsent(key, k -> new Group(b, area)).queries.add(q);
            }
            if (q.types().contains(Type.RELATION)) {
                rels.computeIfAbsent(key, k -> new Group(b, area)).queries.add(q);
            }
        }
        List<String> comments = new ArrayList<>();
        List<String> ctes = new ArrayList<>();
        List<String> boxes = new ArrayList<>();
        for (int i = 0; i < areaNames.size(); i++) {
            OverpassQl.Area a = areas.apply(areaNames.get(i));
            comments.add(areaComment(i + 1, areaNames.get(i), a));
            ctes.add("pp_a" + (i + 1) + " AS MATERIALIZED (SELECT geom FROM postpass_polygon WHERE osm_type = "
                    + (a == null ? "'?' AND osm_id = ?" : "'" + a.type() + "' AND osm_id = " + a.id()) + ")");
            boxes.add(a == null ? "?bbox of area " + (i + 1) + "?" : a.box());
        }
        List<String> branches = new ArrayList<>();
        for (Group g : nodes.values()) {
            if (g.area > 0) {
                branches.add("SELECT p.osm_type, p.osm_id FROM postpass_point AS p, pp_a" + g.area + " AS a WHERE "
                        + predicate(g.queries, "p.tags", true) + " AND p.geom && " + boxes.get(g.area - 1) + " AND " + inside("p.geom"));
                continue;
            }
            String p = predicate(g.queries, "tags", g.bbox == null);
            branches.add("SELECT osm_type, osm_id FROM postpass_point WHERE " + p
                    + (g.bbox == null ? "" : " AND geom && " + box(g.bbox)));
        }
        for (Group g : ways.values()) {
            if (g.area > 0) {
                String b = boxes.get(g.area - 1);
                String a = " AS a WHERE ";
                branches.add("SELECT l.osm_type, l.osm_id FROM postpass_line AS l, pp_a" + g.area + a + "l.osm_type = 'W' AND "
                        + predicate(g.queries, "l.tags", true) + " AND l.geom && " + b + " AND " + crossing("l.geom", true));
                branches.add("SELECT p.osm_type, p.osm_id FROM postpass_polygon AS p, pp_a" + g.area + a + "p.osm_type = 'W' AND "
                        + predicate(g.queries, "p.tags", true) + " AND p.geom && " + b + " AND " + crossing("ST_Boundary(p.geom)", false));
                continue;
            }
            String p = predicate(g.queries, "tags", g.bbox == null);
            if (g.bbox == null) {
                branches.add("SELECT osm_type, osm_id FROM postpass_line WHERE osm_type = 'W' AND " + p);
                branches.add("SELECT osm_type, osm_id FROM postpass_polygon WHERE osm_type = 'W' AND " + p);
            } else {
                String b = box(g.bbox);
                branches.add("SELECT osm_type, osm_id FROM postpass_line WHERE osm_type = 'W' AND " + p
                        + " AND ST_Intersects(geom, " + b + ")");
                branches.add("SELECT osm_type, osm_id FROM postpass_polygon WHERE osm_type = 'W' AND " + p
                        + " AND geom && " + b + " AND ST_Intersects(ST_Boundary(geom), " + b + ")");
            }
        }
        int n = 0;
        // candidate relations per distinct tag predicate: areas with the same predicate share one scan of planet_osm_rels
        Map<String, String> candidates = new LinkedHashMap<>();
        for (Group g : rels.values()) {
            if (g.area > 0) {
                String p = predicate(g.queries, "r.tags", true);
                String cands = candidates.get(p);
                if (cands == null) {
                    cands = "pp_r" + (candidates.size() + 1);
                    candidates.put(p, cands);
                    ctes.add(cands + " AS MATERIALIZED (SELECT r.id, planet_osm_member_ids(r.members, 'N'::character(1)) AS n, "
                            + "planet_osm_member_ids(r.members, 'W'::character(1)) AS w FROM planet_osm_rels AS r WHERE " + p + ")");
                }
                branches.addAll(areaRelationBranches(cands, "pp_a" + g.area, boxes.get(g.area - 1)));
                continue;
            }
            String p = predicate(g.queries, "r.tags", g.bbox == null);
            if (g.bbox == null) {
                branches.add("SELECT 'R' AS osm_type, r.id AS osm_id FROM planet_osm_rels AS r WHERE " + p);
                continue;
            }
            n++;
            String b = box(g.bbox);
            ctes.addAll(memberCtes(n, b));
            branches.add("SELECT 'R' AS osm_type, r.id AS osm_id FROM postpass_line AS g JOIN planet_osm_rels AS r ON r.id = g.osm_id"
                    + " WHERE g.osm_type = 'R' AND ST_Intersects(g.geom, " + b + ") AND " + p);
            branches.add("SELECT 'R' AS osm_type, r.id AS osm_id FROM postpass_polygon AS g JOIN planet_osm_rels AS r ON r.id = g.osm_id"
                    + " WHERE g.osm_type = 'R' AND g.geom && " + b + " AND ST_Intersects(ST_Boundary(g.geom), " + b + ") AND " + p);
            branches.add(memberBranch("N", "pp_nc" + n, p));
            branches.add(memberBranch("W", "pp_wc" + n, p));
        }
        StringBuilder sb = new StringBuilder();
        sb.append("-- ").append(label).append('\n');
        for (String c : comments) {
            sb.append(c).append('\n');
        }
        if (!ctes.isEmpty()) {
            sb.append("WITH ").append(String.join(",\n", ctes)).append('\n');
        }
        sb.append(String.join("\nUNION ALL\n", branches));
        return sb.toString();
    }

    /**
     * The exact test "in A or on its border" for a geometry column. {@code ST_Force2D} (a no-op on
     * this 2D data) keeps PostGIS from turning the test into an index condition on the area's
     * geometry, whose size Postgres cannot know when it plans; the index condition is then the
     * area's bounding box, a literal Postgres can estimate, so it can choose between the tag index
     * and the spatial index by their real selectivity (Germany, libraries: 3.7 s instead of 44 s).
     * The area's geometry stays the same argument in every row, so PostGIS prepares it once.
     */
    static String inside(String geom) {
        return "ST_Intersects(a.geom, ST_Force2D(" + geom + "))";
    }

    /**
     * The way rule for a line (a way, the outline of a closed way, a relation's geometry): it has
     * a part strictly inside A, that is the interiors intersect (measured: a way that only
     * touches the border at a point, runs along it, or encloses A, is not matched by Overpass).
     * {@code ST_ContainsProperly} answers the common case, a way wholly inside, with the prepared
     * area; only ways that reach the border get the (unprepared) {@code ST_Touches}.
     *
     * @param column true when {@code line} is a plain column (then the first test must not become
     *        an index condition, see {@link #inside})
     */
    static String crossing(String line, boolean column) {
        return (column ? inside(line) : "ST_Intersects(a.geom, " + line + ")") + " AND (ST_ContainsProperly(a.geom, " + line
                + ") OR NOT ST_Touches(a.geom, " + line + "))";
    }

    /** The branches finding the candidate relations {@code cands} (from {@code planet_osm_rels}) in area {@code area}. */
    private static List<String> areaRelationBranches(String cands, String area, String b) {
        String head = "SELECT 'R' AS osm_type, c.id AS osm_id FROM ";
        List<String> br = new ArrayList<>();
        // the route, multipolygon or boundary geometry (covers untagged member ways of those)
        br.add(head + cands + " AS c JOIN postpass_line AS g ON g.osm_type = 'R' AND g.osm_id = c.id, " + area
                + " AS a WHERE g.geom && " + b + " AND " + crossing("g.geom", true));
        br.add(head + cands + " AS c JOIN postpass_polygon AS g ON g.osm_type = 'R' AND g.osm_id = c.id, " + area
                + " AS a WHERE g.geom && " + b + " AND " + crossing("ST_Boundary(g.geom)", false));
        // tagged member nodes
        br.add(head + "(SELECT id, unnest(n) AS mid FROM " + cands + ") AS c JOIN postpass_point AS n ON n.osm_type = 'N' AND "
                + "n.osm_id = c.mid, " + area + " AS a WHERE n.geom && " + b + " AND " + inside("n.geom"));
        // tagged member line ways, and untagged member nodes that are their vertices inside A (by position: exact for lines)
        br.add(head + "(SELECT id, n, unnest(w) AS mid FROM " + cands + ") AS c JOIN postpass_line AS l ON l.osm_type = 'W' AND "
                + "l.osm_id = c.mid, " + area + " AS a WHERE l.geom && " + b + " AND (" + crossing("l.geom", true)
                + " OR c.n IS NOT NULL AND EXISTS (SELECT 1 FROM planet_osm_ways AS pw, ST_DumpPoints(l.geom) AS d"
                + " WHERE pw.id = l.osm_id AND ST_NPoints(l.geom) = array_length(pw.nodes, 1)"
                + " AND pw.nodes[d.path[array_upper(d.path, 1)]] = ANY (c.n) AND ST_Intersects(a.geom, d.geom)))");
        // tagged member closed ways, by their outline
        br.add(head + "(SELECT id, unnest(w) AS mid FROM " + cands + ") AS c JOIN postpass_polygon AS p ON p.osm_type = 'W' AND "
                + "p.osm_id = c.mid, " + area + " AS a WHERE p.geom && " + b + " AND " + crossing("ST_Boundary(p.geom)", false));
        return br;
    }

    /** {@code -- area n: "name" = relation 123}, one harmless line. */
    private static String areaComment(int n, String name, OverpassQl.Area a) {
        String what = a == null ? "looked up when the query runs (Nominatim, then Postpass); shown as ? until then"
                : (a.type() == 'R' ? "relation " : "way ") + a.id();
        return "-- area " + n + ": " + OverpassQl.oneLine(name) + " = " + what;
    }

    private static String box(Bbox b) {
        if (b.downloadArea()) {
            return "{{bbox}}";
        }
        return BboxPlaceholders.box(new Bounds(b.s(), b.w(), b.n(), b.e(), false));
    }

    /** Planet-wide statements must have a filter an index can serve: a key regex alone would scan every object. */
    private static void checkPlanetWide(Query q) {
        boolean indexable = q.filters().stream().anyMatch(f -> f.kind().impliesKey() && f.kind() != Ast.FilterKind.KEY_REGEX);
        if (!indexable) {
            throw new OverpassQlException(q.line(), q.column(), tr("A key regular expression ([~\"key\"~\"value\"]) needs a "
                    + "bounding box, or another filter such as [key] or [key=value]: without one Postpass would read every object."));
        }
    }

    private static List<String> memberCtes(int n, String b) {
        List<String> c = new ArrayList<>();
        c.add("pp_w" + n + " AS MATERIALIZED (\n"
                + "  SELECT osm_id, geom, false AS area FROM postpass_line WHERE osm_type = 'W' AND ST_Intersects(geom, " + b + ")\n"
                + "  UNION ALL\n"
                + "  SELECT osm_id, geom, true FROM postpass_polygon WHERE osm_type = 'W' AND geom && " + b
                + " AND ST_Intersects(ST_Boundary(geom), " + b + ")\n)");
        c.add("pp_n" + n + " AS (\n"
                + "  SELECT osm_id AS id FROM postpass_point WHERE geom && " + b + "\n"
                + "  UNION\n"
                + "  SELECT pw.nodes[d.path[array_upper(d.path, 1)]] FROM pp_w" + n + " AS w JOIN planet_osm_ways AS pw ON pw.id = w.osm_id,"
                + " ST_DumpPoints(w.geom) AS d\n"
                + "  WHERE NOT w.area AND ST_NPoints(w.geom) = array_length(pw.nodes, 1) AND d.geom && " + b + "\n"
                + "  UNION\n"
                + "  SELECT unnest(pw.nodes) FROM pp_w" + n + " AS w JOIN planet_osm_ways AS pw ON pw.id = w.osm_id\n"
                + "  WHERE w.area OR ST_NPoints(w.geom) <> array_length(pw.nodes, 1)\n)");
        c.add("pp_nc" + n + " AS (SELECT array_agg(id) AS ids FROM (SELECT id, (row_number() OVER ()) / " + CHUNK
                + " AS c FROM pp_n" + n + ") AS x GROUP BY c)");
        c.add("pp_wc" + n + " AS (SELECT array_agg(osm_id) AS ids FROM (SELECT osm_id, (row_number() OVER ()) / " + CHUNK
                + " AS c FROM pp_w" + n + ") AS x GROUP BY c)");
        return c;
    }

    private static String memberBranch(String type, String chunks, String p) {
        String cond = "planet_osm_member_ids(r.members, '" + type + "'::character(1)) && c.ids";
        return "SELECT 'R' AS osm_type, r.id AS osm_id FROM " + chunks + " AS c, planet_osm_rels AS r WHERE "
                + cond + " AND " + cond + " AND " + cond + " AND " + p;
    }

    // ------------------------------------------------------------------ predicates

    /** The OR of the statements' predicates (each the AND of its filters), parenthesised. */
    static String predicate(List<Query> queries, String col, boolean planetWide) {
        Set<String> ors = new LinkedHashSet<>();
        for (Query q : queries) {
            List<String> ands = new ArrayList<>();
            for (TagFilter f : q.filters()) {
                ands.add(filter(f, col, planetWide));
            }
            ors.add(String.join(" AND ", ands));
        }
        if (ors.size() == 1) {
            return "(" + ors.iterator().next() + ")";
        }
        List<String> wrapped = new ArrayList<>();
        for (String o : ors) {
            wrapped.add("(" + o + ")");
        }
        return "(" + String.join(" OR ", wrapped) + ")";
    }

    /**
     * One filter as SQL on the jsonb column {@code col}, with exactly Overpass's meaning:
     * <ul>
     * <li>{@code [k]}: {@code col ? 'k'}; {@code [!k]}: {@code NOT (col ? 'k')}</li>
     * <li>{@code [k=v]}: {@code col @> '{"k":"v"}'} (served by the GIN index on tags);
     * {@code [k!=v]}: its negation, which is true without the key</li>
     * <li>{@code [k~re]}: {@code col->>'k' ~ 're'} ({@code ~*} with {@code ,i}), with
     * {@code col ? 'k'} in front when there is no box, for the index; {@code [k!~re]}:
     * {@code NOT COALESCE(col->>'k' ~ 're', false)}, true without the key</li>
     * <li>{@code [~kre~vre]}: some tag with key matching kre and value matching vre</li>
     * </ul>
     */
    static String filter(TagFilter f, String col, boolean planetWide) {
        String k = Sql.literal(f.key());
        String op = f.ignoreCase() ? " ~* " : " ~ ";
        switch (f.kind()) {
        case HAS:
            return col + " ? " + k;
        case NOT_HAS:
            return "NOT (" + col + " ? " + k + ")";
        case EQ:
            return col + " @> " + Sql.jsonObject(f.key(), f.value());
        case NEQ:
            return "NOT (" + col + " @> " + Sql.jsonObject(f.key(), f.value()) + ")";
        case REGEX:
            String match = col + "->>" + k + op + Sql.literal(RegexConverter.toPostgres(f.value()));
            return planetWide ? col + " ? " + k + " AND " + match : match;
        case NOT_REGEX:
            return "NOT COALESCE(" + col + "->>" + k + op + Sql.literal(RegexConverter.toPostgres(f.value())) + ", false)";
        default:
            return "EXISTS (SELECT 1 FROM jsonb_each_text(" + col + ") AS t(k, v) WHERE t.k" + op
                    + Sql.literal(RegexConverter.toPostgres(f.key())) + " AND t.v" + op
                    + Sql.literal(RegexConverter.toPostgres(f.value())) + ")";
        }
    }
}
