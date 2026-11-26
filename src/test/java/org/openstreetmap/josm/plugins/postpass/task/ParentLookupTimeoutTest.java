// SPDX-License-Identifier: MIT
package org.openstreetmap.josm.plugins.postpass.task;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.openstreetmap.josm.gui.progress.NullProgressMonitor;
import org.openstreetmap.josm.plugins.postpass.JosmTestSetup;
import org.openstreetmap.josm.plugins.postpass.gui.PostpassPreferences;
import org.openstreetmap.josm.plugins.postpass.io.FakeServer;
import org.openstreetmap.josm.plugins.postpass.io.PostpassClient;
import org.openstreetmap.josm.plugins.postpass.query.PostpassQuery;
import org.openstreetmap.josm.spi.preferences.Config;

/**
 * The parent lookup's own, short timeout (PLAN.md D16, S3): a parent query that Postpass does not
 * answer in time costs the parents only, never the object download, and the user is told.
 * Uses the production client factories with the server preference pointed at a fake server.
 */
class ParentLookupTimeoutTest {
    @RegisterExtension
    static JosmTestSetup josm = new JosmTestSetup();

    private static final String QUERY = "SELECT osm_type, osm_id FROM postpass_polygon WHERE tags ? 'building'";

    @AfterEach
    void resetPreferences() {
        for (String k : new String[] {PostpassPreferences.PREF_SERVER_URL, PostpassPreferences.PREF_PARENT_TIMEOUT_SECONDS,
            PostpassPreferences.PREF_TIMEOUT_SECONDS}) {
            Config.getPref().put(k, null);
        }
    }

    private static String resource(String name) throws IOException {
        try (InputStream in = JosmTestSetup.resource(name)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static boolean isParentQuery(FakeServer.Request r) {
        String sql = URLDecoder.decode(r.body().split("&")[0].substring("data=".length()), StandardCharsets.UTF_8);
        return sql.contains("planet_osm_rels");
    }

    /** The task as production builds it: the query with the main timeout, the parent lookup with its own. */
    private static PostpassQueryTask productionTask() {
        Supplier<PostpassQueryTask.Runner> main = () -> PostpassQueryTask.clientRunner(PostpassClient.fromPreferences());
        return new PostpassQueryTask(new PostpassQuery(QUERY, null, false, false, false, false, true, null),
                NullProgressMonitor.INSTANCE, main, PostpassQueryTask.PARENT_CLIENTS, question -> true);
    }

    @Test
    void slowParentLookupTimesOutAndTheObjectsAreStillDownloaded() throws Exception {
        String ids = resource("postpass/live/05-trailing-comment.json");
        CountDownLatch release = new CountDownLatch(1);
        try (FakeServer server = new FakeServer(r -> {
            if (!isParentQuery(r)) {
                return FakeServer.json(ids);
            }
            release.await(30, TimeUnit.SECONDS); // stands in for the sequential scan of every relation
            return FakeServer.json("{\"result\":[]}");
        })) {
            Config.getPref().put(PostpassPreferences.PREF_SERVER_URL, server.url("/api/"));
            Config.getPref().putInt(PostpassPreferences.PREF_PARENT_TIMEOUT_SECONDS, 1);
            PostpassQueryTask t = productionTask();
            long start = System.nanoTime();
            t.realRun();
            long ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertTrue(ms < 10_000, "the lookup gave up after its own timeout, not the 300 s one: " + ms + " ms");
            assertEquals(2, server.requests.size());
            assertTrue(isParentQuery(server.requests.get(1)));
            assertNull(t.getError(), "the download does not fail");
            assertEquals(RefetchLimits.Decision.PROCEED, t.getDecision());
            assertEquals(21, t.getResult().getIds().size());
            assertEquals(PostpassQueryTask.ParentStatus.TIMED_OUT, t.getParentStatus());
            assertEquals(List.of(), t.getParents());
            assertEquals("the server did not answer in time", t.getParentProblem());
            assertEquals("Parent relations were not downloaded: Postpass did not answer the lookup within 1 second. "
                    + "The objects are downloaded without them.", t.parentNotice());
            FetchPlan plan = t.fetchPlan();
            assertEquals(FetchPlan.Kind.OBJECTS, plan.getSteps().get(0).getKind(), "the object download goes ahead");
            assertTrue(plan.getSteps().get(0).getIds().containsAll(t.getResult().getIds()), "every result object is fetched");
            assertTrue(plan.getSteps().stream().noneMatch(s -> s.getKind() == FetchPlan.Kind.PARENTS), "no parent step");
        } finally {
            release.countDown();
        }
    }

    @Test
    void theShortTimeoutAppliesToTheParentLookupOnly() throws Exception {
        String ids = resource("postpass/live/05-trailing-comment.json");
        String found = resource("postpass/parents/08-run-nw-thousand.json");
        try (FakeServer server = new FakeServer(r -> {
            if (!isParentQuery(r)) {
                Thread.sleep(1_500); // a user query slower than the parent timeout
                return FakeServer.json(ids);
            }
            return FakeServer.json(found);
        })) {
            Config.getPref().put(PostpassPreferences.PREF_SERVER_URL, server.url("/api/"));
            Config.getPref().putInt(PostpassPreferences.PREF_PARENT_TIMEOUT_SECONDS, 1);
            PostpassQueryTask t = productionTask();
            t.realRun();
            assertNull(t.getError(), "the user's query waits for the main timeout");
            assertEquals(PostpassQueryTask.ParentStatus.FOUND, t.getParentStatus());
            assertEquals(108, t.getParents().size());
            assertNull(t.parentNotice());
        }
    }

    @Test
    void otherFailuresAreStillReportedAsFailures() throws Exception {
        String ids = resource("postpass/live/05-trailing-comment.json");
        try (FakeServer server = new FakeServer(r -> isParentQuery(r)
                ? new Object[] {504, "text/html", "<html><title>504 Gateway Time-out</title></html>"} : FakeServer.json(ids))) {
            Config.getPref().put(PostpassPreferences.PREF_SERVER_URL, server.url("/api/"));
            PostpassQueryTask t = productionTask();
            t.realRun();
            assertEquals(PostpassQueryTask.ParentStatus.FAILED, t.getParentStatus(), "a gateway's 504 page is an answer, not a read timeout");
            assertTrue(t.parentNotice().startsWith("Parent relations could not be looked up: "), t.parentNotice());
        }
    }
}
