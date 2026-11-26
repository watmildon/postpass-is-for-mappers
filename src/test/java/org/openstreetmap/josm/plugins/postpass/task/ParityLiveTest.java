// SPDX-License-Identifier: MIT
package org.openstreetmap.josm.plugins.postpass.task;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringReader;
import java.io.StringWriter;
import java.lang.reflect.Constructor;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import javax.swing.SwingUtilities;

import jakarta.json.JsonArrayBuilder;
import jakarta.json.JsonObject;
import jakarta.json.JsonObjectBuilder;
import jakarta.json.JsonReader;
import jakarta.json.JsonValue;
import jakarta.json.JsonWriter;
import jakarta.json.stream.JsonGenerator;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.openstreetmap.josm.data.Bounds;
import org.openstreetmap.josm.data.osm.DataSet;
import org.openstreetmap.josm.data.osm.OsmPrimitive;
import org.openstreetmap.josm.data.osm.PrimitiveId;
import org.openstreetmap.josm.data.osm.Relation;
import org.openstreetmap.josm.data.osm.Way;
import org.openstreetmap.josm.data.preferences.JosmUrls;
import org.openstreetmap.josm.gui.MainApplication;
import org.openstreetmap.josm.gui.layer.Layer;
import org.openstreetmap.josm.gui.layer.MainLayerManager;
import org.openstreetmap.josm.gui.layer.OsmDataLayer;
import org.openstreetmap.josm.gui.progress.NullProgressMonitor;
import org.openstreetmap.josm.gui.util.GuiHelper;
import org.openstreetmap.josm.io.OsmWriter;
import org.openstreetmap.josm.io.OsmWriterFactory;
import org.openstreetmap.josm.plugins.postpass.JosmTestSetup;
import org.openstreetmap.josm.plugins.postpass.JsonSupport;
import org.openstreetmap.josm.plugins.postpass.io.PostpassClient;
import org.openstreetmap.josm.plugins.postpass.query.BboxPlaceholders;
import org.openstreetmap.josm.plugins.postpass.query.PostpassQuery;
import org.openstreetmap.josm.spi.preferences.Config;
import org.openstreetmap.josm.tools.Logging;

/**
 * Live parity experiment: for each query pair, the dataset JOSM's own Overpass download makes
 * and the layer this plugin makes through its real pipeline ({@link PostpassQueryTask} ->
 * {@link FetchPlan} -> {@link RefetchLauncher} -> JOSM's download tasks), compared object by object.
 *
 * <b>Network.</b> Tagged {@code live}: the default {@code test} task excludes it; run it with
 * {@code ./gradlew liveParity -Pparity.out=<dir>}. It talks to the owner's private Overpass
 * instance (see {@link ParityOverpass}; the URL is never written anywhere), to the public Postpass
 * (strictly one request at a time) and to the public OSM API (JOSM's own readers).
 */
@Tag("live")
class ParityLiveTest {

    /** Karlsruhe, Marktplatz to the Schloss: about 800 m x 720 m. */
    static final Bounds BOUNDS = new Bounds(49.0060, 8.3980, 49.0125, 8.4090);

    private static final AtomicInteger POSTPASS_REQUESTS = new AtomicInteger();

