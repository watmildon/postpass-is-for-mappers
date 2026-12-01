// SPDX-License-Identifier: MIT
package org.openstreetmap.josm.plugins.postpass.gui;

import static org.openstreetmap.josm.tools.I18n.tr;
import static org.openstreetmap.josm.tools.I18n.trn;

import java.awt.BorderLayout;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.GridBagLayout;
import java.awt.event.ActionEvent;

import javax.swing.AbstractAction;
import javax.swing.BorderFactory;
import javax.swing.Icon;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.event.ListSelectionEvent;
import javax.swing.event.ListSelectionListener;
import javax.swing.plaf.basic.BasicArrowButton;

import org.openstreetmap.josm.data.preferences.AbstractProperty;
import org.openstreetmap.josm.data.preferences.IntegerProperty;
import org.openstreetmap.josm.gui.download.AbstractDownloadSourcePanel;
import org.openstreetmap.josm.gui.download.DownloadSettings;
import org.openstreetmap.josm.gui.download.DownloadSourceSizingPolicy;
import org.openstreetmap.josm.gui.download.DownloadSourceSizingPolicy.AdjustableDownloadSizePolicy;
import org.openstreetmap.josm.gui.download.UserQueryList;
import org.openstreetmap.josm.gui.util.GuiHelper;
import org.openstreetmap.josm.gui.widgets.JosmTextArea;
import org.openstreetmap.josm.gui.widgets.UrlLabel;
import org.openstreetmap.josm.plugins.postpass.geocode.AreaLookup;
import org.openstreetmap.josm.plugins.postpass.query.PostpassQuery;
import org.openstreetmap.josm.plugins.postpass.query.QueryLanguage;
import org.openstreetmap.josm.plugins.postpass.query.QueryText;
import org.openstreetmap.josm.plugins.postpass.query.QueryValidation;
import org.openstreetmap.josm.plugins.postpass.task.FetchPlan;
import org.openstreetmap.josm.spi.preferences.Config;
import org.openstreetmap.josm.tools.GBC;
import org.openstreetmap.josm.tools.ImageProvider;
import org.openstreetmap.josm.tools.Utils;

/**
 * The Postpass tab: a query editor (SQL or Overpass QL, see {@link QueryLanguage}), a "Show SQL"
 * button, the saved-query list, the referrer and relation-member
 * choices and help links. Laid out like core's {@code OverpassDownloadSourcePanel}.
 */
public class PostpassDownloadSourcePanel extends AbstractDownloadSourcePanel<PostpassQuery> {

    static final String SIMPLE_NAME = "postpassdownloadpanel";
    /** Split height; a typed property because {@code AdjustableDownloadSizePolicy} requires one (core namespace). */
    private static final AbstractProperty<Integer> PANEL_SIZE_PROPERTY =
            new IntegerProperty(TAB_SPLIT_NAMESPACE + SIMPLE_NAME, 150).cached();
    private static final String ACTION_IMG_SUBDIR = "dialogs";

    private final JosmTextArea queryArea;
    private final UserQueryList queryList;
    private final JCheckBox referrers = new JCheckBox(tr("Download referrers"));
    private final JCheckBox fullRelations = new JCheckBox(tr("Download relation members"));
    private final JCheckBox parentRelations = new JCheckBox(tr("Download parent relations"));

