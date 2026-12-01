// SPDX-License-Identifier: MIT
package org.openstreetmap.josm.plugins.postpass.gui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.Component;
import java.awt.Container;
import java.util.ArrayList;
import java.util.List;

import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JSpinner;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.openstreetmap.josm.plugins.postpass.JosmTestSetup;
import org.openstreetmap.josm.plugins.postpass.query.QueryText;
import org.openstreetmap.josm.spi.preferences.Config;

/** Preference keys (PLAN.md section 4.5), defaults and the tab's stored query. */
class PostpassPreferencesTest {
    @RegisterExtension
    static JosmTestSetup josm = new JosmTestSetup();

    @Test
    void keysMatchThePlan() {
        assertEquals("postpass.server.url", PostpassPreferences.PREF_SERVER_URL);
        assertEquals("postpass.timeout.seconds", PostpassPreferences.PREF_TIMEOUT_SECONDS);
        assertEquals("postpass.refetch.confirmAbove", PostpassPreferences.PREF_CONFIRM_ABOVE);
        assertEquals("postpass.refetch.max", PostpassPreferences.PREF_MAX);
        assertEquals("postpass.refetch.referrers", PostpassPreferences.PREF_REFERRERS);
        assertEquals("postpass.refetch.fullRelations", PostpassPreferences.PREF_FULL_RELATIONS);
        assertEquals("postpass.query", PostpassPreferences.PREF_QUERY);
        assertEquals("postpass.queries", PostpassPreferences.PREF_QUERIES);
        assertEquals("postpass.query-list.opened", PostpassPreferences.PREF_QUERY_LIST_OPENED);
        assertEquals("download.tabsplit.postpassdownloadpanel",
                PostpassDownloadSourcePanel.TAB_SPLIT_NAMESPACE + PostpassDownloadSourcePanel.SIMPLE_NAME);
    }

    @Test
    void parentRelationsAreOnByDefault() {
        assertEquals("postpass.refetch.parentRelations", PostpassPreferences.PREF_PARENT_RELATIONS);
        try {
            assertEquals(true, PostpassDownloadSourcePanel.parentRelationsPreference());
            Config.getPref().putBoolean(PostpassPreferences.PREF_PARENT_RELATIONS, false);
            assertEquals(false, PostpassDownloadSourcePanel.parentRelationsPreference(), "the user's choice is remembered");
        } finally {
            Config.getPref().put(PostpassPreferences.PREF_PARENT_RELATIONS, null);
        }
    }

    @Test
    void downloadSourceIsExpertOnlyTab() {
        PostpassDownloadSource source = new PostpassDownloadSource();
        assertEquals(true, source.onlyExpert());
        assertEquals("Download from Postpass", source.getLabel());
    }

    @Test
    void defaults() {
        assertEquals("https://postpass.geofabrik.de/api/", PostpassPreferences.serverUrl());
        assertEquals(300, PostpassPreferences.timeoutSeconds());
        assertEquals(500, PostpassPreferences.confirmAbove());
        assertEquals(10_000, PostpassPreferences.max());
    }

    @Test
    void storedValuesAndFloors() {
        try {
            Config.getPref().put(PostpassPreferences.PREF_SERVER_URL, "  http://localhost:8081/  ");
            Config.getPref().putInt(PostpassPreferences.PREF_TIMEOUT_SECONDS, 0);
            Config.getPref().putInt(PostpassPreferences.PREF_CONFIRM_ABOVE, -3);
            Config.getPref().putInt(PostpassPreferences.PREF_MAX, 250);
            assertEquals("http://localhost:8081/", PostpassPreferences.serverUrl());
            assertEquals(1, PostpassPreferences.timeoutSeconds());
            assertEquals(1, PostpassPreferences.confirmAbove());
            assertEquals(250, PostpassPreferences.max());
            Config.getPref().put(PostpassPreferences.PREF_SERVER_URL, "   ");
            assertEquals(PostpassPreferences.DEFAULT_SERVER_URL, PostpassPreferences.serverUrl(), "blank means the default");
        } finally {
            for (String k : new String[] {PostpassPreferences.PREF_SERVER_URL, PostpassPreferences.PREF_TIMEOUT_SECONDS,
                PostpassPreferences.PREF_CONFIRM_ABOVE, PostpassPreferences.PREF_MAX}) {
                Config.getPref().put(k, null);
            }
        }
    }

    @Test
    void tabShowsDefaultQueryUntilOneIsStored() {
        try {
            assertEquals(QueryText.DEFAULT_OVERPASS_QUERY, PostpassDownloadSourcePanel.initialQuery());
            Config.getPref().put(PostpassPreferences.PREF_QUERY, "  \n");
            assertEquals(QueryText.DEFAULT_OVERPASS_QUERY, PostpassDownloadSourcePanel.initialQuery(), "an emptied editor shows the default again");
            Config.getPref().put(PostpassPreferences.PREF_QUERY, "SELECT osm_type, osm_id FROM postpass_point");
            assertEquals("SELECT osm_type, osm_id FROM postpass_point", PostpassDownloadSourcePanel.initialQuery());
        } finally {
            Config.getPref().put(PostpassPreferences.PREF_QUERY, null);
        }
    }

    /** The tab explains itself: every label, input and unit has a tooltip, and a unit follows its spinner. */
    @Test
    void everySettingHasATooltip() {
        List<JComponent> all = new ArrayList<>();
        collect(new PostpassPreferences().buildPanel(), all);
        int spinners = 0;
        int labelled = 0;
        for (JComponent c : all) {
            if (c instanceof JSpinner spinner) {
                spinners++;
                assertTrue(spinner.getToolTipText().contains("Default: "), spinner.getToolTipText());
                assertEquals(spinner.getToolTipText(),
                        ((JSpinner.DefaultEditor) spinner.getEditor()).getTextField().getToolTipText(), "the text field too");
                Container row = spinner.getParent();
                JLabel unit = (JLabel) row.getComponent(row.getComponentCount() - 1);
                assertTrue(List.of("seconds", "objects").contains(unit.getText()), unit.getText());
                assertEquals(spinner.getToolTipText(), unit.getToolTipText());
            } else if (c instanceof JLabel label && label.getLabelFor() != null) {
                labelled++;
                assertNotNull(label.getToolTipText(), label.getText());
                assertEquals(((JComponent) label.getLabelFor()).getToolTipText(), label.getToolTipText(), label.getText());
            }
        }
        assertEquals(4, spinners);
        assertEquals(5, labelled, "the server field and the four spinners");
    }

    private static void collect(Container parent, List<JComponent> into) {
        for (Component c : parent.getComponents()) {
            if (c instanceof JComponent jc) {
                into.add(jc);
                collect(jc, into);
            }
        }
    }
}