    static List<ParityCompare.QueryDef> queries() {
        List<ParityCompare.QueryDef> q = new ArrayList<>();
        Set<String> point = Set.of("point");
        Set<String> line = Set.of("line");
        Set<String> polygon = Set.of("polygon");
        Set<String> all = Set.of("point", "line", "polygon");
        q.add(new ParityCompare.QueryDef("Q01", "nodes by tag: restaurants",
                "  node[\"amenity\"=\"restaurant\"];",
                "-- restaurants (nodes)\nSELECT osm_type, osm_id FROM postpass_point\n"
                        + "WHERE tags->>'amenity' = 'restaurant' AND ST_Intersects(geom, {{bbox}})",
                point, "N", t -> "restaurant".equals(t.get("amenity"))));
        q.add(new ParityCompare.QueryDef("Q02", "ways by tag: pedestrian streets (line table)",
                "  way[\"highway\"=\"pedestrian\"];",
                "-- pedestrian ways\nSELECT osm_type, osm_id FROM postpass_line\n"
                        + "WHERE osm_type = 'W' AND tags->>'highway' = 'pedestrian' AND ST_Intersects(geom, {{bbox}})",
                line, "W", t -> "pedestrian".equals(t.get("highway"))));
        q.add(new ParityCompare.QueryDef("Q03", "nwr by tag: parking",
                "  nwr[\"amenity\"=\"parking\"];",
                "-- parking (nwr)\nSELECT osm_type, osm_id FROM postpass_pointlinepolygon\n"
                        + "WHERE tags->>'amenity' = 'parking' AND ST_Intersects(geom, {{bbox}})",
                all, "NWR", t -> "parking".equals(t.get("amenity"))));
        q.add(new ParityCompare.QueryDef("Q04", "key exists: shop=*",
                "  nwr[\"shop\"];",
                "-- shops (any value)\nSELECT osm_type, osm_id FROM postpass_pointlinepolygon\n"
                        + "WHERE tags ? 'shop' AND ST_Intersects(geom, {{bbox}})",
                all, "NWR", t -> t.containsKey("shop")));
        Set<String> drinks = Set.of("cafe", "bar", "pub", "biergarten");
        q.add(new ParityCompare.QueryDef("Q05", "regex / multi-value: cafe|bar|pub|biergarten",
                "  nwr[\"amenity\"~\"^(cafe|bar|pub|biergarten)$\"];",
                "-- cafes, bars, pubs, beer gardens\nSELECT osm_type, osm_id FROM postpass_pointlinepolygon\n"
                        + "WHERE tags->>'amenity' IN ('cafe', 'bar', 'pub', 'biergarten') AND ST_Intersects(geom, {{bbox}})",
                all, "NWR", t -> drinks.contains(t.get("amenity"))));
        q.add(new ParityCompare.QueryDef("Q06", "areas: buildings (closed ways and multipolygons)",
                "  way[\"building\"];\n  relation[\"building\"];",
                "-- buildings\nSELECT osm_type, osm_id FROM postpass_polygon\n"
                        + "WHERE tags ? 'building' AND ST_Intersects(geom, {{bbox}})",
                polygon, "WR", t -> t.containsKey("building")));
        q.add(new ParityCompare.QueryDef("Q07", "areas: landuse (closed ways and multipolygons)",
                "  way[\"landuse\"];\n  relation[\"landuse\"];",
                "-- landuse\nSELECT osm_type, osm_id FROM postpass_polygon\n"
                        + "WHERE tags ? 'landuse' AND ST_Intersects(geom, {{bbox}})",
                polygon, "WR", t -> t.containsKey("landuse")));
        q.add(new ParityCompare.QueryDef("Q08", "route relations: tram routes",
                "  relation[\"route\"=\"tram\"];",
                "-- tram routes\nSELECT osm_type, osm_id FROM postpass_line\n"
                        + "WHERE osm_type = 'R' AND tags->>'route' = 'tram' AND ST_Intersects(geom, {{bbox}})",
                line, "R", t -> "tram".equals(t.get("route"))));
        q.add(new ParityCompare.QueryDef("Q09", "ways crossing the bbox edge: tram tracks",
                "  way[\"railway\"=\"tram\"];",
                "-- tram tracks\nSELECT osm_type, osm_id FROM postpass_line\n"
                        + "WHERE osm_type = 'W' AND tags->>'railway' = 'tram' AND ST_Intersects(geom, {{bbox}})",
                line, "W", t -> "tram".equals(t.get("railway"))));
        q.add(new ParityCompare.QueryDef("Q10", "non-area, non-route relations: stop areas",
                "  relation[\"public_transport\"=\"stop_area\"];",
                "-- stop areas\nSELECT osm_type, osm_id FROM postpass_pointlinepolygon\n"
                        + "WHERE osm_type = 'R' AND tags->>'public_transport' = 'stop_area' AND ST_Intersects(geom, {{bbox}})",
                all, "R", t -> "stop_area".equals(t.get("public_transport"))));
        // A small bbox wholly inside the Schlossgarten park polygon (way 8023823): its outline does not cross it.
        ParityCompare.QueryDef q11 = new ParityCompare.QueryDef("Q11", "area enclosing the bbox: leisure (inside the Schlossgarten)",
                "  way[\"leisure\"];\n  relation[\"leisure\"];",
                "-- leisure areas\nSELECT osm_type, osm_id FROM postpass_polygon\n"
                        + "WHERE tags ? 'leisure' AND ST_Intersects(geom, {{bbox}})",
                polygon, "WR", t -> t.containsKey("leisure"));
        q11.bounds = new Bounds(49.0152, 8.4021, 49.0164, 8.4037);
        q.add(q11);
        return q;
    }

    static Bounds bounds(ParityCompare.QueryDef q) {
        return q.bounds != null ? q.bounds : BOUNDS;
    }

    /** The query JOSM's Overpass wizard writes, with the {@code {{bbox}}} that OverpassDownloadReader fills in. */
    static String wizardQuery(String statement) {
        return "[out:xml][timeout:90][bbox:{{bbox}}];\n(\n" + statement + "\n);\n(._;>;);\nout meta;";
    }

