// SPDX-License-Identifier: MIT
package org.openstreetmap.josm.plugins.postpass.query;

import java.util.function.Function;

import org.openstreetmap.josm.data.Bounds;
import org.openstreetmap.josm.plugins.postpass.overpass.OverpassQl;

/**
 * One download request from the Postpass tab: the query as typed, the download area and the
 * dialog's choices. Immutable; the bounds are copied in and out.
 */
public final class PostpassQuery {
    private final String sql;
    private final Bounds bounds;
    private final boolean newLayer;
    private final boolean zoom;
    private final boolean referrers;
    private final boolean fullRelations;
    private final boolean parentRelations;
    private final Runnable onSuccess;

    /**
     * A request without the parent-relation lookup.
     *
     * @param sql the query as typed or pasted
     * @param bounds the download area, or null when none is selected
     * @param newLayer download into a new layer
     * @param zoom zoom to the downloaded objects
     * @param referrers also download the objects' referrers
     * @param fullRelations also download the members of relations
     * @param onSuccess run on the EDT after a successful query (saves the history item); may be null
     */
    public PostpassQuery(String sql, Bounds bounds, boolean newLayer, boolean zoom, boolean referrers,
            boolean fullRelations, Runnable onSuccess) {
        this(sql, bounds, newLayer, zoom, referrers, fullRelations, false, onSuccess);
    }

    /**
     * @param sql the query as typed or pasted
     * @param bounds the download area, or null when none is selected
     * @param newLayer download into a new layer
     * @param zoom zoom to the downloaded objects
     * @param referrers also download the objects' referrers
     * @param fullRelations also download the members of relations in the result
     * @param parentRelations also look up, through Postpass, the relations that contain the found
     *        objects, and download them (without their members)
     * @param onSuccess run on the EDT after a successful query (saves the history item); may be null
     */
    public PostpassQuery(String sql, Bounds bounds, boolean newLayer, boolean zoom, boolean referrers,
            boolean fullRelations, boolean parentRelations, Runnable onSuccess) {
        this.parentRelations = parentRelations;
        this.sql = sql == null ? "" : sql;
        this.bounds = copy(bounds);
        this.newLayer = newLayer;
        this.zoom = zoom;
        this.referrers = referrers;
        this.fullRelations = fullRelations;
        this.onSuccess = onSuccess;
    }

    /**
     * This query with the Download dialog's area and choices: the tab knows the query and its
     * own checkboxes, the dialog the rest.
     */
    public PostpassQuery withDownloadSettings(Bounds area, boolean asNewLayer, boolean zoomToData) {
        return new PostpassQuery(sql, area, asNewLayer, zoomToData, referrers, fullRelations, parentRelations, onSuccess);
    }

    private static Bounds copy(Bounds b) {
        return b == null ? null : new Bounds(b.getMinLat(), b.getMinLon(), b.getMaxLat(), b.getMaxLon(), false);
    }

    /** The query as typed. */
    public String getSql() {
        return sql;
    }

    /** A copy of the download area, or null. */
    public Bounds getBounds() {
        return copy(bounds);
    }

    public boolean isNewLayer() {
        return newLayer;
    }

    public boolean isZoom() {
        return zoom;
    }

    public boolean isReferrers() {
        return referrers;
    }

    public boolean isFullRelations() {
        return fullRelations;
    }

    /** True when the found objects' parent relations are to be looked up and downloaded. */
    public boolean isParentRelations() {
        return parentRelations;
    }

    /** Run after a successful query, or null. */
    public Runnable getOnSuccess() {
        return onSuccess;
    }

    /** The SQL to send before the id wrapper, for a query without areas; see {@link QueryValidation#prepare}. */
    public String preparedSql() {
        return QueryValidation.prepare(sql, bounds);
    }

    /**
     * The SQL to send before the id wrapper, with the looked-up areas of its
     * {@code {{geocodeArea:...}}}; see {@link QueryValidation#prepare(String, Bounds, Function)}.
     */
    public String preparedSql(Function<String, OverpassQl.Area> areas) {
        return QueryValidation.prepare(sql, bounds, areas);
    }

    /** Why this query cannot be sent, or null. */
    public String problem() {
        return QueryValidation.problem(sql, bounds);
    }

    /** The short name for the layer; see {@link QueryValidation#label}. */
    public String label() {
        return QueryValidation.label(sql);
    }
}
