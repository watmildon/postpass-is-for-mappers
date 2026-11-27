// SPDX-License-Identifier: MIT
package org.openstreetmap.josm.plugins.postpass.gui;

import static org.openstreetmap.josm.tools.I18n.tr;

import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;

import javax.swing.JButton;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JSpinner;
import javax.swing.JTextField;
import javax.swing.SpinnerNumberModel;

import org.openstreetmap.josm.gui.preferences.DefaultTabPreferenceSetting;
import org.openstreetmap.josm.gui.preferences.PreferenceTabbedPane;
import org.openstreetmap.josm.gui.widgets.UrlLabel;
import org.openstreetmap.josm.spi.preferences.Config;

/**
 * Preferences tab: the Postpass server, how long to wait for it, and the refetch limits.
 * Holds every preference key of the plugin (PLAN.md section 4.5), all raw {@code Config.getPref()}.
 */
public class PostpassPreferences extends DefaultTabPreferenceSetting {
    /** Base URL of the Postpass API; {@code interpreter} is appended. */
    public static final String PREF_SERVER_URL = "postpass.server.url";
    public static final String DEFAULT_SERVER_URL = "https://postpass.geofabrik.de/api/";
    /** Read timeout for a query, in seconds. */
    public static final String PREF_TIMEOUT_SECONDS = "postpass.timeout.seconds";
    public static final int DEFAULT_TIMEOUT_SECONDS = 300;
    /**
     * Read timeout for the parent-relation lookup, in seconds. Kept short: the lookup is optional and
     * the object download waits for it. Measured at 0.5 to 1.5 s for up to 10,000 ids (PLAN.md S3).
     */
    public static final String PREF_PARENT_TIMEOUT_SECONDS = "postpass.parentRelations.timeout.seconds";
    public static final int DEFAULT_PARENT_TIMEOUT_SECONDS = 30;
    /** Ask before fetching more objects than this. */
    public static final String PREF_CONFIRM_ABOVE = "postpass.refetch.confirmAbove";
    public static final int DEFAULT_CONFIRM_ABOVE = 500;
    /** Refuse to fetch more objects than this; also the id query's LIMIT (plus one). */
    public static final String PREF_MAX = "postpass.refetch.max";
    public static final int DEFAULT_MAX = 10_000;
    /** The tab's "Download referrers" checkbox. */
    public static final String PREF_REFERRERS = "postpass.refetch.referrers";
    /** The tab's "Download relation members" checkbox; on by default (owner's decision, PLAN.md D17). */
    public static final String PREF_FULL_RELATIONS = "postpass.refetch.fullRelations";
    public static final boolean DEFAULT_FULL_RELATIONS = true;
    /** The tab's "Download parent relations" checkbox (looked up through Postpass). */
    public static final String PREF_PARENT_RELATIONS = "postpass.refetch.parentRelations";
    public static final boolean DEFAULT_PARENT_RELATIONS = true;
    /** The last query in the tab; empty means show the default query. */
    public static final String PREF_QUERY = "postpass.query";
    /** Saved queries and history, in {@code UserQueryList} format. */
    public static final String PREF_QUERIES = "postpass.queries";
    /** Whether the saved-query list is open. */
    public static final String PREF_QUERY_LIST_OPENED = "postpass.query-list.opened";

    /** Postpass terms of use (on the Geofabrik instance's home page). */
    public static final String TERMS_URL = "https://postpass.geofabrik.de/";
    /** Postpass documentation on the OSM wiki. */
    public static final String HELP_URL = "https://wiki.openstreetmap.org/wiki/Postpass";

    static final int MAX_TIMEOUT_SECONDS = 36_000;
    static final int MIN_PARENT_TIMEOUT_SECONDS = 5;
    /**
     * Highest value for either limit. At this many rows the id answer stays far below
     * {@code PostpassClient}'s 16 MB answer cap, so the refusal always comes first.
     */
    public static final int MAX_MAX = 100_000;

    private final JTextField serverUrl = new JTextField(40);
    private final JSpinner timeout = new JSpinner(new SpinnerNumberModel(DEFAULT_TIMEOUT_SECONDS, 10, MAX_TIMEOUT_SECONDS, 30));
    private final JSpinner parentTimeout = new JSpinner(
            new SpinnerNumberModel(DEFAULT_PARENT_TIMEOUT_SECONDS, MIN_PARENT_TIMEOUT_SECONDS, MAX_TIMEOUT_SECONDS, 10));
    private final JSpinner confirmAbove = new JSpinner(new SpinnerNumberModel(DEFAULT_CONFIRM_ABOVE, 1, MAX_MAX, 100));
    private final JSpinner max = new JSpinner(new SpinnerNumberModel(DEFAULT_MAX, 1, MAX_MAX, 1000));

    public PostpassPreferences() {
        super("postpass", tr("Postpass"), tr("Settings for downloading objects found with Postpass queries"));
    }

    /** The configured server base URL, or the default when none is set. */
    public static String serverUrl() {
        String url = Config.getPref().get(PREF_SERVER_URL, DEFAULT_SERVER_URL);
        return url == null || url.isBlank() ? DEFAULT_SERVER_URL : url.strip();
    }

    /** Read timeout in seconds, at least 1. */
    public static int timeoutSeconds() {
        return Math.max(1, Config.getPref().getInt(PREF_TIMEOUT_SECONDS, DEFAULT_TIMEOUT_SECONDS));
    }

