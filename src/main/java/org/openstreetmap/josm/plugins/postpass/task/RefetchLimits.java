// SPDX-License-Identifier: MIT
package org.openstreetmap.josm.plugins.postpass.task;

import org.openstreetmap.josm.plugins.postpass.gui.PostpassPreferences;

/**
 * What to do with the ids Postpass found (PLAN.md D11), as a pure function of the counts and
 * the two limits: fetch them, ask first, refuse, or report that there are none.
 */
public final class RefetchLimits {

    /** The outcome for one answer. */
    public enum Decision {
        /** No usable ids: tell the user, fetch nothing. */
        EMPTY,
        /** Fetch without asking. */
        PROCEED,
        /** More than the confirmation threshold: ask first. */
        CONFIRM,
        /** More than the maximum: refuse. */
        REFUSE
    }

    private RefetchLimits() {
    }

    /**
     * @param ids distinct usable ids in the answer
     * @param rows rows in the answer; the id query asks for at most {@code max + 1}, so
     *        {@code rows > max} means Postpass found more than the maximum
     * @param confirmAbove ask above this many ids
     * @param max refuse above this many rows or ids
     * @return the decision
     */
    public static Decision decide(int ids, int rows, int confirmAbove, int max) {
        if (rows > max || ids > max) {
            return Decision.REFUSE;
        }
        if (ids <= 0) {
            return Decision.EMPTY;
        }
        return ids > confirmAbove ? Decision.CONFIRM : Decision.PROCEED;
    }

    /** {@link #decide(int, int, int, int)} with the limits from the preferences. */
    public static Decision decide(int ids, int rows) {
        return decide(ids, rows, PostpassPreferences.confirmAbove(), PostpassPreferences.max());
    }
}