    /** What OverpassDownloadReader puts for {@code {{bbox}}}: south,west,north,east as Java doubles. */
    static String overpassBbox(Bounds b) {
        return b.getMinLat() + "," + b.getMinLon() + "," + b.getMaxLat() + "," + b.getMaxLon();
    }

    // ------------------------------------------------------------------ setup

    private static void setUp() {
        JosmTestSetup.init();
        Config.setUrlsProvider(JosmUrls.getInstance());
        Logging.setLogLevel(Logging.LEVEL_WARN);
    }

    private static Path outDir() throws IOException {
        Path dir = Paths.get(System.getProperty("parity.out", "build/parity"));
        Files.createDirectories(dir.resolve("data"));
        return dir;
    }

    /** A Postpass client with the dev User-Agent; the three-argument constructor is package-private in {@code io}. */
    static PostpassClient devClient() {
        try {
            Constructor<PostpassClient> c = PostpassClient.class.getDeclaredConstructor(String.class, int.class, String.class);
            c.setAccessible(true);
            POSTPASS_REQUESTS.incrementAndGet();
            return c.newInstance("https://postpass.geofabrik.de/api/", 300, ParityOverpass.USER_AGENT);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Wait until the worker and the EDT have nothing left to do (the follow-up steps queue more work on both). */
    private static void drain() throws Exception {
        for (int i = 0; i < 5; i++) {
            MainApplication.worker.submit(() -> { }).get(20, TimeUnit.MINUTES);
            SwingUtilities.invokeAndWait(() -> { });
        }
    }

    private static void removeLayers() {
        GuiHelper.runInEDTAndWait(() -> {
            MainLayerManager lm = MainApplication.getLayerManager();
            for (Layer l : new ArrayList<>(lm.getLayers())) {
                lm.removeLayer(l);
            }
        });
    }

    /** The layer the plugin put the results in (RefetchLauncher's own rule), as a copy. */
    private static DataSet resultLayerCopy(List<PrimitiveId> results) {
        List<OsmDataLayer> layers = new ArrayList<>(MainApplication.getLayerManager().getLayersOfType(OsmDataLayer.class));
        OsmDataLayer edit = MainApplication.getLayerManager().getEditLayer();
        if (edit != null) {
            layers.remove(edit);
            layers.add(0, edit);
        }
        OsmDataLayer l = RefetchLauncher.layerHoldingResults(layers, OsmDataLayer::getDataSet, OsmDataLayer::isDownloadable, results);
        return l == null ? null : new DataSet(l.getDataSet());
    }

    // ------------------------------------------------------------------ the Postpass side

    static final class PostpassRun {
        PostpassQueryTask task;
        List<String> planSteps = new ArrayList<>();
        DataSet layer;
        String confirmQuestion;
        String error;
    }

    /** The real pipeline with default preferences: PostpassQueryTask.run() (realRun + finish -> RefetchLauncher.submit). */
    private static PostpassRun runPostpass(ParityCompare.QueryDef q) throws Exception {
        PostpassRun run = new PostpassRun();
        boolean referrers = Config.getPref().getBoolean(org.openstreetmap.josm.plugins.postpass.gui.PostpassPreferences.PREF_REFERRERS, false);
        boolean full = Config.getPref().getBoolean(org.openstreetmap.josm.plugins.postpass.gui.PostpassPreferences.PREF_FULL_RELATIONS, false);
        boolean parents = Config.getPref().getBoolean(org.openstreetmap.josm.plugins.postpass.gui.PostpassPreferences.PREF_PARENT_RELATIONS,
                org.openstreetmap.josm.plugins.postpass.gui.PostpassPreferences.DEFAULT_PARENT_RELATIONS);
        PostpassQuery query = new PostpassQuery(q.sql, bounds(q), true, false, referrers, full, parents, null);
        PostpassQueryTask task = new PostpassQueryTask(query, NullProgressMonitor.INSTANCE,
                () -> PostpassQueryTask.clientRunner(devClient()),
                question -> {
                    run.confirmQuestion = question; // the user would be asked; this run answers yes
                    return true;
                });
        run.task = task;
        task.run(); // not on the EDT: realRun here, finish() on the EDT, which calls RefetchLauncher.submit
        drain();
        if (task.getError() != null) {
            run.error = task.getError().getClass().getSimpleName() + ": " + task.getError().getMessage();
            return run;
        }
        if (task.getResult() == null) {
            run.error = "no result (decision " + task.getDecision() + ")";
            return run;
        }
        for (FetchPlan.Step s : task.fetchPlan().getSteps()) {
            run.planSteps.add(s.getKind() + " " + s.getIds().size() + " ids" + (s.isReferrers() ? " referrers" : "")
                    + (s.isFull() ? " full" : ""));
        }
        // An empty answer makes no layer at all ("Postpass returned no objects"): compare against nothing.
        run.layer = task.getResult().getIds().isEmpty() ? new DataSet() : resultLayerCopy(task.getResult().getIds());
        removeLayers();
        return run;
    }

    /**
     * The "Download relation members" variant. Deviation: instead of asking Postpass again, it
     * reuses the ids and parents of the default run and enters the pipeline at the same point
     * {@code PostpassQueryTask.finish()} does (FetchPlan.plan, then RefetchLauncher.submit on the EDT).
     */
    private static DataSet runFullVariant(ParityCompare.QueryDef q, PostpassRun base, List<String> steps) throws Exception {
        List<PrimitiveId> ids = base.task.getResult().getIds();
        PostpassQuery query = new PostpassQuery(q.sql, bounds(q), true, false, false, true, true, null);
        FetchPlan plan = FetchPlan.plan(ids, base.task.getParents(), true, false, true);
        for (FetchPlan.Step s : plan.getSteps()) {
            steps.add(s.getKind() + " " + s.getIds().size() + " ids" + (s.isFull() ? " full" : ""));
        }
        GuiHelper.runInEDTAndWait(() -> RefetchLauncher.submit(plan, ids, query));
        drain();
        DataSet ds = resultLayerCopy(ids);
        removeLayers();
        return ds;
    }

    // ------------------------------------------------------------------ the diagnostic query

    /**
     * Where Postpass holds the objects only one side matched, and how their geometry meets the
     * bbox: one request per 400 ids, strictly sequential. Not part of the plugin.
     */
    private static Map<String, List<ParityCompare.Diag>> diagnose(Set<String> keys, Bounds b) throws IOException {
        Map<String, List<ParityCompare.Diag>> out = new HashMap<>();
        List<String> list = new ArrayList<>(keys);
        for (int i = 0; i < list.size(); i += 400) {
            String sql = diagSql(list.subList(i, Math.min(list.size(), i + 400)), b);
            if (sql == null) {
                continue;
            }
            String body = devClient().interpreter(sql);
            try (JsonReader r = JsonSupport.JSON.createReader(new StringReader(body))) {
                for (JsonValue v : r.readObject().getJsonArray("result")) {
                    JsonObject row = v.asJsonObject();
                    String k = Character.toLowerCase(row.getString("osm_type").charAt(0)) + Long.toString(row.getJsonNumber("osm_id").longValue());
                    Map<String, String> tags = new LinkedHashMap<>();
                    if (!row.isNull("tags")) {
                        try (JsonReader tr = JsonSupport.JSON.createReader(new StringReader(row.getString("tags")))) {
                            for (Map.Entry<String, JsonValue> e : tr.readObject().entrySet()) {
                                tags.put(e.getKey(), e.getValue() instanceof jakarta.json.JsonString
                                        ? ((jakarta.json.JsonString) e.getValue()).getString() : e.getValue().toString());
                            }
                        }
                    }
                    out.computeIfAbsent(k, x -> new ArrayList<>()).add(new ParityCompare.Diag(row.getString("tbl"), tags,
                            bool(row, "hits"), bool(row, "edge_hits"), bool(row, "covers")));
                }
            }
        }
        return out;
    }

    private static Boolean bool(JsonObject row, String name) {
        if (!row.containsKey(name) || row.isNull(name)) {
            return null;
        }
        return row.get(name) == JsonValue.TRUE;
    }

    private static String diagSql(List<String> keys, Bounds b) {
        String box = BboxPlaceholders.expand("{{bbox}}", b);
        List<String> n = new ArrayList<>();
        List<String> w = new ArrayList<>();
        List<String> r = new ArrayList<>();
        for (String k : keys) {
            (k.charAt(0) == 'n' ? n : k.charAt(0) == 'w' ? w : r).add(k.substring(1));
        }
        List<String> branches = new ArrayList<>();
        String cols = "osm_type::text AS osm_type, osm_id::bigint AS osm_id, tags::text AS tags";
        if (!n.isEmpty()) {
            branches.add("SELECT 'point' AS tbl, " + cols + ", ST_Intersects(geom, " + box + ") AS hits, ST_Intersects(geom, " + box
                    + ") AS edge_hits, NULL::boolean AS covers FROM postpass_point WHERE osm_type = 'N' AND osm_id IN (" + String.join(",", n) + ")");
        }
        String wr = typeFilter(w, r);
        if (wr != null) {
            branches.add("SELECT 'line' AS tbl, " + cols + ", ST_Intersects(geom, " + box + ") AS hits, ST_Intersects(geom, " + box
                    + ") AS edge_hits, NULL::boolean AS covers FROM postpass_line WHERE " + wr);
            branches.add("SELECT 'polygon' AS tbl, " + cols + ", ST_Intersects(geom, " + box + ") AS hits, ST_Intersects(ST_Boundary(geom), "
                    + box + ") AS edge_hits, ST_Covers(geom, " + box + ") AS covers FROM postpass_polygon WHERE " + wr);
        }
        if (!r.isEmpty()) {
            branches.add("SELECT 'rels' AS tbl, 'R'::text AS osm_type, id::bigint AS osm_id, tags::text AS tags, NULL::boolean, NULL::boolean, "
                    + "NULL::boolean FROM planet_osm_rels WHERE id IN (" + String.join(",", r) + ")");
        }
        if (!w.isEmpty()) {
            branches.add("SELECT 'ways' AS tbl, 'W'::text AS osm_type, id::bigint AS osm_id, tags::text AS tags, NULL::boolean, NULL::boolean, "
                    + "NULL::boolean FROM planet_osm_ways WHERE id IN (" + String.join(",", w) + ")");
        }
        return branches.isEmpty() ? null : String.join("\nUNION ALL\n", branches);
    }

    private static String typeFilter(List<String> w, List<String> r) {
        List<String> parts = new ArrayList<>();
        if (!w.isEmpty()) {
            parts.add("(osm_type = 'W' AND osm_id IN (" + String.join(",", w) + "))");
        }
        if (!r.isEmpty()) {
            parts.add("(osm_type = 'R' AND osm_id IN (" + String.join(",", r) + "))");
        }
        return parts.isEmpty() ? null : String.join(" OR ", parts);
    }

    // ------------------------------------------------------------------ the experiment

    @Test
    void parity() throws Exception {
        setUp();
        Path out = outDir();
        ParityOverpass overpass = new ParityOverpass();
        overpass.healthCheck();
        List<JsonObject> summaries = new ArrayList<>();
        StringBuilder md = new StringBuilder();
        md.append("# Overpass vs Postpass parity (harness summary)\n\n");
        md.append("Bbox (S,W,N,E): ").append(overpassBbox(BOUNDS)).append("\n\n");

        String only = System.getProperty("parity.only", "");
        for (ParityCompare.QueryDef q : queries()) {
            if (!only.isBlank() && !List.of(only.split(",")).contains(q.id)) {
                continue;
            }
            JsonObjectBuilder jo = JsonSupport.JSON.createObjectBuilder();
            jo.add("id", q.id).add("title", q.title).add("bbox_swne", overpassBbox(bounds(q)))
                    .add("overpass_query", wizardQuery(q.statement)).add("postpass_sql", q.sql);
            int postpassBefore = POSTPASS_REQUESTS.get();
            try {
                // Overpass
                ParityOverpass.Ids matched = overpass.matchedIds(overpassBbox(bounds(q)), q.statement);
                DataSet o = overpass.dataset(bounds(q), wizardQuery(q.statement));
                jo.add("overpass_endpoint", overpass.lastLabel()).add("overpass_timestamp", String.valueOf(matched.timestamp));
                // Postpass, default preferences
                PostpassRun run = runPostpass(q);
                if (run.error != null || run.layer == null) {
                    jo.add("error", "Postpass run: " + (run.error != null ? run.error : "no layer holds the results"));
                    JsonObject failed = jo.build();
                    summaries.add(failed);
                    writeJson(failed, out.resolve(q.id + ".json"));
                    md.append("## ").append(q.id).append(" ").append(q.title).append("\n\nFAILED: ")
                            .append(run.error).append("\n\n");
                    continue;
                }
                Set<String> results = new LinkedHashSet<>();
                for (PrimitiveId id : run.task.getResult().getIds()) {
                    results.add(ParityCompare.key(id));
                }
                Set<String> parents = new LinkedHashSet<>();
                for (PrimitiveId id : run.task.getParents()) {
                    parents.add(ParityCompare.key(id));
                }
                String ppTime = run.task.getResult().getTimestamp();
                jo.add("postpass_timestamp", String.valueOf(ppTime)).add("parent_status", String.valueOf(run.task.getParentStatus()))
                        .add("parent_problem", String.valueOf(run.task.getParentProblem()))
                        .add("decision", String.valueOf(run.task.getDecision()))
                        .add("plan", strings(run.planSteps)).add("confirm_question", String.valueOf(run.confirmQuestion));

                // Variant: Download relation members
                DataSet full = null;
                List<String> fullSteps = new ArrayList<>();
                boolean hasRelations = results.stream().anyMatch(k -> k.charAt(0) == 'r');
                if (hasRelations) {
                    full = runFullVariant(q, run, fullSteps);
                }

                // Diagnostics for the matched-set differences
                Set<String> onlyEither = new LinkedHashSet<>(matched.keys);
                onlyEither.removeAll(results);
                Set<String> onlyP = new LinkedHashSet<>(results);
                onlyP.removeAll(matched.keys);
                onlyEither.addAll(onlyP);
                Map<String, List<ParityCompare.Diag>> diag = onlyEither.isEmpty() ? Map.of() : diagnose(onlyEither, bounds(q));

                ParityCompare.Inputs in = new ParityCompare.Inputs();
                in.query = q;
                in.bounds = bounds(q);
                in.overpass = o;
                in.overpassMatched = matched.keys;
                in.overpassTime = matched.timestamp == null ? null : Instant.parse(matched.timestamp);
                in.postpass = run.layer;
                in.postpassResults = results;
                in.postpassParents = parents;
                in.postpassTime = ppTime == null ? null : Instant.parse(ppTime);
                in.complete = full;
                in.diag = diag;
                ParityCompare.Report rep = ParityCompare.compare(in);
                jo.add("default", report(rep, in));
                if (full != null) {
                    ParityCompare.Inputs vin = new ParityCompare.Inputs();
                    vin.query = q;
                    vin.bounds = bounds(q);
                    vin.overpass = o;
                    vin.overpassMatched = matched.keys;
                    vin.overpassTime = in.overpassTime;
                    vin.postpass = full;
                    vin.postpassResults = results;
                    vin.postpassParents = parents;
                    vin.postpassTime = in.postpassTime;
                    vin.complete = full;
                    vin.diag = diag;
                    ParityCompare.Report vrep = ParityCompare.compare(vin);
                    jo.add("full_relations_variant", report(vrep, vin).add("plan", strings(fullSteps)));
                    write(full, out.resolve("data/" + q.id + "-postpass-fullrelations.osm"));
                }
                // Overpass-side facts about recursion and the global bbox
                int clipped = 0;
                for (Way w : o.getWays()) {
                    if (!w.isIncomplete() && w.hasIncompleteNodes()) {
                        clipped++;
                    }
                }
                int relIncomplete = 0;
                for (Relation r : o.getRelations()) {
                    if (!r.isIncomplete() && r.hasIncompleteMembers()) {
                        relIncomplete++;
                    }
                }
                jo.add("overpass_ways_with_missing_nodes", clipped).add("overpass_relations_with_incomplete_members", relIncomplete);
                write(o, out.resolve("data/" + q.id + "-overpass.osm"));
                write(run.layer, out.resolve("data/" + q.id + "-postpass.osm"));
                appendMarkdown(md, q, rep, in, full == null ? null : ParityCompare.compare(withLayer(in, full)));
            } catch (IOException e) {
                // ParityOverpass messages are status codes or class names; Postpass and OSM API are public.
                jo.add("error", e.getClass().getSimpleName() + ": " + e.getMessage());
                md.append("## ").append(q.id).append("\n\nFAILED: ").append(e.getMessage()).append("\n\n");
            }
            jo.add("postpass_requests", POSTPASS_REQUESTS.get() - postpassBefore);
            JsonObject result = jo.build();
            summaries.add(result);
            writeJson(result, out.resolve(q.id + ".json"));
        }
        md.append("## Endpoint events\n\n");
        for (String e : overpass.events()) {
            md.append("- ").append(e).append('\n');
        }
        md.append("\nPostpass requests in total: ").append(POSTPASS_REQUESTS.get()).append('\n');
        Files.writeString(out.resolve("summary.md"), md.toString(), StandardCharsets.UTF_8);
        JsonArrayBuilder arr = JsonSupport.JSON.createArrayBuilder();
        summaries.forEach(arr::add);
        writeJson(JsonSupport.JSON.createObjectBuilder().add("bbox_swne", overpassBbox(BOUNDS))
                .add("endpoint_events", strings(overpass.events())).add("postpass_requests", POSTPASS_REQUESTS.get())
                .add("queries", arr).build(), out.resolve("results.json"));
        assertNoSecretIn(out);
    }

    private static ParityCompare.Inputs withLayer(ParityCompare.Inputs in, DataSet layer) {
        ParityCompare.Inputs v = new ParityCompare.Inputs();
        v.query = in.query;
        v.bounds = in.bounds;
        v.overpass = in.overpass;
        v.overpassMatched = in.overpassMatched;
        v.overpassTime = in.overpassTime;
        v.postpass = layer;
        v.postpassResults = in.postpassResults;
        v.postpassParents = in.postpassParents;
        v.postpassTime = in.postpassTime;
        v.complete = layer;
        v.diag = in.diag;
        return v;
    }

    // ------------------------------------------------------------------ output

    private static JsonArrayBuilder strings(List<String> list) {
        JsonArrayBuilder a = JsonSupport.JSON.createArrayBuilder();
        list.forEach(a::add);
        return a;
    }

    private static JsonObjectBuilder counts(Map<String, int[]> m) {
        JsonObjectBuilder b = JsonSupport.JSON.createObjectBuilder();
        m.forEach((k, v) -> b.add(k, JsonSupport.JSON.createObjectBuilder().add("complete", v[0]).add("incomplete", v[1])));
        return b;
    }

    private static JsonObjectBuilder intMap(Map<String, Integer> m) {
        JsonObjectBuilder b = JsonSupport.JSON.createObjectBuilder();
        m.forEach(b::add);
        return b;
    }

    private static JsonObjectBuilder report(ParityCompare.Report rep, ParityCompare.Inputs in) {
        JsonArrayBuilder matchDiffs = JsonSupport.JSON.createArrayBuilder();
        for (ParityCompare.Diff d : rep.matchDiffs) {
            matchDiffs.add(diff(d, in));
        }
        JsonArrayBuilder layerDiffs = JsonSupport.JSON.createArrayBuilder();
        for (ParityCompare.Diff d : rep.layerDiffs) {
            layerDiffs.add(diff(d, in));
        }
        return JsonSupport.JSON.createObjectBuilder()
                .add("overpass_counts", counts(rep.overpassCounts))
                .add("postpass_counts", counts(rep.postpassCounts))
                .add("matched_overpass", intMap(rep.matchedOverpass))
                .add("matched_postpass", intMap(rep.matchedPostpass))
                .add("matched_both", rep.matchedBoth)
                .add("postpass_parents", strings(new ArrayList<>(in.postpassParents)))
                .add("relation_parents", strings(new ArrayList<>(rep.relationParents)))
                .add("match_causes_overpass_only", intMap(rep.causeCounts(rep.matchDiffs, "overpass-only")))
                .add("match_causes_postpass_only", intMap(rep.causeCounts(rep.matchDiffs, "postpass-only")))
                .add("layer_causes_overpass_only", intMap(rep.causeCounts(rep.layerDiffs, "overpass-only")))
                .add("layer_causes_postpass_only", intMap(rep.causeCounts(rep.layerDiffs, "postpass-only")))
                .add("layer_causes_both_present", intMap(rep.causeCounts(rep.layerDiffs, "both")))
                .add("shared_identical", rep.sharedSame)
                .add("relation_membership", strings(rep.relationMembership))
                .add("match_diffs", matchDiffs)
                .add("layer_diffs", layerDiffs);
    }

    private static JsonObjectBuilder diff(ParityCompare.Diff d, ParityCompare.Inputs in) {
        JsonObjectBuilder b = JsonSupport.JSON.createObjectBuilder().add("key", d.key).add("side", d.side).add("cause", d.cause)
                .add("detail", d.detail);
        OsmPrimitive o = ParityCompare.get(in.overpass, d.key);
        OsmPrimitive p = ParityCompare.get(in.postpass, d.key);
        if (o != null && !o.isIncomplete()) {
            b.add("overpass_version", o.getVersion()).add("overpass_edited", String.valueOf(o.getInstant()));
        }
        if (p != null && !p.isIncomplete()) {
            b.add("osmapi_version", p.getVersion()).add("osmapi_edited", String.valueOf(p.getInstant()));
        }
        OsmPrimitive t = o != null && !o.isIncomplete() ? o : p;
        if (t != null && !t.isIncomplete() && t.hasKeys()) {
            JsonObjectBuilder tags = JsonSupport.JSON.createObjectBuilder();
            t.getKeys().forEach(tags::add);
            b.add("tags", tags);
        }
        List<ParityCompare.Diag> rows = in.diag.get(d.key);
        if (rows != null) {
            JsonArrayBuilder a = JsonSupport.JSON.createArrayBuilder();
            for (ParityCompare.Diag x : rows) {
                a.add(x.table + " hits=" + x.hits + " edge=" + x.edgeHits + " covers=" + x.covers
                        + ("rels".equals(x.table) ? " type=" + x.tags.get("type") : ""));
            }
            b.add("postpass_rows", a);
        }
        return b;
    }

    private static void appendMarkdown(StringBuilder md, ParityCompare.QueryDef q, ParityCompare.Report rep, ParityCompare.Inputs in,
            ParityCompare.Report full) {
        md.append("## ").append(q.id).append(" ").append(q.title).append("\n\n");
        md.append("Overpass ").append(in.overpassTime).append(", Postpass ").append(in.postpassTime).append("\n\n");
        md.append("| | Overpass | Postpass default").append(full != null ? " | Postpass full relations" : "").append(" |\n|---|---|---")
                .append(full != null ? "|---" : "").append("|\n");
        for (String t : List.of("node", "way", "relation")) {
            md.append("| ").append(t).append("s (complete/incomplete) | ").append(cnt(rep.overpassCounts.get(t))).append(" | ")
                    .append(cnt(rep.postpassCounts.get(t)));
            if (full != null) {
                md.append(" | ").append(cnt(full.postpassCounts.get(t)));
            }
            md.append(" |\n");
        }
        md.append("| matched (n/w/r) | ").append(ntr(rep.matchedOverpass)).append(" | ").append(ntr(rep.matchedPostpass))
                .append(full != null ? " | same" : "").append(" |\n\n");
        md.append("Matched by both: ").append(rep.matchedBoth).append(". Parents (Postpass lookup): ").append(in.postpassParents.size())
                .append(", parents of result relations: ").append(rep.relationParents.size()).append(".\n\n");
        md.append("- matched only by Overpass: ").append(rep.causeCounts(rep.matchDiffs, "overpass-only")).append('\n');
        md.append("- matched only by Postpass: ").append(rep.causeCounts(rep.matchDiffs, "postpass-only")).append('\n');
        md.append("- layer, only or more complete in Overpass: ").append(rep.causeCounts(rep.layerDiffs, "overpass-only"))
                .append(", both present: ").append(rep.causeCounts(rep.layerDiffs, "both")).append('\n');
        md.append("- layer, only in Postpass: ").append(rep.causeCounts(rep.layerDiffs, "postpass-only")).append('\n');
        if (full != null) {
            md.append("- full-relations variant, Overpass more: ").append(full.causeCounts(full.layerDiffs, "overpass-only"))
                    .append(", both present: ").append(full.causeCounts(full.layerDiffs, "both"))
                    .append(", Postpass only: ").append(full.causeCounts(full.layerDiffs, "postpass-only")).append('\n');
        }
        md.append('\n');
    }

    private static String cnt(int[] v) {
        return v[0] + "/" + v[1];
    }

    private static String ntr(Map<String, Integer> m) {
        return m.get("node") + "/" + m.get("way") + "/" + m.get("relation");
    }

    private static void writeJson(JsonObject o, Path p) throws IOException {
        StringWriter sw = new StringWriter();
        try (JsonWriter w = JsonSupport.JSON.createWriterFactory(Map.of(JsonGenerator.PRETTY_PRINTING, true)).createWriter(sw)) {
            w.writeObject(o);
        }
        Files.writeString(p, sw.toString(), StandardCharsets.UTF_8);
    }

    private static void write(DataSet ds, Path p) throws IOException {
        StringWriter sw = new StringWriter();
        try (PrintWriter pw = new PrintWriter(sw); OsmWriter w = OsmWriterFactory.createOsmWriter(pw, true, "0.6")) {
            w.write(ds);
        }
        Files.writeString(p, sw.toString(), StandardCharsets.UTF_8);
    }

    /** Fails (without saying what it looked for) if a private Overpass hostname is in any output file. */
    private static void assertNoSecretIn(Path dir) throws IOException {
        List<String> hosts = new ArrayList<>();
        Path home = Paths.get(System.getProperty("user.home"), ".claude");
        Path repo = Paths.get(System.getProperty("user.dir"));
        for (String v : new String[] {System.getenv("OVERPASS_URL"), System.getenv("OVERPASS_PRIMARY_URL"),
                System.getenv("OVERPASS_SECONDARY_URL"), readQuiet(repo.resolve(".overpass-url")),
                readQuiet(repo.resolve(".overpass-secondary-url")), readQuiet(home.resolve(".overpass-url")),
                readQuiet(home.resolve(".overpass-secondary-url"))}) {
            if (v != null && !v.isBlank()) {
                String h = v.strip().replaceFirst("^[a-zA-Z]+://", "").replaceFirst("[/:?#].*$", "");
                if (!h.isEmpty()) {
                    hosts.add(h);
                }
            }
        }
        List<String> leaking = new ArrayList<>();
        try (Stream<Path> files = Files.walk(dir)) {
            for (Path f : (Iterable<Path>) files.filter(Files::isRegularFile)::iterator) {
                String text = Files.readString(f, StandardCharsets.UTF_8);
                for (String h : hosts) {
                    if (text.contains(h)) {
                        leaking.add(dir.relativize(f).toString());
                    }
                }
            }
        }
        for (String f : leaking) {
            Files.deleteIfExists(dir.resolve(f));
        }
        assertTrue(leaking.isEmpty(), "a private endpoint hostname was found in (and removed from) " + leaking.size() + " output file(s)");
    }

    private static String readQuiet(Path p) {
        try {
            return Files.isRegularFile(p) ? Files.readString(p, StandardCharsets.UTF_8) : null;
        } catch (IOException e) {
            return null;
        }
    }
}
