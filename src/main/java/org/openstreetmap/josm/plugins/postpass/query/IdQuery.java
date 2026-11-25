// SPDX-License-Identifier: MIT
package org.openstreetmap.josm.plugins.postpass.query;

import org.openstreetmap.josm.plugins.postpass.gui.PostpassPreferences;

/**
 * The query actually sent: the user's SQL wrapped so that only distinct
 * {@code (osm_type, osm_id)} pairs come back, at most one more than the refetch limit
 * (so "more than the limit" can be told apart from "exactly the limit").
 */
public final class IdQuery {
    private IdQuery() {
    }

    /**
     * The id query around {@code sql}. The newline before {@code )} keeps a trailing
     * {@code -- comment} in the user's SQL from swallowing the rest of the wrapper.
     */
    public static String wrap(String sql, int max) {
        return "SELECT DISTINCT osm_type, osm_id FROM (\n" + sql + "\n) AS postpass_ids LIMIT " + ((long) max + 1);
    }

    /** {@link PostpassPreferences#PREF_MAX}, at least 1. */
    public static int maxFromPreferences() {
        return PostpassPreferences.max();
    }
}