    /**
     * @param ds the download source this panel belongs to
     */
    public PostpassDownloadSourcePanel(PostpassDownloadSource ds) {
        super(ds);
        setLayout(new BorderLayout());

        queryArea = new JosmTextArea(initialQuery(), 8, 80);
        queryArea.setFont(GuiHelper.getMonospacedFont(queryArea));

        queryList = new UserQueryList(this, queryArea, PostpassPreferences.PREF_QUERIES);
        queryList.setPreferredSize(new Dimension(350, 300));

        EditSnippetAction edit = new EditSnippetAction();
        RemoveSnippetAction remove = new RemoveSnippetAction();
        queryList.addSelectionListener(edit);
        queryList.addSelectionListener(remove);

        JPanel listPanel = new JPanel(new GridBagLayout());
        listPanel.add(new JLabel(tr("Your saved queries:")), GBC.eol().insets(2).anchor(GBC.CENTER));
        listPanel.add(queryList, GBC.eol().fill(GBC.BOTH));
        listPanel.add(new JButton(new AddSnippetAction()), GBC.std().fill(GBC.HORIZONTAL));
        listPanel.add(new JButton(edit), GBC.std().fill(GBC.HORIZONTAL));
        listPanel.add(new JButton(remove), GBC.std().fill(GBC.HORIZONTAL));
        listPanel.setVisible(Config.getPref().getBoolean(PostpassPreferences.PREF_QUERY_LIST_OPENED, false));

        JScrollPane scrollPane = new JScrollPane(queryArea);
        BasicArrowButton arrowButton = new BasicArrowButton(listPanel.isVisible()
                ? BasicArrowButton.EAST
                : BasicArrowButton.WEST);
        arrowButton.setToolTipText(tr("Show/hide your saved queries"));
        arrowButton.addActionListener(e -> {
            boolean open = !listPanel.isVisible();
            listPanel.setVisible(open);
            arrowButton.setDirection(open ? BasicArrowButton.EAST : BasicArrowButton.WEST);
            Config.getPref().putBoolean(PostpassPreferences.PREF_QUERY_LIST_OPENED, open);
        });

        JPanel innerPanel = new JPanel(new BorderLayout());
        innerPanel.add(scrollPane, BorderLayout.CENTER);
        innerPanel.add(arrowButton, BorderLayout.EAST);

        parentRelations.setToolTipText(PostpassPreferences.tip(
                tr("Also download the relations (routes, multipolygons, boundaries, turn restrictions...) "
                        + "that contain the objects found, without their members."),
                tr("With them loaded, JOSM knows that a way belongs to a relation and can warn you or update the relation "
                        + "when you split, reverse, merge or delete the way. Without them you can break a relation without noticing."),
                tr("Parents of nodes and ways are looked up with one more Postpass query. Parents of relations found "
                        + "are asked from the OSM API, one request per relation, for up to {0} relations.",
                        FetchPlan.MAX_RELATION_REFERRERS),
                tr("Not needed with \"Download referrers\", which brings them anyway."),
                tr("Default: on")));
        fullRelations.setToolTipText(PostpassPreferences.tip(
                tr("Download the relations your query found together with all their members, "
                        + "as (._;>;); does in an Overpass query."),
                tr("Boundaries and routes can be very large. Untick this to get the relations without their members."),
                tr("This is about relations the query itself found, not parent relations, which always come without members."),
                tr("Default: on")));
        referrers.setToolTipText(PostpassPreferences.tip(
                tr("Also download the ways and relations that use each object found."),
                tr("This costs one OSM API request per object, so it is slow for large results."),
                tr("It includes the parent relations, so the Postpass parent lookup is then skipped."),
                tr("Default: off")));
        referrers.setSelected(Config.getPref().getBoolean(PostpassPreferences.PREF_REFERRERS, false));
        fullRelations.setSelected(fullRelationsPreference());
        parentRelations.setSelected(parentRelationsPreference());

        JPanel options = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 2));
        options.add(parentRelations);
        options.add(referrers);
        options.add(fullRelations);
        JButton showSql = new JButton(tr("Show SQL"));
        showSql.setToolTipText(tr("Show the SQL that is sent to Postpass (an Overpass QL query is translated first)"));
        showSql.addActionListener(e -> showSql());
        options.add(showSql);
        options.add(new UrlLabel(PostpassPreferences.HELP_URL, tr("Postpass help")));
        options.add(new UrlLabel(PostpassPreferences.TERMS_URL, tr("Terms of use")));

        JPanel leftPanel = new JPanel(new GridBagLayout());
        JLabel queryLabel = new JLabel(tr("Query (SQL or Overpass QL):"));
        queryLabel.setToolTipText(tr("<html>SQL for Postpass, or a subset of Overpass QL (tag, bounding-box and {0} queries),<br>"
                + "which the plugin translates to SQL. See the plugin''s README for what is supported.</html>", "{{geocodeArea:...}}"));
        leftPanel.add(queryLabel, GBC.eol().insets(5, 1, 5, 1).anchor(GBC.NORTHWEST));
        leftPanel.add(new JLabel(), GBC.eol().fill(GBC.VERTICAL));
        leftPanel.setBorder(BorderFactory.createEmptyBorder(5, 5, 5, 5));

        add(leftPanel, BorderLayout.WEST);
        add(innerPanel, BorderLayout.CENTER);
        add(listPanel, BorderLayout.EAST);
        add(options, BorderLayout.SOUTH);

        setMinimumSize(new Dimension(450, 240));
    }

    /** The last query, or the default query when none was stored (or the stored one is blank). */
    static String initialQuery() {
        String last = Config.getPref().get(PostpassPreferences.PREF_QUERY, "");
        return last == null || last.isBlank() ? QueryText.DEFAULT_OVERPASS_QUERY : last;
    }

    @Override
    public PostpassQuery getData() {
        String sql = queryArea.getText();
        // Saved to the history once Postpass has answered without error (Overpass and Sophox do the same).
        Runnable onSuccess = () -> queryList.saveHistoricItem(sql);
        return new PostpassQuery(sql, null, false, false, referrers.isSelected(), fullRelations.isSelected(),
                parentRelations.isSelected(), onSuccess);
    }

    @Override
    public void rememberSettings() {
        Config.getPref().put(PostpassPreferences.PREF_QUERY, queryArea.getText());
        Config.getPref().putBoolean(PostpassPreferences.PREF_REFERRERS, referrers.isSelected());
        Config.getPref().putBoolean(PostpassPreferences.PREF_FULL_RELATIONS, fullRelations.isSelected());
        Config.getPref().putBoolean(PostpassPreferences.PREF_PARENT_RELATIONS, parentRelations.isSelected());
    }

    /** The remembered "Download relation members" choice; on unless the user turned it off. */
    static boolean fullRelationsPreference() {
        return Config.getPref().getBoolean(PostpassPreferences.PREF_FULL_RELATIONS, PostpassPreferences.DEFAULT_FULL_RELATIONS);
    }

    /** The remembered "Download parent relations" choice; on unless the user turned it off. */
    static boolean parentRelationsPreference() {
        return Config.getPref().getBoolean(PostpassPreferences.PREF_PARENT_RELATIONS, PostpassPreferences.DEFAULT_PARENT_RELATIONS);
    }

    @Override
    public void restoreSettings() {
        queryArea.setText(initialQuery());
        referrers.setSelected(Config.getPref().getBoolean(PostpassPreferences.PREF_REFERRERS, false));
        fullRelations.setSelected(fullRelationsPreference());
        parentRelations.setSelected(parentRelationsPreference());
    }

    /**
     * Shows the SQL for the query in the editor, or why there is none. Never uses the network: the
     * areas of {@code {{geocodeArea:...}}} are filled in when this JOSM session has already looked
     * them up (a download did), otherwise they are shown as {@code ?} and the note says so.
     */
    private void showSql() {
        String text = queryArea.getText();
        String sql;
        int open;
        try {
            sql = QueryValidation.sqlWithPlaceholders(text, AreaLookup::cached);
            open = (int) QueryValidation.areaNames(text).stream().filter(n -> AreaLookup.cached(n) == null).count();
        } catch (IllegalArgumentException e) {
            JOptionPane.showMessageDialog(this.getParent(), e.getMessage(), tr("Postpass"), JOptionPane.ERROR_MESSAGE);
            return;
        }
        JosmTextArea area = new JosmTextArea(sql, 20, 90);
        area.setFont(GuiHelper.getMonospacedFont(area));
        area.setEditable(false);
        area.setCaretPosition(0);
        JPanel p = new JPanel(new BorderLayout(0, 6));
        p.add(new JLabel(sqlPreviewNote(text, open)), BorderLayout.NORTH);
        p.add(new JScrollPane(area), BorderLayout.CENTER);
        JOptionPane.showMessageDialog(this.getParent(), p, tr("SQL sent to Postpass"), JOptionPane.PLAIN_MESSAGE);
    }

    /** The note above the SQL in "Show SQL": what the text is and what happens to it. */
    static String sqlPreviewNote(String query) {
        return sqlPreviewNote(query, 0);
    }

    /**
     * The note above the SQL in "Show SQL".
     *
     * @param openAreas how many {@code {{geocodeArea:...}}} areas are shown as {@code ?} (not looked up yet)
     */
    static String sqlPreviewNote(String query, int openAreas) {
        String rest = tr("{0} is replaced by the selected area, and the query is wrapped so that only the ids come back.", "{{bbox}}");
        String areas = openAreas == 0 ? "" : "<br>" + Utils.escapeReservedCharactersHTML(trn(
                "One area has not been looked up yet and is shown as ?. Download looks it up with Nominatim, then its polygon "
                + "in Postpass; after that, Show SQL shows it.",
                "{0} areas have not been looked up yet and are shown as ?. Download looks them up with Nominatim, then their "
                + "polygons in Postpass; after that, Show SQL shows them.", openAreas, openAreas));
        return "<html>" + (QueryLanguage.detect(query) == QueryLanguage.OVERPASS_QL
                ? tr("The Overpass QL query, translated to SQL.") : tr("The SQL query, cleaned up.")) + "<br>"
                + Utils.escapeReservedCharactersHTML(rest) + areas + "</html>";
    }

    @Override
    public boolean checkDownload(DownloadSettings settings) {
        String problem = QueryValidation.problem(queryArea.getText(), settings.getDownloadBounds().orElse(null));
        if (problem != null) {
            JOptionPane.showMessageDialog(this.getParent(), problem, tr("Postpass"), JOptionPane.ERROR_MESSAGE);
            return false;
        }
        return true;
    }

    @Override
    public Icon getIcon() {
        return ImageProvider.getIfAvailable("dialogs", "postpass");
    }

    @Override
    public String getSimpleName() {
        return SIMPLE_NAME;
    }

    @Override
    public DownloadSourceSizingPolicy getSizingPolicy() {
        return new AdjustableDownloadSizePolicy(PANEL_SIZE_PROPERTY, () -> 50);
    }

    /** Delegates to {@link UserQueryList#createNewItem()}. */
    private class AddSnippetAction extends AbstractAction {
        AddSnippetAction() {
            new ImageProvider(ACTION_IMG_SUBDIR, "add").getResource().attachImageIcon(this, true);
            putValue(SHORT_DESCRIPTION, tr("Add new snippet"));
        }

        @Override
        public void actionPerformed(ActionEvent e) {
            queryList.createNewItem();
        }
    }

    /** Delegates to {@link UserQueryList#removeSelectedItem()}. */
    private class RemoveSnippetAction extends AbstractAction implements ListSelectionListener {
        RemoveSnippetAction() {
            new ImageProvider(ACTION_IMG_SUBDIR, "delete").getResource().attachImageIcon(this, true);
            putValue(SHORT_DESCRIPTION, tr("Delete selected snippet"));
            checkEnabled();
        }

        @Override
        public void actionPerformed(ActionEvent e) {
            queryList.removeSelectedItem();
        }

        void checkEnabled() {
            setEnabled(queryList.getSelectedItem().isPresent());
        }

        @Override
        public void valueChanged(ListSelectionEvent e) {
            checkEnabled();
        }
    }

    /** Delegates to {@link UserQueryList#editSelectedItem()}. */
    private class EditSnippetAction extends AbstractAction implements ListSelectionListener {
        EditSnippetAction() {
            new ImageProvider(ACTION_IMG_SUBDIR, "edit").getResource().attachImageIcon(this, true);
            putValue(SHORT_DESCRIPTION, tr("Edit selected snippet"));
            checkEnabled();
        }

        @Override
        public void actionPerformed(ActionEvent e) {
            queryList.editSelectedItem();
        }

        void checkEnabled() {
            setEnabled(queryList.getSelectedItem().isPresent());
        }

        @Override
        public void valueChanged(ListSelectionEvent e) {
            checkEnabled();
        }
    }
}
