// SPDX-License-Identifier: MIT
package org.openstreetmap.josm.plugins.postpass.task;

import static org.openstreetmap.josm.tools.I18n.tr;
import static org.openstreetmap.josm.tools.I18n.trn;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import javax.swing.JOptionPane;

import org.openstreetmap.josm.actions.AutoScaleAction;
import org.openstreetmap.josm.data.osm.DataSet;
import org.openstreetmap.josm.data.osm.OsmPrimitive;
import org.openstreetmap.josm.data.osm.OsmPrimitiveType;
import org.openstreetmap.josm.data.osm.PrimitiveId;
import org.openstreetmap.josm.gui.MainApplication;
import org.openstreetmap.josm.gui.Notification;
import org.openstreetmap.josm.gui.io.DownloadPrimitivesWithReferrersTask;
import org.openstreetmap.josm.gui.util.GuiHelper;
import org.openstreetmap.josm.plugins.postpass.gui.PostpassPreferences;
import org.openstreetmap.josm.plugins.postpass.io.IdResultReader;
import org.openstreetmap.josm.plugins.postpass.query.PostpassQuery;
import org.openstreetmap.josm.tools.Logging;

/**
 * Hands the ids Postpass found to JOSM's own object download, after applying the limits.
 * Works like {@code DownloadPrimitiveAction.processItems}, with a layer name, and with a
 * follow-up that selects the downloaded objects and, if asked, zooms to them.
 */
public final class RefetchLauncher {

    private RefetchLauncher() {
    }

    /**
     * Apply the limits, ask or tell the user as needed, and submit the download. Runs on the EDT
     * (from the query task's {@code finish()}); the download itself is queued on
     * {@code MainApplication.worker}, after the current task, and nothing here waits for it.
     */
    public static void launch(IdResultReader.Result result, PostpassQuery query) {
        int confirmAbove = PostpassPreferences.confirmAbove();
        int max = PostpassPreferences.max();
        RefetchLimits.Decision decision = RefetchLimits.decide(result.getIds().size(), result.getRows(), confirmAbove, max);
        if (result.getSkipped() > 0 && decision != RefetchLimits.Decision.REFUSE) {
            new Notification(skippedText(result.getSkipped())).setIcon(JOptionPane.WARNING_MESSAGE).show();
        }
        switch (decision) {
        case EMPTY:
            new Notification(tr("Postpass returned no objects")).setIcon(JOptionPane.INFORMATION_MESSAGE).show();
            return;
        case REFUSE:
            JOptionPane.showMessageDialog(MainApplication.getMainFrame(), refuseText(max),
                    tr("Too many objects"), JOptionPane.ERROR_MESSAGE);
            return;
        case CONFIRM:
            int answer = JOptionPane.showConfirmDialog(MainApplication.getMainFrame(), confirmText(result),
                    tr("Download many objects?"), JOptionPane.YES_NO_OPTION, JOptionPane.QUESTION_MESSAGE);
            if (answer != JOptionPane.YES_OPTION) {
                return;
            }
            break;
        default:
            break;
        }
        submit(result.getIds(), query);
    }

    private static void submit(List<PrimitiveId> ids, PostpassQuery query) {
        Logging.info("Postpass: downloading " + ids.size() + " objects from the OSM API");
        final DownloadPrimitivesWithReferrersTask task = new DownloadPrimitivesWithReferrersTask(query.isNewLayer(),
                new ArrayList<>(ids), query.isReferrers(), query.isFullRelations(), layerName(query), null);
        MainApplication.worker.submit(task);
        final boolean zoom = query.isZoom();
        MainApplication.worker.submit(() -> {
            final List<PrimitiveId> downloaded = task.getDownloadedId();
            if (downloaded != null) {
                GuiHelper.runInEDT(() -> selectAndZoom(MainApplication.getLayerManager().getEditDataSet(), downloaded, zoom));
            }
        });
    }

    /**
     * Select the downloaded objects that are really in the edit dataset, and zoom to them.
     * {@code getDownloadedId()} returns every requested id unless the download was cancelled,
     * and {@code DataSet.setSelected} logs an error for each id it does not know, so only
     * objects that exist (and are not deleted) are passed on.
     */
    static void selectAndZoom(DataSet ds, List<PrimitiveId> downloaded, boolean zoom) {
        if (ds == null) {
            return;
        }
        List<OsmPrimitive> found = present(ds, downloaded);
        if (found.isEmpty()) {
            return;
        }
        ds.setSelected(found);
        if (zoom) {
            AutoScaleAction.zoomTo(found);
        }
    }

    /** The objects among {@code ids} that exist in {@code ds} and are not deleted. */
    static List<OsmPrimitive> present(DataSet ds, List<PrimitiveId> ids) {
        List<OsmPrimitive> found = new ArrayList<>();
        for (PrimitiveId id : ids) {
            OsmPrimitive p = ds.getPrimitiveById(id);
            if (p != null && !p.isDeleted()) {
                found.add(p);
            }
        }
        return found;
    }

    /** "Postpass: " and the query's label; used only when the objects go to a new layer. */
    static String layerName(PostpassQuery query) {
        return "Postpass: " + query.label();
    }

    static String skippedText(int skipped) {
        return trn("{0} row was skipped (no usable id)", "{0} rows were skipped (no usable id)", skipped, skipped);
    }

    static String refuseText(int max) {
        return tr("Postpass found more than {0} objects. Add a LIMIT or narrow the area.", max);
    }

    /** The confirmation question, with the count per type and the data timestamp. */
    static String confirmText(IdResultReader.Result result) {
        Map<OsmPrimitiveType, Integer> counts = result.countsByType();
        List<String> parts = new ArrayList<>();
        int nodes = Objects.requireNonNullElse(counts.get(OsmPrimitiveType.NODE), 0);
        int ways = Objects.requireNonNullElse(counts.get(OsmPrimitiveType.WAY), 0);
        int relations = Objects.requireNonNullElse(counts.get(OsmPrimitiveType.RELATION), 0);
        if (nodes > 0) {
            parts.add(trn("{0} node", "{0} nodes", nodes, nodes));
        }
        if (ways > 0) {
            parts.add(trn("{0} way", "{0} ways", ways, ways));
        }
        if (relations > 0) {
            parts.add(trn("{0} relation", "{0} relations", relations, relations));
        }
        String text = tr("Postpass found {0} objects ({1}). Download them all from the OSM API?",
                result.getIds().size(), String.join(", ", parts));
        if (result.getTimestamp() != null) {
            text += "\n" + tr("Postpass data as of {0}.", result.getTimestamp());
        }
        return text;
    }
}
