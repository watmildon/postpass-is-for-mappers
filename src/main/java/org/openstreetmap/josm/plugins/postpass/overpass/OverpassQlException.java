// SPDX-License-Identifier: MIT
package org.openstreetmap.josm.plugins.postpass.overpass;

import static org.openstreetmap.josm.tools.I18n.tr;

/**
 * An Overpass QL query the plugin cannot translate: a syntax error, or a feature outside the
 * supported subset. The message is for the user and names the position (line and column, both
 * starting at 1). An {@link IllegalArgumentException}, like every other "this query cannot be
 * sent" problem, so the Download dialog shows it the same way.
 */
public class OverpassQlException extends IllegalArgumentException {
    private static final long serialVersionUID = 1L;

    private final int line;
    private final int column;
    private final String reason;

    /**
     * @param line line of the offending text, from 1
     * @param column column of the offending text, from 1
     * @param reason what is wrong, for the user (already translated)
     */
    public OverpassQlException(int line, int column, String reason) {
        super(tr("Overpass QL, line {0}, column {1}: {2}", line, column, reason));
        this.line = line;
        this.column = column;
        this.reason = reason;
    }

    /** Line of the offending text, from 1. */
    public int getLine() {
        return line;
    }

    /** Column of the offending text, from 1. */
    public int getColumn() {
        return column;
    }

    /** The message without the position. */
    public String getReason() {
        return reason;
    }
}
