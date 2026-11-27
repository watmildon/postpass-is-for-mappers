// SPDX-License-Identifier: MIT
package org.openstreetmap.josm.plugins.postpass.query;

import static org.openstreetmap.josm.tools.I18n.tr;

import java.util.List;
import java.util.function.Function;

import org.openstreetmap.josm.data.Bounds;
import org.openstreetmap.josm.plugins.postpass.overpass.OverpassQl;
import org.openstreetmap.josm.plugins.postpass.overpass.OverpassQlException;

/**
 * The checks run before anything is sent, in the order of PLAN.md section 3.2: strip the
 * pasted header, strip trailing {@code ;}, expand placeholders, and reject an empty query,
 * a placeholder without a download area, an area across the 180th meridian, or an unknown
 * placeholder. A query in Overpass QL ({@link QueryLanguage}) is first translated to SQL
 * (PLAN.md D17); translation errors are reported here like the other problems. Pure functions,
 * so the Download dialog's {@code checkDownload} and the tests share them.
 *
 * <p>Areas ({@code {{geocodeArea:...}}}, PLAN.md D18) are looked up over the network, so never
 * here: {@link #problem} checks a query with its areas not looked up, {@link #areaNames} says
 * which ones the download has to look up (on the worker thread), and
 * {@link #prepare(String, Bounds, Function)} takes the results.
 */
public final class QueryValidation {

    private QueryValidation() {
    }

    /**
     * The SQL to send, before the id wrapper, for a query without {@code {{geocodeArea:...}}}.
     *
     * @param rawSql the query as typed or pasted (SQL or Overpass QL)
     * @param bounds the download area, or null when none is selected
     * @return the cleaned-up (or translated) query with placeholders expanded
     * @throws IllegalArgumentException with a message for the user when the query cannot be sent,
     *         also when it uses areas (they must be looked up first)
     */
    public static String prepare(String rawSql, Bounds bounds) {
        return prepare(rawSql, bounds, null);
    }

    /**
     * The SQL to send, before the id wrapper.
     *
     * @param rawSql the query as typed or pasted (SQL or Overpass QL)
     * @param bounds the download area, or null when none is selected
     * @param areas the looked-up area of every name in {@link #areaNames}, or null when there are none
     * @return the cleaned-up (or translated) query with placeholders expanded
     * @throws IllegalArgumentException with a message for the user when the query cannot be sent
     */
    public static String prepare(String rawSql, Bounds bounds, Function<String, OverpassQl.Area> areas) {
        if (QueryLanguage.detect(rawSql) == QueryLanguage.OVERPASS_QL) {
            OverpassQl.Translation t = areas == null ? translate(rawSql) : translate(rawSql, areas);
            if (!t.complete()) {
                throw new IllegalArgumentException(tr("The areas of this query have not been looked up."));
            }
            return BboxPlaceholders.expand(t.sql(), bounds);
        }
        return BboxPlaceholders.expand(sqlWithPlaceholders(rawSql), bounds);
    }

    /**
     * The SQL before placeholders are expanded: the cleaned-up SQL, or the translation of an
     * Overpass QL query with {@code ?} for areas that have not been looked up. This is what
     * "Show SQL" shows.
     *
     * @throws IllegalArgumentException with a message for the user when the query cannot be sent
     */
    public static String sqlWithPlaceholders(String rawSql) {
        return sqlWithPlaceholders(rawSql, name -> null);
    }

    /**
     * Like {@link #sqlWithPlaceholders(String)}, with the areas {@code areas} knows filled in.
     *
     * @param areas the looked-up area for a name, or null when it is not known
     */
    public static String sqlWithPlaceholders(String rawSql, Function<String, OverpassQl.Area> areas) {
        if (QueryLanguage.detect(rawSql) == QueryLanguage.OVERPASS_QL) {
            // the Overpass QL tokenizer reports an empty query itself
            return (areas == null ? translate(rawSql) : translate(rawSql, areas)).sql();
        }
        if (QueryText.isEmpty(rawSql) || QueryLanguage.isBlank(rawSql)) {
            throw new IllegalArgumentException(tr("The query is empty."));
        }
        return QueryText.normalise(rawSql);
    }

    /**
     * The search texts of the {@code {{geocodeArea:...}}} areas the query uses, in order, each
     * once; empty for SQL and for Overpass QL without areas.
     *
     * @throws IllegalArgumentException with a message for the user when the query cannot be sent
     */
    public static List<String> areaNames(String rawSql) {
        if (QueryLanguage.detect(rawSql) != QueryLanguage.OVERPASS_QL) {
            return List.of();
        }
        return translate(rawSql).areas();
    }

    /** The last Overpass QL translation, so that checking, labelling and sending one query translate it once. */
    private record Cached(String text, OverpassQl.Translation translation, IllegalArgumentException error) {
    }

    private static volatile Cached last;

    /**
     * The translation of an Overpass QL query, areas not looked up. The header is blanked out
     * rather than cut off, so that line and column in an error are those in the editor.
     */
    private static OverpassQl.Translation translate(String rawSql) {
        String text = QueryText.blankHeader(rawSql);
        Cached c = last;
        if (c == null || !c.text().equals(text)) {
            try {
                c = new Cached(text, OverpassQl.translate(text), null);
            } catch (IllegalArgumentException e) {
                c = new Cached(text, null, e);
            }
            last = c;
        }
        IllegalArgumentException e = c.error();
        if (e instanceof OverpassQlException o) {
            throw new OverpassQlException(o.getLine(), o.getColumn(), o.getReason());
        }
        if (e != null) {
            throw new IllegalArgumentException(e.getMessage(), e);
        }
        return c.translation();
    }

    /** The translation with the areas filled in; checked through the cached one first, so errors are the same. */
    private static OverpassQl.Translation translate(String rawSql, Function<String, OverpassQl.Area> areas) {
        OverpassQl.Translation plain = translate(rawSql);
        return plain.areas().isEmpty() ? plain : OverpassQl.translate(QueryText.blankHeader(rawSql), areas);
    }

    /**
     * Why the query cannot be sent, for the user, or null when it can. Never looks up areas: a
     * query with {@code {{geocodeArea:...}}} is checked with its areas left open.
     */
    public static String problem(String rawSql, Bounds bounds) {
        try {
            if (QueryLanguage.detect(rawSql) == QueryLanguage.OVERPASS_QL) {
                BboxPlaceholders.expand(translate(rawSql).sql(), bounds);
            } else {
                prepare(rawSql, bounds);
            }
            return null;
        } catch (IllegalArgumentException e) {
            return e.getMessage();
        }
    }

    /** The layer label: {@link QueryText#label} of the SQL, or of the translation for Overpass QL. */
    public static String label(String rawSql) {
        if (QueryLanguage.detect(rawSql) == QueryLanguage.OVERPASS_QL) {
            try {
                return QueryText.label(translate(rawSql).sql());
            } catch (IllegalArgumentException e) {
                return QueryText.label(rawSql);
            }
        }
        return QueryText.label(rawSql);
    }
}
