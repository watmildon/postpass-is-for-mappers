// SPDX-License-Identifier: MIT
package org.openstreetmap.josm.plugins.postpass.task;

import static org.openstreetmap.josm.tools.I18n.tr;
import static org.openstreetmap.josm.tools.I18n.trn;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.Predicate;

import org.openstreetmap.josm.actions.AutoScaleAction;
import org.openstreetmap.josm.actions.downloadtasks.DownloadReferrersTask;
import org.openstreetmap.josm.data.osm.DataSet;
import org.openstreetmap.josm.data.osm.OsmPrimitive;
import org.openstreetmap.josm.data.osm.OsmPrimitiveType;
import org.openstreetmap.josm.data.osm.PrimitiveId;
import org.openstreetmap.josm.gui.MainApplication;
import org.openstreetmap.josm.gui.io.DownloadPrimitivesTask;
import org.openstreetmap.josm.gui.io.DownloadPrimitivesWithReferrersTask;
import org.openstreetmap.josm.gui.layer.OsmDataLayer;
import org.openstreetmap.josm.gui.util.GuiHelper;
import org.openstreetmap.josm.plugins.postpass.io.IdResultReader;
import org.openstreetmap.josm.plugins.postpass.query.PostpassQuery;
import org.openstreetmap.josm.tools.Logging;

/**
 * Hands the ids Postpass found, and their parent relations, to JOSM's own object download.
 * Works like {@code DownloadPrimitiveAction.processItems}, with a layer name, and with a
 * follow-up that selects the query's objects and, if asked, zooms to them. Also holds the texts
 * of the limit dialogs.
 */
public final class RefetchLauncher {

    private RefetchLauncher() {
    }

    /**
     * Queue the object download on {@code MainApplication.worker}, after the current task, as
     * planned by {@link FetchPlan}. The first step creates or fills the layer; once it is done, the
     * layer that really holds the results is looked up on the EDT, the results there are selected
     * (and zoomed to), and the remaining steps are queued into that layer. If no result object is
     * in any layer (the first fetch failed or found nothing), the remaining steps are dropped.
     * Runs on the EDT from the query task's {@code finish()}; nothing waits for a download.
     *
     * @param plan the steps
     * @param results the query's objects (after the limits and any confirmation)
     * @param query the request, for the layer and the choices
     */
    public static void submit(FetchPlan plan, List<PrimitiveId> results, PostpassQuery query) {
        FetchPlan.Step first = plan.getSteps().get(0);
        Logging.info("Postpass: downloading " + first.getIds().size() + " objects from the OSM API, "
                + (plan.getSteps().size() - 1) + " more step(s) after that");
        final DownloadPrimitivesWithReferrersTask task = new DownloadPrimitivesWithReferrersTask(query.isNewLayer(),
                new ArrayList<>(first.getIds()), first.isReferrers(), first.isFull(), layerName(query), null);
        MainApplication.worker.submit(task);
        final List<PrimitiveId> select = new ArrayList<>(results);
        final boolean zoom = query.isZoom();
        MainApplication.worker.submit(() -> {
            if (task.getDownloadedId() != null) { // null: cancelled
                GuiHelper.runInEDT(() -> afterFirstFetch(plan, select, zoom));
            }
        });
    }

    /** On the EDT, after the first fetch: select and zoom, then queue the other steps into the results' layer. */
    private static void afterFirstFetch(FetchPlan plan, List<PrimitiveId> results, boolean zoom) {
        List<OsmDataLayer> candidates = new ArrayList<>();
        OsmDataLayer edit = MainApplication.getLayerManager().getEditLayer();
        if (edit != null) {
            candidates.add(edit);
        }
        for (OsmDataLayer l : MainApplication.getLayerManager().getLayersOfType(OsmDataLayer.class)) {
            if (l != edit) {
                candidates.add(l);
            }
        }
        OsmDataLayer layer = layerHoldingResults(candidates, OsmDataLayer::getDataSet, OsmDataLayer::isDownloadable, results);
        if (layer == null) {
            if (plan.getSteps().size() > 1) {
                Logging.info("Postpass: no layer holds the downloaded objects; parent relations are not fetched");
            }
            return;
        }
        selectAndZoom(layer.getDataSet(), results, zoom);
        for (FetchPlan.Step step : plan.getSteps()) {
            switch (step.getKind()) {
            case PARENTS:
                MainApplication.worker.submit(new DownloadPrimitivesTask(layer, new ArrayList<>(step.getIds()), false));
                break;
            case RELATION_PARENTS:
                // DownloadReferrersTask marks each child in the layer, so only relations that are there.
                List<PrimitiveId> present = new ArrayList<>();
                for (OsmPrimitive p : present(layer.getDataSet(), step.getIds())) {
                    present.add(p.getPrimitiveId());
                }
                if (!present.isEmpty()) {
                    MainApplication.worker.submit(new DownloadReferrersTask(layer, present));
                }
                break;
            default:
                break;
            }
        }
    }

    /**
     * The layer that holds the results: the first candidate (the edit layer comes first) that
     * accepts downloads and contains at least one result object that is present and not deleted;
     * null when there is none.
     *
     * @param candidates layers in order of preference
     * @param dataOf a layer's dataset
     * @param downloadable whether a layer accepts downloads
     * @param results the query's objects
     * @param <L> the layer type
     * @return the layer, or null
     */
    static <L> L layerHoldingResults(List<L> candidates, Function<L, DataSet> dataOf, Predicate<L> downloadable,
            List<PrimitiveId> results) {
        for (L layer : candidates) {
            DataSet ds = dataOf.apply(layer);
            if (ds != null && downloadable.test(layer) && !present(ds, results).isEmpty()) {
                return layer;
            }
        }
        return null;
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

    /**
     * The objects among {@code ids} that exist in {@code ds}, are not deleted and are not incomplete.
     * A downloaded result is never incomplete, so an incomplete copy (say, an unloaded relation member
     * in some other layer) is not a sign that the results landed there.
     */
    static List<OsmPrimitive> present(DataSet ds, List<PrimitiveId> ids) {
        List<OsmPrimitive> found = new ArrayList<>();
        for (PrimitiveId id : ids) {
            OsmPrimitive p = ds.getPrimitiveById(id);
            if (p != null && !p.isDeleted() && !p.isIncomplete()) {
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
