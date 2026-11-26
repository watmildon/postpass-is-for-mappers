// SPDX-License-Identifier: MIT
package org.openstreetmap.josm.plugins.postpass.task;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.openstreetmap.josm.data.osm.OsmPrimitiveType;
import org.openstreetmap.josm.data.osm.PrimitiveId;
import org.openstreetmap.josm.data.osm.SimplePrimitiveId;
import org.openstreetmap.josm.gui.progress.NullProgressMonitor;
import org.openstreetmap.josm.plugins.postpass.JosmTestSetup;
import org.openstreetmap.josm.plugins.postpass.gui.PostpassPreferences;
import org.openstreetmap.josm.plugins.postpass.io.FakeServer;
import org.openstreetmap.josm.plugins.postpass.io.IdResultReader;
import org.openstreetmap.josm.plugins.postpass.io.PostpassClient;
import org.openstreetmap.josm.plugins.postpass.query.ParentQuery;
import org.openstreetmap.josm.plugins.postpass.query.PostpassQuery;
import org.openstreetmap.josm.spi.preferences.Config;

/**
 * The parent-relation lookup in the query task (PLAN.md D16), headless against a fake server:
 * the id query is answered with a recorded S1 answer, the parent query with recorded S2 answers.
 */
class ParentRelationsTaskTest {
    @RegisterExtension
    static JosmTestSetup josm = new JosmTestSetup();

    private static final String QUERY = "SELECT osm_type, osm_id FROM postpass_polygon WHERE tags ? 'building'";

    @AfterEach
    void resetPreferences() {
        Config.getPref().put(PostpassPreferences.PREF_MAX, null);
        Config.getPref().put(PostpassPreferences.PREF_CONFIRM_ABOVE, null);
    }

    private static String live(String name) throws IOException {
        return read("postpass/live/" + name);
    }

    private static String parents(String name) throws IOException {
        return read("postpass/parents/" + name);
    }