    /** Read timeout of the parent-relation lookup in seconds, at least 1. */
    public static int parentTimeoutSeconds() {
        return Math.max(1, Config.getPref().getInt(PREF_PARENT_TIMEOUT_SECONDS, DEFAULT_PARENT_TIMEOUT_SECONDS));
    }

    /** Confirm above this many objects, at least 1. */
    public static int confirmAbove() {
        return Math.max(1, Config.getPref().getInt(PREF_CONFIRM_ABOVE, DEFAULT_CONFIRM_ABOVE));
    }

    /** Refuse above this many objects, between 1 and {@link #MAX_MAX}. */
    public static int max() {
        return Math.min(MAX_MAX, Math.max(1, Config.getPref().getInt(PREF_MAX, DEFAULT_MAX)));
    }

    @Override
    public void addGui(PreferenceTabbedPane gui) {
        JPanel panel = new JPanel(new GridBagLayout());
        GridBagConstraints gc = new GridBagConstraints();
        gc.insets = new Insets(4, 4, 4, 4);
        gc.anchor = GridBagConstraints.WEST;
        gc.gridx = 0;
        gc.gridy = 0;
        panel.add(new JLabel(tr("Postpass server:")), gc);
        gc.gridx = 1;
        gc.fill = GridBagConstraints.HORIZONTAL;
        gc.weightx = 1;
        panel.add(serverUrl, gc);
        gc.gridx = 2;
        gc.fill = GridBagConstraints.NONE;
        gc.weightx = 0;
        JButton reset = new JButton(tr("Reset to default"));
        reset.addActionListener(e -> serverUrl.setText(DEFAULT_SERVER_URL));
        panel.add(reset, gc);

        gc.gridx = 0;
        gc.gridy++;
        panel.add(new JLabel(tr("Wait for an answer (seconds):")), gc);
        gc.gridx = 1;
        panel.add(timeout, gc);

        gc.gridx = 0;
        gc.gridy++;
        panel.add(new JLabel(tr("Wait for parent relations (seconds):")), gc);
        gc.gridx = 1;
        panel.add(parentTimeout, gc);

        gc.gridx = 0;
        gc.gridy++;
        panel.add(new JLabel(tr("Ask before downloading more than:")), gc);
        gc.gridx = 1;
        panel.add(confirmAbove, gc);
        gc.gridx = 2;
        panel.add(new JLabel(tr("objects")), gc);

        gc.gridx = 0;
        gc.gridy++;
        panel.add(new JLabel(tr("Never download more than:")), gc);
        gc.gridx = 1;
        panel.add(max, gc);
        gc.gridx = 2;
        panel.add(new JLabel(tr("objects")), gc);

        gc.gridx = 0;
        gc.gridy++;
        gc.gridwidth = 3;
        gc.insets = new Insets(12, 4, 4, 4);
        panel.add(new JLabel(tr("<html>The public Postpass server is run by Geofabrik on a best-effort basis. "
                + "Please read its terms of use; heavy users should run their own server.</html>")), gc);
        gc.gridy++;
        gc.insets = new Insets(4, 4, 4, 4);
        panel.add(new UrlLabel(TERMS_URL, tr("Postpass terms of use")), gc);
        gc.gridy++;
        gc.weighty = 1;
        panel.add(new JPanel(), gc);

        serverUrl.setToolTipText(tr("Base address of the Postpass API; ''interpreter'' is added to it"));
        timeout.setToolTipText(tr("How long to wait for Postpass to answer a query. Cancel always works."));
        parentTimeout.setToolTipText(tr("How long to wait for the parent relation lookup. "
                + "If it takes longer, the objects are downloaded without their parent relations."));
        confirmAbove.setToolTipText(tr("Above this many objects you are asked before they are downloaded from the OSM API"));
        max.setToolTipText(tr("Queries finding more objects than this are refused; add a LIMIT or narrow the area"));

        serverUrl.setText(serverUrl());
        timeout.setValue(Math.min(MAX_TIMEOUT_SECONDS, Math.max(10, timeoutSeconds())));
        parentTimeout.setValue(Math.min(MAX_TIMEOUT_SECONDS, Math.max(MIN_PARENT_TIMEOUT_SECONDS, parentTimeoutSeconds())));
        confirmAbove.setValue(Math.min(MAX_MAX, confirmAbove()));
        max.setValue(Math.min(MAX_MAX, max()));
        createPreferenceTabWithScrollPane(gui, panel);
    }

    @Override
    public boolean ok() {
        String url = serverUrl.getText().strip();
        // The default is stored as "unset", so a future change of the default reaches the user.
        Config.getPref().put(PREF_SERVER_URL, url.isEmpty() || DEFAULT_SERVER_URL.equals(url) ? null : url);
        Config.getPref().putInt(PREF_TIMEOUT_SECONDS, ((Number) timeout.getValue()).intValue());
        Config.getPref().putInt(PREF_PARENT_TIMEOUT_SECONDS, ((Number) parentTimeout.getValue()).intValue());
        Config.getPref().putInt(PREF_CONFIRM_ABOVE, ((Number) confirmAbove.getValue()).intValue());
        Config.getPref().putInt(PREF_MAX, ((Number) max.getValue()).intValue());
        return false;
    }
}
