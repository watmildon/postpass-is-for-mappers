// SPDX-License-Identifier: MIT
package org.openstreetmap.josm.plugins.postpass.query;

import org.openstreetmap.josm.data.Bounds;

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
    private final Runnable onSuccess;

    /**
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
        return new PostpassQuery(sql, area, asNewLayer, zoomToData, referrers, fullRelations, onSuccess);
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

    /** Run after a successful query, or null. */
    public Runnable getOnSuccess() {
        return onSuccess;
    }

    /** The SQL to send before the id wrapper; see {@link QueryValidation#prepare}. */
    public String preparedSql() {
        return QueryValidation.prepare(sql, bounds);
    }

    /** Why this query cannot be sent, or null. */
    public String problem() {
        return QueryValidation.problem(sql, bounds);
    }

    /** The short name for the layer; see {@link QueryText#label}. */
    public String label() {
        return QueryText.label(sql);
    }
}
