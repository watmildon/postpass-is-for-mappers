// SPDX-License-Identifier: MIT
package org.openstreetmap.josm.plugins.postpass.query;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.openstreetmap.josm.data.Bounds;
import org.openstreetmap.josm.plugins.postpass.JosmTestSetup;
import org.openstreetmap.josm.plugins.postpass.gui.PostpassPreferences;
import org.openstreetmap.josm.spi.preferences.Config;

/** The id wrapper around the user's SQL. */
class IdQueryTest {
    @RegisterExtension
    static JosmTestSetup josm = new JosmTestSetup();

    @Test
    void exactWrapperText() {
        assertEquals("SELECT DISTINCT osm_type, osm_id FROM (\nSELECT * FROM postpass_point\n) AS postpass_ids LIMIT 10001",
                IdQuery.wrap("SELECT * FROM postpass_point", 10_000));
    }

    @Test
    void limitIsOneAboveMax() {
        assertTrue(IdQuery.wrap("SELECT 1", 500).endsWith("\n) AS postpass_ids LIMIT 501"));
        assertTrue(IdQuery.wrap("SELECT 1", Integer.MAX_VALUE).endsWith("LIMIT 2147483648"), "no int overflow");
    }

    @Test
    void trailingCommentStaysOnItsOwnLine() {
        String q = "SELECT osm_type, osm_id FROM postpass_polygon WHERE tags ? 'building' -- buildings only";
        String wrapped = IdQuery.wrap(q, 20);
        assertTrue(wrapped.contains("-- buildings only\n) AS postpass_ids LIMIT 21"), wrapped);
    }

    /** The request recorded live in S1 (answered 200) is exactly what the plugin builds. */
    @Test
    void matchesRecordedLiveRequest() throws IOException {
        String recorded;
        try (InputStream in = JosmTestSetup.resource("postpass/live/05-trailing-comment.sql")) {
            recorded = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        Bounds markt = new Bounds(49.0085, 8.403, 49.01, 8.4055, false);
        String sql = QueryValidation.prepare(
                "SELECT osm_type, osm_id FROM postpass_polygon WHERE tags ? 'building' AND geom && {{bbox}} -- buildings only", markt);
        assertEquals(recorded, IdQuery.wrap(sql, 20));
    }

    @Test
    void maxFromPreferences() {
        try {
            assertEquals(PostpassPreferences.DEFAULT_MAX, IdQuery.maxFromPreferences());
            Config.getPref().putInt(PostpassPreferences.PREF_MAX, 250);
            assertEquals(250, IdQuery.maxFromPreferences());
            Config.getPref().putInt(PostpassPreferences.PREF_MAX, 0);
            assertEquals(1, IdQuery.maxFromPreferences(), "never below 1");
        } finally {
            Config.getPref().put(PostpassPreferences.PREF_MAX, null);
        }
    }
}