    private static String read(String resource) throws IOException {
        try (InputStream in = JosmTestSetup.resource(resource)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static String sql(FakeServer.Request r) {
        return URLDecoder.decode(r.body().split("&")[0].substring("data=".length()), StandardCharsets.UTF_8);
    }

    private static boolean isParentQuery(FakeServer.Request r) {
        return sql(r).contains("planet_osm_rels");
    }

    private static PostpassQuery query(boolean parentRelations) {
        return new PostpassQuery(QUERY, null, false, false, false, false, parentRelations, null);
    }

    /** A fresh client per request, counted. */
    private static Supplier<PostpassQueryTask.Runner> clients(FakeServer server, AtomicInteger created) {
        return () -> {
            created.incrementAndGet();
            return PostpassQueryTask.clientRunner(new PostpassClient(server.url("/api/"), 30));
        };
    }

    private static PostpassQueryTask task(PostpassQuery q, FakeServer server, AtomicInteger created, boolean confirm) {
        return new PostpassQueryTask(q, NullProgressMonitor.INSTANCE, clients(server, created), question -> confirm);
    }

    @Test
    void parentsAreLookedUpWithTheIdList() throws IOException {
        String ids = live("05-trailing-comment.json");
        String found = parents("08-run-nw-thousand.json");
        try (FakeServer server = new FakeServer(r -> FakeServer.json(isParentQuery(r) ? found : ids))) {
            AtomicInteger created = new AtomicInteger();
            PostpassQueryTask t = task(query(true), server, created, true);
            t.realRun();
            assertNull(t.getError());
            assertEquals(2, server.requests.size());
            assertEquals(2, created.get(), "a fresh client per request");
            List<PrimitiveId> results = t.getResult().getIds();
            assertEquals(ParentQuery.build(results, 10_000), sql(server.requests.get(1)),
                    "the second request sends the id list, not the user's query");
            assertFalse(sql(server.requests.get(1)).contains("postpass_polygon"));
            assertEquals(PostpassQueryTask.ParentStatus.FOUND, t.getParentStatus());
            assertEquals(108, t.getParents().size());
            assertNull(t.parentNotice());
        }
    }

    @Test
    void untickedBoxSendsOneRequest() throws IOException {
        String ids = live("05-trailing-comment.json");
        try (FakeServer server = new FakeServer(r -> FakeServer.json(ids))) {
            AtomicInteger created = new AtomicInteger();
            PostpassQueryTask t = task(query(false), server, created, true);
            t.realRun();
            assertEquals(1, server.requests.size());
            assertEquals(PostpassQueryTask.ParentStatus.NOT_ASKED, t.getParentStatus());
            assertEquals(List.of(), t.getParents());
        }
    }

    @Test
    void noIdsMeansNoSecondRequest() throws IOException {
        String empty = live("07-empty.json");
        try (FakeServer server = new FakeServer(r -> FakeServer.json(empty))) {
            PostpassQueryTask t = task(query(true), server, new AtomicInteger(), true);
            t.realRun();
            assertEquals(1, server.requests.size());
            assertEquals(RefetchLimits.Decision.EMPTY, t.getDecision());
            assertEquals(PostpassQueryTask.ParentStatus.NOT_ASKED, t.getParentStatus());
        }
    }

    @Test
    void onlyRelationsFoundMeansNoSecondRequest() throws IOException {
        String relations = "{\"result\":[{\"osm_type\":\"R\",\"osm_id\":1333212},{\"osm_type\":\"R\",\"osm_id\":1540219}]}";
        try (FakeServer server = new FakeServer(r -> FakeServer.json(relations))) {
            PostpassQueryTask t = task(query(true), server, new AtomicInteger(), true);
            t.realRun();
            assertEquals(1, server.requests.size(), "relation parents cannot be looked up with an index");
            assertEquals(2, t.getResult().getIds().size());
        }
    }

    @Test
    void failedParentLookupStillHandsOnTheObjects() throws IOException {
        String ids = live("05-trailing-comment.json");
        String missing = parents("09-missing-table.txt");
        try (FakeServer server = new FakeServer(r -> isParentQuery(r)
                ? new Object[] {400, "text/plain; charset=utf-8", missing} : FakeServer.json(ids))) {
            PostpassQueryTask t = task(query(true), server, new AtomicInteger(), true);
            t.realRun();
            assertNull(t.getError(), "the download does not fail");
            assertEquals(21, t.getResult().getIds().size());
            assertEquals(RefetchLimits.Decision.PROCEED, t.getDecision());
            assertEquals(PostpassQueryTask.ParentStatus.FAILED, t.getParentStatus());
            assertEquals("pq: relation \"planet_osm_rels_missing\" does not exist", t.getParentProblem());
            assertEquals(List.of(), t.getParents());
            String notice = t.parentNotice();
            assertEquals("Parent relations could not be looked up: pq: relation \"planet_osm_rels_missing\" does not exist", notice);
        }
    }

    @Test
    void parentNoticeEscapesServerText() throws IOException {
        String ids = live("05-trailing-comment.json");
        try (FakeServer server = new FakeServer(r -> isParentQuery(r)
                ? new Object[] {400, "text/plain; charset=utf-8", "pq: syntax error at or near \"<b>\" & more\n"} : FakeServer.json(ids))) {
            PostpassQueryTask t = task(query(true), server, new AtomicInteger(), true);
            t.realRun();
            String notice = t.parentNotice();
            assertTrue(notice.contains("&lt;b&gt;") && notice.contains("&amp; more"), notice);
            assertFalse(notice.contains("<b>"), notice);
        }
    }

    @Test
    void serverErrorPageDuringParentLookupIsNotFatal() throws IOException {
        String ids = live("05-trailing-comment.json");
        try (FakeServer server = new FakeServer(r -> isParentQuery(r)
                ? new Object[] {504, "text/html", "<html><title>504 Gateway Time-out</title></html>"} : FakeServer.json(ids))) {
            PostpassQueryTask t = task(query(true), server, new AtomicInteger(), true);
            t.realRun();
            assertNull(t.getError());
            assertEquals(PostpassQueryTask.ParentStatus.FAILED, t.getParentStatus());
            assertEquals("504 Gateway Time-out", t.getParentProblem());
        }
    }

    @Test
    void tooManyParentsAreLeftOutEntirely() throws IOException {
        // 50 rows, all distinct relations: with a maximum of 24 the query asks for 2 * 25 = 50 rows.
        Config.getPref().putInt(PostpassPreferences.PREF_MAX, 24);
        String ids = live("05-trailing-comment.json");
        String fifty = parents("10-run-nw-thousand-limit50.json");
        try (FakeServer server = new FakeServer(r -> FakeServer.json(isParentQuery(r) ? fifty : ids))) {
            PostpassQueryTask t = task(query(true), server, new AtomicInteger(), true);
            t.realRun();
            assertTrue(sql(server.requests.get(1)).endsWith("\nLIMIT 50"), "two rows per relation at most, same maximum as the id query");
            assertEquals(PostpassQueryTask.ParentStatus.TOO_MANY, t.getParentStatus());
            assertEquals(List.of(), t.getParents(), "no partial parent set");
            assertEquals(21, t.getResult().getIds().size(), "the objects are still downloaded");
            assertTrue(t.parentNotice().startsWith("Parent relations were not downloaded"), t.parentNotice());
        }
    }

    @Test
    void cancelDuringParentLookupAbortsEverything() throws Exception {
        String ids = live("05-trailing-comment.json");
        CountDownLatch arrived = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (FakeServer server = new FakeServer(r -> {
            if (!isParentQuery(r)) {
                return FakeServer.json(ids);
            }
            arrived.countDown();
            release.await(60, TimeUnit.SECONDS);
            return FakeServer.json(parents("08-run-nw-thousand.json"));
        })) {
            PostpassQueryTask t = task(query(true), server, new AtomicInteger(), true);
            CompletableFuture<Void> running = CompletableFuture.runAsync(t::realRun);
            assertTrue(arrived.await(10, TimeUnit.SECONDS));
            long start = System.nanoTime();
            t.cancel();
            running.get(5, TimeUnit.SECONDS);
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 3000);
            assertTrue(t.isCancelled());
            assertNull(t.getError());
            assertEquals(PostpassQueryTask.ParentStatus.NOT_ASKED, t.getParentStatus(), "neither found nor failed");
            assertEquals(List.of(), t.getParents());
        } finally {
            release.countDown();
        }
    }

    @Test
    void resultRelationThatIsAlsoAParentIsFetchedAsAResult() throws IOException {
        // 05-trailing-comment holds relation 1333212; this parent answer names it and one other relation.
        String ids = live("05-trailing-comment.json");
        String parentAnswer = "{\"result\":[{\"osm_type\":\"R\",\"osm_id\":1333212},{\"osm_type\":\"R\",\"osm_id\":42}]}";
        try (FakeServer server = new FakeServer(r -> FakeServer.json(isParentQuery(r) ? parentAnswer : ids))) {
            PostpassQueryTask t = task(new PostpassQuery(QUERY, null, false, false, false, true, true, null), server,
                    new AtomicInteger(), true);
            t.realRun();
            FetchPlan plan = t.fetchPlan();
            PrimitiveId both = new SimplePrimitiveId(1333212, OsmPrimitiveType.RELATION);
            assertEquals(List.of(FetchPlan.Kind.OBJECTS, FetchPlan.Kind.PARENTS, FetchPlan.Kind.RELATION_PARENTS),
                    plan.getSteps().stream().map(FetchPlan.Step::getKind).collect(java.util.stream.Collectors.toList()));
            assertTrue(plan.getSteps().get(0).getIds().contains(both) && plan.getSteps().get(0).isFull());
            assertEquals(List.of(new SimplePrimitiveId(42, OsmPrimitiveType.RELATION)), plan.step(FetchPlan.Kind.PARENTS).getIds());
            assertFalse(plan.step(FetchPlan.Kind.PARENTS).isFull());
            assertEquals(3, plan.step(FetchPlan.Kind.RELATION_PARENTS).getIds().size(), "the 3 result relations get their parents via referrers");
        }
    }

    @Test
    void referrersSkipTheParentLookup() throws IOException {
        String ids = live("05-trailing-comment.json");
        try (FakeServer server = new FakeServer(r -> FakeServer.json(ids))) {
            PostpassQueryTask t = task(new PostpassQuery(QUERY, null, false, false, true, false, true, null), server,
                    new AtomicInteger(), true);
            t.realRun();
            assertEquals(1, server.requests.size(), "JOSM's referrer download brings the parents");
            assertEquals(PostpassQueryTask.ParentStatus.NOT_ASKED, t.getParentStatus());
            FetchPlan plan = t.fetchPlan();
            assertEquals(1, plan.getSteps().size(), "one fetch");
            assertTrue(plan.getSteps().get(0).isReferrers());
        }
    }

    /** The reviewer's case: 16 relations, each matched through a node and a way, with a maximum of 30. */
    @Test
    void parentCapCountsRelationsNotRows() throws IOException {
        Config.getPref().putInt(PostpassPreferences.PREF_MAX, 30);
        StringBuilder rows = new StringBuilder("{\"result\":[");
        for (int branch = 0; branch < 2; branch++) {
            for (int i = 1; i <= 16; i++) {
                if (rows.charAt(rows.length() - 1) != '[') {
                    rows.append(',');
                }
                rows.append("{\"osm_type\":\"R\",\"osm_id\":").append(1000 + i).append('}');
            }
        }
        String answer = rows.append("]}").toString();
        String ids = live("05-trailing-comment.json");
        try (FakeServer server = new FakeServer(r -> FakeServer.json(isParentQuery(r) ? answer : ids))) {
            PostpassQueryTask t = task(query(true), server, new AtomicInteger(), true);
            t.realRun();
            assertTrue(sql(server.requests.get(1)).endsWith("\nLIMIT 62"));
            assertEquals(PostpassQueryTask.ParentStatus.FOUND, t.getParentStatus(), "32 rows, but only 16 relations");
            assertEquals(16, t.getParents().size());
            assertNull(t.parentNotice());
        }
    }

    @Test
    void testConstructorDeclinesConfirmations() throws IOException {
        Config.getPref().putInt(PostpassPreferences.PREF_CONFIRM_ABOVE, 10);
        String ids = live("05-trailing-comment.json");
        try (FakeServer server = new FakeServer(r -> FakeServer.json(ids))) {
            PostpassQueryTask t = new PostpassQueryTask(query(true), NullProgressMonitor.INSTANCE,
                    PostpassQueryTask.clientRunner(new PostpassClient(server.url("/api/"), 30)));
            t.realRun(); // would open a modal dialog if the stub did not answer
            assertTrue(t.isDeclined());
            assertEquals(1, server.requests.size());
        }
    }

    @Test
    void parentsAreLookedUpOnlyAfterConfirmation() throws IOException {
        Config.getPref().putInt(PostpassPreferences.PREF_CONFIRM_ABOVE, 10);
        String ids = live("05-trailing-comment.json");
        String found = parents("08-run-nw-thousand.json");
        try (FakeServer server = new FakeServer(r -> FakeServer.json(isParentQuery(r) ? found : ids))) {
            PostpassQueryTask no = task(query(true), server, new AtomicInteger(), false);
            no.realRun();
            assertTrue(no.isDeclined());
            assertEquals(1, server.requests.size(), "declined: no parent query");
            PostpassQueryTask yes = task(query(true), server, new AtomicInteger(), true);
            yes.realRun();
            assertFalse(yes.isDeclined());
            assertEquals(RefetchLimits.Decision.CONFIRM, yes.getDecision());
            assertEquals(3, server.requests.size());
            assertEquals(108, yes.getParents().size());
        }
    }

    @Test
    void refusedResultsGetNoParentQuery() throws IOException {
        Config.getPref().putInt(PostpassPreferences.PREF_MAX, 20);
        String ids = live("05-trailing-comment.json"); // 21 rows: more than 20
        try (FakeServer server = new FakeServer(r -> FakeServer.json(ids))) {
            PostpassQueryTask t = task(query(true), server, new AtomicInteger(), true);
            t.realRun();
            assertEquals(RefetchLimits.Decision.REFUSE, t.getDecision());
            assertEquals(1, server.requests.size());
        }
    }

    @Test
    void parentAnswerIsReadLikeAnIdAnswer() throws IOException {
        IdResultReader.Result r = IdResultReader.read(parents("08-run-nw-thousand.json"));
        assertEquals(11, r.getRows() - r.getIds().size(), "duplicate rows are removed");
    }
}
