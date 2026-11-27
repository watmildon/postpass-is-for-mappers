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
import org.openstreetmap.josm.plugins.postpass.query.QueryValidation;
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
        if (OQL) {
            return oqlQueries(q);
        }
        return q;
    }

    /**
     * {@code -Pparity.mode=oql}: the Postpass side runs the same Overpass query as the Overpass
     * side, translated by the plugin (PLAN.md D17), instead of the hand-written SQL. The table
     * sets used for classification become all three tables, and four queries are added:
     * negation, a case-insensitive regex, a union of mixed types and a planet-wide query.
     */
    static final boolean OQL = "oql".equals(System.getProperty("parity.mode", "sql"));

    private static List<ParityCompare.QueryDef> oqlQueries(List<ParityCompare.QueryDef> sqlDefs) {
        Set<String> all = Set.of("point", "line", "polygon");
        List<ParityCompare.QueryDef> q = new ArrayList<>();
        for (ParityCompare.QueryDef d : sqlDefs) {
            ParityCompare.QueryDef c = new ParityCompare.QueryDef(d.id, d.title, d.statement, null, all, d.typeLetters, d.filter);
            c.bounds = d.bounds;
            q.add(c);
        }
        q.add(new ParityCompare.QueryDef("Q12", "negation: service roads without a name, not driveways",
                "  way[\"highway\"=\"service\"][!\"name\"][\"service\"!=\"driveway\"];", null, all, "W",
                t -> "service".equals(t.get("highway")) && !t.containsKey("name") && !"driveway".equals(t.get("service"))));
        q.add(new ParityCompare.QueryDef("Q13", "case-insensitive regex: names starting with kaiser",
                "  nwr[\"name\"~\"^kaiser\",i];", null, all, "NWR",
                t -> t.get("name") != null && t.get("name").toLowerCase(java.util.Locale.ROOT).startsWith("kaiser")));
        q.add(new ParityCompare.QueryDef("Q14", "union of mixed types: cafe nodes, church ways, restriction relations",
                "  node[\"amenity\"=\"cafe\"];\n  way[\"building\"=\"church\"];\n  relation[\"type\"=\"restriction\"];", null, all, "NWR",
                t -> "cafe".equals(t.get("amenity")) || "church".equals(t.get("building")) || "restriction".equals(t.get("type"))));
        ParityCompare.QueryDef q15 = new ParityCompare.QueryDef("Q15", "planet-wide (no bbox): everything named Kronenplatz",
                "  nwr[\"name\"=\"Kronenplatz\"];", null, all, "NWR", t -> "Kronenplatz".equals(t.get("name")));
        q15.planetWide = true;
        q.add(q15);
        return q;
    }

    /** The Overpass query both sides run in OQL mode: the wizard's, or without a bbox for a planet-wide query. */
    static String overpassQuery(ParityCompare.QueryDef q) {
        return q.planetWide ? "[out:xml][timeout:180];\n(\n" + q.statement + "\n);\n(._;>;);\nout meta;" : wizardQuery(q.statement);
    }

    static Bounds bounds(ParityCompare.QueryDef q) {
        return q.bounds != null ? q.bounds : BOUNDS;
    }

    /**
     * {@code -Pparity.mode=area}: queries with {@code {{geocodeArea:...}}} (PLAN.md D18). Both sides
     * run the same query text: the Overpass side as JOSM's Overpass download does (JOSM's own code
     * expands the placeholder with Nominatim, {@link ParityOverpass#expandLikeJosm}, then
     * {@code OverpassDownloadReader}), the plugin side through the real task with the real
     * {@code NominatimGeocoder}.
     */
    static final boolean AREA = "area".equals(System.getProperty("parity.mode", "sql"));

    /**
     * One area query.
     *
     * @param def id, title, types and the tag filter (for the layer comparison)
     * @param query the query both sides run, as a user would paste it
     * @param idsQuery the same statements with {@code out ids;}, for the matched set on the Overpass side
     * @param turboIdsQuery the ids query with the area written as Overpass Turbo expands it, or null
     *        (for a way area: JOSM expands to {@code area(2400000000 + id)}, which Overpass 0.7.62 does not have)
     */
    record AreaDef(ParityCompare.QueryDef def, String query, String idsQuery, String turboIdsQuery) {
    }

    static List<AreaDef> areaQueries() {
        Set<String> all = Set.of("point", "line", "polygon");
        List<AreaDef> q = new ArrayList<>();
        q.add(new AreaDef(new ParityCompare.QueryDef("A1", "the owner's Utah query, verbatim (Overpass Turbo wizard)", null, null, all, "NWR",
                t -> "library".equals(t.get("amenity"))),
                "[out:json][timeout:180];\n{{geocodeArea:\"Utah ,United States\"}}->.searchArea;\n// gather results\n(\n"
                        + "nwr[\"amenity\"=library](area.searchArea);\n);\nout body;\n>;\nout skel qt;",
                "[out:json][timeout:180];\n{{geocodeArea:\"Utah ,United States\"}}->.searchArea;\n(\nnwr[\"amenity\"=library](area.searchArea);\n);\n"
                        + "out ids;", null));
        q.add(new AreaDef(new ParityCompare.QueryDef("A2", "city area (JOSM wizard form): places of worship in Karlsruhe", null, null, all, "NWR",
                t -> "place_of_worship".equals(t.get("amenity"))),
                "[out:xml][timeout:90];\n{{geocodeArea:Karlsruhe}}->.searchArea;\n(\n  nwr[\"amenity\"=\"place_of_worship\"](area.searchArea);\n);\n"
                        + "(._;>;);\nout meta;",
                "[out:json][timeout:90];\n{{geocodeArea:Karlsruhe}}->.searchArea;\nnwr[\"amenity\"=\"place_of_worship\"](area.searchArea);\nout ids;",
                null));
        q.add(new AreaDef(new ParityCompare.QueryDef("A3", "ways crossing the border: rivers in Karlsruhe", null, null, all, "W",
                t -> "river".equals(t.get("waterway"))),
                "{{geocodeArea:Karlsruhe}}->.a;\nway[waterway=river](area.a);\nout body; >; out skel qt;",
                "[out:json];{{geocodeArea:Karlsruhe}}->.a;\nway[waterway=river](area.a);\nout ids;", null));
        q.add(new AreaDef(new ParityCompare.QueryDef("A4", "relations by members (not in the geometry tables): no-U-turn restrictions in Karlsruhe",
                null, null, all, "R", t -> "restriction".equals(t.get("type")) && "no_u_turn".equals(t.get("restriction"))),
                "// U-turn restrictions\n{{geocodeArea:Karlsruhe}};\nrel[type=restriction][restriction=no_u_turn](area);\nout;",
                "[out:json];{{geocodeArea:Karlsruhe}};\nrel[type=restriction][restriction=no_u_turn](area);\nout ids;", null));
        q.add(new AreaDef(new ParityCompare.QueryDef("A5", "a closed way as the area: footways and paths in the Schlossgarten", null, null, all, "W",
                t -> "footway".equals(t.get("highway")) || "path".equals(t.get("highway"))),
                "{{geocodeArea:Schlossgarten, Karlsruhe}}->.p;\nway[highway~\"^(footway|path)$\"](area.p);\nout geom;",
                "[out:json];{{geocodeArea:Schlossgarten, Karlsruhe}}->.p;\nway[highway~\"^(footway|path)$\"](area.p);\nout ids;",
                "[out:json];area(id:2408023823,8023823)->.p;\nway[highway~\"^(footway|path)$\"](area.p);\nout ids;"));
        q.add(new AreaDef(new ParityCompare.QueryDef("A6", "two areas and a tag union: Karlsruhe and Ettlingen", null, null, all, "NWR",
                t -> "library".equals(t.get("amenity")) || "park".equals(t.get("leisure")) && t.containsKey("name")),
                "{{geocodeArea:Karlsruhe}}->.k;\n{{geocodeArea:Ettlingen}}->.e;\n(\n  nwr[amenity=library](area.k);\n  nwr[amenity=library](area.e);\n"
                        + "  way[leisure=park][name](area.e);\n);\nout;",
                "[out:json];{{geocodeArea:Karlsruhe}}->.k;\n{{geocodeArea:Ettlingen}}->.e;\n(nwr[amenity=library](area.k);nwr[amenity=library](area.e);"
                        + "way[leisure=park][name](area.e););\nout ids;", null));
        return q;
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
        /** Whether this run already downloaded relation members (the default since D17). */
        boolean full;
        /** Wall time of task.run(): area lookup, query, parent lookup, and finish() (not the OSM API download). */
        long taskMillis;
    }

    /** The real pipeline with default preferences: PostpassQueryTask.run() (realRun + finish -> RefetchLauncher.submit). */
    private static PostpassRun runPostpass(ParityCompare.QueryDef q) throws Exception {
        return runPostpass(q, OQL ? overpassQuery(q) : q.sql, bounds(q), PostpassQueryTask.NO_GEOCODER);
    }

    /** The real pipeline for a query text, with the given geocoder (the real one for area queries). */
    private static PostpassRun runPostpass(ParityCompare.QueryDef q, String text, Bounds area,
            java.util.function.Supplier<org.openstreetmap.josm.plugins.postpass.geocode.Geocoder> geocoders) throws Exception {
        PostpassRun run = new PostpassRun();
        boolean referrers = Config.getPref().getBoolean(org.openstreetmap.josm.plugins.postpass.gui.PostpassPreferences.PREF_REFERRERS, false);
        boolean full = Config.getPref().getBoolean(org.openstreetmap.josm.plugins.postpass.gui.PostpassPreferences.PREF_FULL_RELATIONS,
                org.openstreetmap.josm.plugins.postpass.gui.PostpassPreferences.DEFAULT_FULL_RELATIONS);
        boolean parents = Config.getPref().getBoolean(org.openstreetmap.josm.plugins.postpass.gui.PostpassPreferences.PREF_PARENT_RELATIONS,
                org.openstreetmap.josm.plugins.postpass.gui.PostpassPreferences.DEFAULT_PARENT_RELATIONS);
        run.full = full;
        PostpassQuery query = new PostpassQuery(text, area, true, false, referrers, full, parents, null);
        java.util.function.Supplier<PostpassQueryTask.Runner> runners = () -> PostpassQueryTask.clientRunner(devClient());
        PostpassQueryTask task = new PostpassQueryTask(query, NullProgressMonitor.INSTANCE, runners, runners,
                question -> {
                    run.confirmQuestion = question; // the user would be asked; this run answers yes
                    return true;
                }, geocoders);
        run.task = task;
        long t0 = System.nanoTime();
        task.run(); // not on the EDT: realRun here, finish() on the EDT, which calls RefetchLauncher.submit
        run.taskMillis = (System.nanoTime() - t0) / 1_000_000;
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
        if (AREA) {
            areaParity(overpass, out);
            return;
        }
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
            jo.add("id", q.id).add("title", q.title).add("bbox_swne", q.planetWide ? "none (planet-wide)" : overpassBbox(bounds(q)))
                    .add("mode", OQL ? "oql" : "sql").add("overpass_query", overpassQuery(q));
            if (OQL) {
                jo.add("postpass_translated_sql", QueryValidation.sqlWithPlaceholders(overpassQuery(q)));
            } else {
                jo.add("postpass_sql", q.sql);
            }
            int postpassBefore = POSTPASS_REQUESTS.get();
            try {
                // Overpass
                ParityOverpass.Ids matched = q.planetWide ? overpass.matchedIdsPlanetWide(q.statement)
                        : overpass.matchedIds(overpassBbox(bounds(q)), q.statement);
                DataSet o = overpass.dataset(bounds(q), overpassQuery(q));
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
                // With "Download relation members" already on (the default since D17) the variant is the default run.
                if (hasRelations && !run.full) {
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
                in.complete = run.full ? run.layer : full;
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

    // ------------------------------------------------------------------ area mode

    /** Pause between Nominatim requests (JOSM's own expansion does not throttle; the usage policy allows one per second). */
    private static void nominatimPause() throws InterruptedException {
        Thread.sleep(1100);
    }

    private void areaParity(ParityOverpass overpass, Path out) throws Exception {
        List<JsonObject> summaries = new ArrayList<>();
        StringBuilder md = new StringBuilder("# Overpass vs Postpass parity, area queries (harness summary)\n\n");
        String only = System.getProperty("parity.only", "");
        Map<String, String> expandedCache = new HashMap<>();
        for (AreaDef a : areaQueries()) {
            ParityCompare.QueryDef q = a.def();
            if (!only.isBlank() && !List.of(only.split(",")).contains(q.id)) {
                continue;
            }
            JsonObjectBuilder jo = JsonSupport.JSON.createObjectBuilder().add("id", q.id).add("title", q.title).add("mode", "area")
                    .add("query", a.query());
            int postpassBefore = POSTPASS_REQUESTS.get();
            try {
                // Overpass side, as JOSM's Overpass download: JOSM's expansion, then OverpassDownloadReader
                String expanded = expandedCache.get(a.query());
                if (expanded == null) {
                    nominatimPause();
                    // OverpassDownloadSource runs fixQuery on the text first (out body/skel become out meta)
                    expanded = ParityOverpass.expandLikeJosm(org.openstreetmap.josm.io.OverpassDownloadReader.fixQuery(a.query()));
                    nominatimPause();
                    expandedCache.put(a.query(), expanded);
                }
                String expandedIds = expandIds(a.idsQuery(), a.query(), expanded);
                jo.add("josm_expanded_query", expanded).add("josm_expanded_ids_query", expandedIds);
                ParityOverpass.Ids matched = overpass.matchedIdsExpanded(expandedIds);
                DataSet o = overpass.dataset(BOUNDS, expanded);
                jo.add("overpass_endpoint", overpass.lastLabel()).add("overpass_timestamp", String.valueOf(matched.timestamp))
                        .add("overpass_matched_josm", matched.keys.size());
                Set<String> turbo = null;
                if (a.turboIdsQuery() != null) {
                    turbo = overpass.matchedIdsExpanded(a.turboIdsQuery()).keys;
                    jo.add("overpass_matched_turbo_form", turbo.size()).add("turbo_ids_query", a.turboIdsQuery());
                }
                // Plugin side: the real task with the real geocoder
                PostpassRun run = runPostpass(q, a.query(), null, org.openstreetmap.josm.plugins.postpass.geocode.NominatimGeocoder::new);
                String sql = QueryValidation.sqlWithPlaceholders(a.query(), org.openstreetmap.josm.plugins.postpass.geocode.AreaLookup::cached);
                jo.add("postpass_translated_sql", sql).add("task_millis", run.taskMillis);
                if (run.error != null || run.layer == null) {
                    jo.add("error", "Postpass run: " + (run.error != null ? run.error : "no layer holds the results"));
                    md.append("## ").append(q.id).append(' ').append(q.title).append("\n\nFAILED: ").append(run.error).append("\n\n");
                    JsonObject failed = jo.add("postpass_requests", POSTPASS_REQUESTS.get() - postpassBefore).build();
                    summaries.add(failed);
                    writeJson(failed, out.resolve(q.id + ".json"));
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
                Set<String> reference = turbo != null ? turbo : matched.keys;
                Set<String> onlyO = new LinkedHashSet<>(reference);
                onlyO.removeAll(results);
                Set<String> onlyP = new LinkedHashSet<>(results);
                onlyP.removeAll(reference);
                List<String> names = QueryValidation.areaNames(a.query());
                List<org.openstreetmap.josm.plugins.postpass.overpass.OverpassQl.Area> areas = new ArrayList<>();
                for (String n : names) {
                    areas.add(org.openstreetmap.josm.plugins.postpass.geocode.AreaLookup.cached(n));
                }
                Set<String> differing = new LinkedHashSet<>(onlyO);
                differing.addAll(onlyP);
                JsonArrayBuilder diag = JsonSupport.JSON.createArrayBuilder();
                if (!differing.isEmpty()) {
                    for (String row : areaDiag(differing, areas)) {
                        diag.add(row);
                    }
                }
                jo.add("areas", strings(names.stream().map(n -> n + " = " + org.openstreetmap.josm.plugins.postpass.geocode.AreaLookup.cached(n))
                        .collect(java.util.stream.Collectors.toList())))
                        .add("postpass_timestamp", String.valueOf(run.task.getResult().getTimestamp()))
                        .add("compared_with", turbo != null ? "Overpass with the area as Overpass Turbo writes it" : "Overpass as JOSM sends it")
                        .add("matched_overpass", reference.size()).add("matched_postpass", results.size())
                        .add("only_overpass", strings(new ArrayList<>(onlyO))).add("only_postpass", strings(new ArrayList<>(onlyP)))
                        .add("diag", diag)
                        .add("parent_status", String.valueOf(run.task.getParentStatus())).add("plan", strings(run.planSteps))
                        .add("confirm_question", String.valueOf(run.confirmQuestion));
                // the layers, object by object (the bbox-based cause labels do not apply; the area diag above explains matches)
                ParityCompare.Inputs in = new ParityCompare.Inputs();
                in.query = q;
                in.bounds = areas.isEmpty() || areas.get(0) == null ? BOUNDS : new Bounds(areas.get(0).south(), areas.get(0).west(),
                        areas.get(0).north(), areas.get(0).east());
                in.overpass = o;
                in.overpassMatched = matched.keys;
                in.overpassTime = matched.timestamp == null ? null : Instant.parse(matched.timestamp);
                in.postpass = run.layer;
                in.postpassResults = results;
                in.postpassParents = parents;
                in.postpassTime = run.task.getResult().getTimestamp() == null ? null : Instant.parse(run.task.getResult().getTimestamp());
                in.complete = run.layer;
                ParityCompare.Report rep = ParityCompare.compare(in);
                jo.add("layer", JsonSupport.JSON.createObjectBuilder()
                        .add("overpass_counts", counts(rep.overpassCounts)).add("postpass_counts", counts(rep.postpassCounts))
                        .add("shared_identical", rep.sharedSame)
                        .add("layer_overpass_only", intMap(rep.causeCounts(rep.layerDiffs, "overpass-only")))
                        .add("layer_postpass_only", intMap(rep.causeCounts(rep.layerDiffs, "postpass-only")))
                        .add("layer_both_present", intMap(rep.causeCounts(rep.layerDiffs, "both")))
                        .add("layer_diffs", layerDiffs(rep, in)));
                write(o, out.resolve("data/" + q.id + "-overpass.osm"));
                write(run.layer, out.resolve("data/" + q.id + "-postpass.osm"));
                md.append("## ").append(q.id).append(' ').append(q.title).append("\n\n")
                        .append("Matched: Overpass ").append(reference.size()).append(turbo != null ? " (Turbo form; JOSM form " + matched.keys.size()
                                + ")" : "").append(", Postpass ").append(results.size()).append("; only Overpass ").append(onlyO)
                        .append(", only Postpass ").append(onlyP).append(". Task ").append(run.taskMillis).append(" ms.\n\n");
            } catch (IOException e) {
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
        writeJson(JsonSupport.JSON.createObjectBuilder().add("endpoint_events", strings(overpass.events()))
                .add("postpass_requests", POSTPASS_REQUESTS.get()).add("queries", arr).build(), out.resolve("results.json"));
        assertNoSecretIn(out);
    }

    /**
     * The ids query with each {@code {{geocodeArea:...}}} replaced by what JOSM put for it in the
     * full query (the placeholders appear in the same order in both), so no second Nominatim request is needed.
     */
    private static String expandIds(String idsQuery, String query, String expanded) throws IOException {
        java.util.regex.Pattern ph = java.util.regex.Pattern.compile("\\{\\{geocodeArea:[^}]+\\}\\}");
        java.util.regex.Matcher inQuery = ph.matcher(query);
        String result = idsQuery;
        // JOSM's expansion is area(N); take them from the expanded query in order
        java.util.regex.Matcher area = java.util.regex.Pattern.compile("area\\(\\d+\\)").matcher(expanded);
        while (inQuery.find()) {
            if (!area.find()) {
                throw new IOException("the expanded query has fewer areas than placeholders");
            }
            result = result.replace(inQuery.group(), area.group());
        }
        return result;
    }

    private static JsonArrayBuilder layerDiffs(ParityCompare.Report rep, ParityCompare.Inputs in) {
        JsonArrayBuilder a = JsonSupport.JSON.createArrayBuilder();
        int n = 0;
        for (ParityCompare.Diff d : rep.layerDiffs) {
            if (n++ >= 200) {
                break;
            }
            a.add(diff(d, in));
        }
        return a;
    }

    /**
     * Where Postpass holds each differing object and how it lies relative to each area: in or on
     * the border (ST_Intersects), interiors intersecting (the way rule), distance to the border.
     * One request per area; strictly sequential. Not part of the plugin.
     */
    private static List<String> areaDiag(Set<String> keys, List<org.openstreetmap.josm.plugins.postpass.overpass.OverpassQl.Area> areas)
            throws IOException {
        List<String> rows = new ArrayList<>();
        List<String> n = new ArrayList<>();
        List<String> w = new ArrayList<>();
        List<String> r = new ArrayList<>();
        for (String k : keys) {
            (k.charAt(0) == 'n' ? n : k.charAt(0) == 'w' ? w : r).add(k.substring(1));
        }
        for (org.openstreetmap.josm.plugins.postpass.overpass.OverpassQl.Area a : areas) {
            if (a == null) {
                continue;
            }
            String cte = "WITH a AS MATERIALIZED (SELECT geom FROM postpass_polygon WHERE osm_type = '" + a.type() + "' AND osm_id = " + a.id() + ")\n";
            List<String> b = new ArrayList<>();
            String cols = "'" + a.type() + a.id() + "' AS area, x.osm_type::text AS osm_type, x.osm_id::bigint AS osm_id, x.tags::text AS tags";
            if (!n.isEmpty()) {
                b.add("SELECT 'point' AS tbl, " + cols + ", ST_Intersects(a.geom, x.geom) AS in_or_border, NULL::boolean AS interior, "
                        + "round(ST_Distance(x.geom::geography, ST_Boundary(a.geom)::geography)::numeric, 2) AS border_m FROM postpass_point AS x, a "
                        + "WHERE x.osm_type = 'N' AND x.osm_id IN (" + String.join(",", n) + ")");
            }
            String wr = typeFilter(w, r);
            if (wr != null) {
                b.add("SELECT 'line', " + cols + ", ST_Intersects(a.geom, x.geom), ST_Relate(a.geom, x.geom, 'T********'), "
                        + "round(ST_Distance(x.geom::geography, ST_Boundary(a.geom)::geography)::numeric, 2) FROM postpass_line AS x, a WHERE " + wr);
                b.add("SELECT 'polygon', " + cols + ", ST_Intersects(a.geom, ST_Boundary(x.geom)), ST_Relate(a.geom, ST_Boundary(x.geom), "
                        + "'T********'), round(ST_Distance(ST_Boundary(x.geom)::geography, ST_Boundary(a.geom)::geography)::numeric, 2) "
                        + "FROM postpass_polygon AS x, a WHERE " + wr);
            }
            if (!r.isEmpty()) {
                b.add("SELECT 'rels', '" + a.type() + a.id() + "', 'R', id::bigint, tags::text || ' members=' || members::text, NULL, NULL, NULL "
                        + "FROM planet_osm_rels WHERE id IN (" + String.join(",", r) + ")");
            }
            if (b.isEmpty()) {
                continue;
            }
            String body = devClient().interpreter(cte + String.join("\nUNION ALL\n", b));
            try (JsonReader jr = JsonSupport.JSON.createReader(new StringReader(body))) {
                for (JsonValue v : jr.readObject().getJsonArray("result")) {
                    rows.add(v.toString());
                }
            }
        }
        return rows;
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
