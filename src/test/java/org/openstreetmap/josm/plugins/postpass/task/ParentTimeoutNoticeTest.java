// SPDX-License-Identifier: MIT
package org.openstreetmap.josm.plugins.postpass.task;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.net.SocketTimeoutException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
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
 * The timeout notice names the read timeout the parent lookup's client actually had, not the
 * preference as it is when the notice is shown, and a connect timeout is an ordinary failure.
 */
class ParentTimeoutNoticeTest {
    @RegisterExtension
    static JosmTestSetup josm = new JosmTestSetup();

    private static final String QUERY = "SELECT osm_type, osm_id FROM postpass_polygon WHERE tags ? 'building'";

    @AfterEach
    void resetPreferences() {
        Config.getPref().put(PostpassPreferences.PREF_PARENT_TIMEOUT_SECONDS, null);
    }

    private static String ids() throws IOException {
        try (InputStream in = JosmTestSetup.resource("postpass/live/05-trailing-comment.json")) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static boolean isParentQuery(FakeServer.Request r) {
        String sql = URLDecoder.decode(r.body().split("&")[0].substring("data=".length()), StandardCharsets.UTF_8);
        return sql.contains("planet_osm_rels");
    }

    private static PostpassQueryTask task(Supplier<PostpassQueryTask.Runner> main, Supplier<PostpassQueryTask.Runner> parent) {
        return new PostpassQueryTask(new PostpassQuery(QUERY, null, false, false, false, false, true, null),
                NullProgressMonitor.INSTANCE, main, parent, question -> true);
    }

    @Test
    void noticeNamesTheTimeoutTheClientHad() throws Exception {
        String ids = ids();
        CountDownLatch release = new CountDownLatch(1);
        try (FakeServer server = new FakeServer(r -> {
            if (!isParentQuery(r)) {
                return FakeServer.json(ids);
            }
            release.await(30, TimeUnit.SECONDS);
            return FakeServer.json("{\"result\":[]}");
        })) {
            // The preference says 45 s, but this lookup's client was built with 1 s.
            Config.getPref().putInt(PostpassPreferences.PREF_PARENT_TIMEOUT_SECONDS, 45);
            String url = server.url("/api/");
            PostpassQueryTask t = task(() -> PostpassQueryTask.clientRunner(new PostpassClient(url, 300)),
                    () -> PostpassQueryTask.clientRunner(new PostpassClient(url, 1)));
            t.realRun();
            assertEquals(PostpassQueryTask.ParentStatus.TIMED_OUT, t.getParentStatus());
            assertTrue(t.parentNotice().contains("within 1 second"), t.parentNotice());
            assertFalse(t.parentNotice().contains("45"), t.parentNotice());
        } finally {
            release.countDown();
        }
    }

    /** A connect timeout (fixed 15 s) is not the read timeout: an ordinary failure, with no number. */
    @Test
    void connectTimeoutIsAnOrdinaryFailure() throws Exception {
        String ids = ids();
        PostpassQueryTask.Runner main = new PostpassQueryTask.Runner() {
            @Override
            public String run(String sql) {
                return ids;
            }

            @Override
            public void cancel() {
            }
        };
        PostpassQueryTask.Runner parent = new PostpassQueryTask.Runner() {
            @Override
            public String run(String sql) throws IOException {
                // What the client throws for a connect timeout: its describe() text around the JDK's exception.
                throw new IOException(PostpassClient.describe(new SocketTimeoutException("Connect timed out")),
                        new SocketTimeoutException("Connect timed out"));
            }

            @Override
            public void cancel() {
            }
        };
        PostpassQueryTask t = task(() -> main, () -> parent);
        t.realRun();
        assertEquals(PostpassQueryTask.ParentStatus.FAILED, t.getParentStatus());
        assertEquals("Parent relations could not be looked up: the server did not answer in time", t.parentNotice());
    }
}
