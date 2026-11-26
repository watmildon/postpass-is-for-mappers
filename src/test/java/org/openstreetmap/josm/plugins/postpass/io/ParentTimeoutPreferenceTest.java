// SPDX-License-Identifier: MIT
package org.openstreetmap.josm.plugins.postpass.io;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.SocketTimeoutException;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.openstreetmap.josm.plugins.postpass.JosmTestSetup;
import org.openstreetmap.josm.plugins.postpass.gui.PostpassPreferences;
import org.openstreetmap.josm.spi.preferences.Config;

/** The parent lookup's own timeout preference (PLAN.md section 4.5) and the client built from it. */
class ParentTimeoutPreferenceTest {
    @RegisterExtension
    static JosmTestSetup josm = new JosmTestSetup();

    @Test
    void keyDefaultAndFloor() {
        assertEquals("postpass.parentRelations.timeout.seconds", PostpassPreferences.PREF_PARENT_TIMEOUT_SECONDS);
        try {
            assertEquals(30, PostpassPreferences.parentTimeoutSeconds());
            Config.getPref().putInt(PostpassPreferences.PREF_PARENT_TIMEOUT_SECONDS, 0);
            assertEquals(1, PostpassPreferences.parentTimeoutSeconds());
            Config.getPref().putInt(PostpassPreferences.PREF_PARENT_TIMEOUT_SECONDS, 45);
            assertEquals(45, PostpassPreferences.parentTimeoutSeconds());
        } finally {
            Config.getPref().put(PostpassPreferences.PREF_PARENT_TIMEOUT_SECONDS, null);
        }
    }

    @Test
    void parentClientUsesItsOwnTimeout() {
        try {
            assertEquals(30_000, PostpassClient.forParentLookup().getReadTimeoutMs());
            assertEquals(300_000, PostpassClient.fromPreferences().getReadTimeoutMs(), "the query keeps the main timeout");
            Config.getPref().putInt(PostpassPreferences.PREF_PARENT_TIMEOUT_SECONDS, 12);
            assertEquals(12_000, PostpassClient.forParentLookup().getReadTimeoutMs());
            assertEquals(300_000, PostpassClient.fromPreferences().getReadTimeoutMs());
        } finally {
            Config.getPref().put(PostpassPreferences.PREF_PARENT_TIMEOUT_SECONDS, null);
        }
    }

    @Test
    void timeoutIsRecognisedThroughTheWrapper() {
        assertTrue(PostpassClient.isTimeout(new IOException("the server did not answer in time", new SocketTimeoutException("Read timed out"))));
        assertFalse(PostpassClient.isTimeout(new IOException("could not connect to the server")));
        assertFalse(PostpassClient.isTimeout(PostpassException.fromResponse(504, "text/html",
                "<html><title>504 Gateway Time-out</title></html>")));
    }

    /** A real read timeout against the fake server, through the client's own error mapping. */
    @Test
    void readTimeoutIsMappedAndRecognised() throws Exception {
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        try (FakeServer server = new FakeServer(r -> {
            release.await(30, java.util.concurrent.TimeUnit.SECONDS);
            return FakeServer.json("{\"result\":[]}");
        })) {
            PostpassClient client = new PostpassClient(server.url("/api/"), 1, "test");
            IOException e = org.junit.jupiter.api.Assertions.assertThrows(IOException.class, () -> client.interpreter("SELECT 1"));
            assertEquals("the server did not answer in time", e.getMessage());
            assertTrue(PostpassClient.isTimeout(e));
        } finally {
            release.countDown();
        }
    }
}
