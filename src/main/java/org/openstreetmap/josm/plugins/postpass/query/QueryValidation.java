// SPDX-License-Identifier: MIT
package org.openstreetmap.josm.plugins.postpass.query;

import static org.openstreetmap.josm.tools.I18n.tr;

import org.openstreetmap.josm.data.Bounds;

/**
 * The checks run before anything is sent, in the order of PLAN.md section 3.2: strip the
 * pasted header, strip trailing {@code ;}, expand placeholders, and reject an empty query,
 * a placeholder without a download area, an area across the 180th meridian, or an unknown
 * placeholder. Pure functions, so the Download dialog's {@code checkDownload} and the tests
 * share them.
 */
public final class QueryValidation {

    private QueryValidation() {
    }

    /**
     * The SQL to send, before the id wrapper.
     *
     * @param rawSql the query as typed or pasted
     * @param bounds the download area, or null when none is selected
     * @return the cleaned-up query with placeholders expanded
     * @throws IllegalArgumentException with a message for the user when the query cannot be sent
     */
    public static String prepare(String rawSql, Bounds bounds) {
        if (QueryText.isEmpty(rawSql)) {
            throw new IllegalArgumentException(tr("The query is empty."));
        }
        return BboxPlaceholders.expand(QueryText.normalise(rawSql), bounds);
    }

    /** Why the query cannot be sent, for the user, or null when it can. */
    public static String problem(String rawSql, Bounds bounds) {
        try {
            prepare(rawSql, bounds);
            return null;
        } catch (IllegalArgumentException e) {
            return e.getMessage();
        }
    }
}
