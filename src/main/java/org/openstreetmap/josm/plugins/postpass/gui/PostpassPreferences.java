// SPDX-License-Identifier: MIT
package org.openstreetmap.josm.plugins.postpass.gui;

import static org.openstreetmap.josm.tools.I18n.tr;

import java.awt.FlowLayout;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;

import javax.swing.Box;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JSpinner;
import javax.swing.JTextField;
import javax.swing.SpinnerNumberModel;

import org.openstreetmap.josm.gui.preferences.DefaultTabPreferenceSetting;
import org.openstreetmap.josm.gui.preferences.PreferenceTabbedPane;
import org.openstreetmap.josm.gui.widgets.UrlLabel;
import org.openstreetmap.josm.spi.preferences.Config;
import org.openstreetmap.josm.tools.Utils;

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
        createPreferenceTabWithScrollPane(gui, buildPanel());
    }

    /** The tab's content, filled from the stored preferences. Every label, input and unit has a tooltip. */
    JPanel buildPanel() {
        JPanel panel = new JPanel(new GridBagLayout());
        GridBagConstraints gc = new GridBagConstraints();
        gc.insets = new Insets(4, 4, 4, 4);
        gc.anchor = GridBagConstraints.WEST;
        gc.gridx = 0;
        gc.gridy = 0;
        panel.add(label(tr("Postpass server:"), serverUrl, tip(
                tr("Base address of the Postpass API. The plugin adds ''interpreter'' to it."),
                tr("Change it to send your queries to your own Postpass server."),
                tr("Default: {0}", DEFAULT_SERVER_URL))), gc);
        gc.gridx = 1;
        gc.fill = GridBagConstraints.HORIZONTAL;
        gc.weightx = 1;
        panel.add(serverUrl, gc);
        gc.gridx = 2;
        gc.fill = GridBagConstraints.NONE;
        gc.weightx = 0;
        JButton reset = new JButton(tr("Reset to default"));
        reset.addActionListener(e -> serverUrl.setText(DEFAULT_SERVER_URL));
        reset.setToolTipText(tr("Use the public Postpass server run by Geofabrik"));
        panel.add(reset, gc);

        addRow(panel, gc, tr("Wait for an answer:"), timeout, tr("seconds"), tip(
                tr("How long to wait for Postpass to answer your query."),
                tr("Relation queries and large areas can take a minute or more. "
                        + "You can always cancel a running query, whatever is set here."),
                tr("Default: {0}", DEFAULT_TIMEOUT_SECONDS)));
        addRow(panel, gc, tr("Wait for parent relations:"), parentTimeout, tr("seconds"), tip(
                tr("How long to wait for the lookup of the relations that contain the objects found."),
                tr("If it takes longer, the objects are downloaded without their parent relations."),
                tr("Default: {0}", DEFAULT_PARENT_TIMEOUT_SECONDS)));
        addRow(panel, gc, tr("Ask before downloading more than:"), confirmAbove, tr("objects"), tip(
                tr("If a query finds more objects than this, you are asked before they are downloaded from the OSM API."),
                tr("Large downloads take longer and put more load on the OSM servers."),
                tr("Default: {0}", DEFAULT_CONFIRM_ABOVE)));
        addRow(panel, gc, tr("Never download more than:"), max, tr("objects"), tip(
                tr("A query that finds more objects than this is refused and nothing is downloaded."),
                tr("Narrow the area or the filter, or add a LIMIT to an SQL query. The highest value allowed is {0}.", MAX_MAX),
                tr("Default: {0}", DEFAULT_MAX)));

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

        serverUrl.setText(serverUrl());
        timeout.setValue(Math.min(MAX_TIMEOUT_SECONDS, Math.max(10, timeoutSeconds())));
        parentTimeout.setValue(Math.min(MAX_TIMEOUT_SECONDS, Math.max(MIN_PARENT_TIMEOUT_SECONDS, parentTimeoutSeconds())));
        confirmAbove.setValue(Math.min(MAX_MAX, confirmAbove()));
        max.setValue(Math.min(MAX_MAX, max()));
        return panel;
    }

    /** A wrapped tooltip of several sentences, one paragraph each. */
    static String tip(String... paragraphs) {
        StringBuilder sb = new StringBuilder("<html><body width=\"340\">");
        for (int i = 0; i < paragraphs.length; i++) {
            sb.append(i == 0 ? "" : "<br><br>").append(Utils.escapeReservedCharactersHTML(paragraphs[i]));
        }
        return sb.append("</body></html>").toString();
    }

    private static JLabel label(String text, JComponent input, String tip) {
        JLabel label = new JLabel(text);
        label.setLabelFor(input);
        label.setToolTipText(tip);
        input.setToolTipText(tip);
        return label;
    }

    /** A spinner row; the unit sits right after the spinner, with the same tooltip as label and spinner. */
    private static void addRow(JPanel panel, GridBagConstraints gc, String text, JSpinner spinner, String unit, String tip) {
        gc.gridx = 0;
        gc.gridy++;
        panel.add(label(text, spinner, tip), gc);
        // The spinner's text field is a separate component and would otherwise show no tooltip.
        if (spinner.getEditor() instanceof JSpinner.DefaultEditor editor) {
            editor.getTextField().setToolTipText(tip);
        }
        JLabel unitLabel = new JLabel(unit);
        unitLabel.setToolTipText(tip);
        JPanel field = new JPanel(new FlowLayout(FlowLayout.LEADING, 0, 0));
        field.add(spinner);
        field.add(Box.createHorizontalStrut(6));
        field.add(unitLabel);
        gc.gridx = 1;
        gc.gridwidth = 2;
        panel.add(field, gc);
        gc.gridwidth = 1;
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
