// SPDX-License-Identifier: MIT
package org.openstreetmap.josm.plugins.postpass.gui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.openstreetmap.josm.plugins.postpass.JosmTestSetup;
import org.openstreetmap.josm.spi.preferences.Config;

/** "Download relation members" is on by default (PLAN.md D17); the "Show SQL" note. */
class RelationMembersDefaultTest {
    @RegisterExtension
    static JosmTestSetup josm = new JosmTestSetup();

    @Test
    void fullRelationsAreOnByDefault() {
        assertEquals(true, PostpassPreferences.DEFAULT_FULL_RELATIONS);
        try {
            assertEquals(true, PostpassDownloadSourcePanel.fullRelationsPreference());
            Config.getPref().putBoolean(PostpassPreferences.PREF_FULL_RELATIONS, false);
            assertEquals(false, PostpassDownloadSourcePanel.fullRelationsPreference(), "the user's choice is remembered");
        } finally {
            Config.getPref().put(PostpassPreferences.PREF_FULL_RELATIONS, null);
        }
    }

    @Test
    void sqlPreviewNote() {
        String oql = PostpassDownloadSourcePanel.sqlPreviewNote("node[amenity=cafe]({{bbox}});out;");
        assertTrue(oql.startsWith("<html>The Overpass QL query, translated to SQL.<br>{{bbox}} is replaced"), oql);
        String sql = PostpassDownloadSourcePanel.sqlPreviewNote("SELECT 1");
        assertTrue(sql.startsWith("<html>The SQL query, cleaned up.<br>"), sql);
    }
}
