// SPDX-License-Identifier: MIT
package org.openstreetmap.josm.plugins.postpass.query;

import static org.openstreetmap.josm.tools.I18n.tr;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.openstreetmap.josm.data.Bounds;

/**
 * Expands the bbox placeholders of Overpass Turbo and Ultra from the download area:
 * <ul>
 * <li>{@code {{bbox}}} (Turbo) becomes
 * {@code ST_SetSRID(ST_MakeBox2D(ST_MakePoint(W,S),ST_MakePoint(E,N)),4326)};</li>
 * <li>{@code {{wsen}}} (Ultra) becomes {@code W,S,E,N}, and any 1 to 4 letters from
 * {@code wsen} become those values in that order ({@code {{sw}}} is {@code S,W}).</li>
 * </ul>
 * Numbers are clamped to the valid range and written with 7 decimals in {@link Locale#ROOT},
 * as Turbo does, so a decimal comma can never reach the SQL.
 */
public final class BboxPlaceholders {
    private static final Pattern LETTERS = Pattern.compile("[wsen]{1,4}");

    private BboxPlaceholders() {
    }

    /**
     * The query with its placeholders replaced. A query without placeholders comes back
     * unchanged, whatever the bounds.
     *
     * @param sql the query, already normalised
     * @param bounds the download area, or null when none is selected
     * @return the query to send
     * @throws IllegalArgumentException with a message for the user: an unknown placeholder,
     *         no download area, or an area across the 180th meridian
     */
    public static String expand(String sql, Bounds bounds) {
        if (!QueryText.hasPlaceholder(sql)) {
            return sql;
        }
        for (String p : QueryText.placeholders(sql)) {
            if (!isKnown(p.substring(2, p.length() - 2))) {
                throw new IllegalArgumentException(tr("Unknown placeholder {0}", p));
            }
        }
        if (bounds == null) {
            throw new IllegalArgumentException(tr("Select a download area first."));
        }
        if (bounds.crosses180thMeridian()) {
            throw new IllegalArgumentException(
                    tr("The download area crosses the 180th meridian. Select an area that lies on one side of it."));
        }
        Matcher m = QueryText.PLACEHOLDER.matcher(sql);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            m.appendReplacement(sb, Matcher.quoteReplacement(value(m.group(1), bounds)));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static boolean isKnown(String name) {
        return "bbox".equals(name) || LETTERS.matcher(name).matches();
    }

    /**
     * The SQL for a box, exactly what {@code {{bbox}}} becomes for that area:
     * {@code ST_SetSRID(ST_MakeBox2D(ST_MakePoint(W,S),ST_MakePoint(E,N)),4326)}, numbers as in
     * {@link #coord}. The caller checks the antimeridian.
     */
    public static String box(Bounds b) {
        return "ST_SetSRID(ST_MakeBox2D(ST_MakePoint(" + west(b) + ',' + south(b) + "),ST_MakePoint("
                + east(b) + ',' + north(b) + ")),4326)";
    }

    private static String value(String name, Bounds b) {
        if ("bbox".equals(name)) {
            return box(b);
        }
        StringBuilder sb = new StringBuilder();
        for (char c : name.toCharArray()) {
            if (sb.length() > 0) {
                sb.append(',');
            }
            switch (c) {
            case 'w':
                sb.append(west(b));
                break;
            case 's':
                sb.append(south(b));
                break;
            case 'e':
                sb.append(east(b));
                break;
            default:
                sb.append(north(b));
            }
        }
        return sb.toString();
    }

    private static String west(Bounds b) {
        return coord(b.getMinLon(), 180);
    }

    private static String south(Bounds b) {
        return coord(b.getMinLat(), 90);
    }

    private static String east(Bounds b) {
        return coord(b.getMaxLon(), 180);
    }

    private static String north(Bounds b) {
        return coord(b.getMaxLat(), 90);
    }

    /** Clamped to [-limit, limit] and rounded to OSM's 7 decimals, always with a decimal point. */
    static String coord(double value, double limit) {
        return String.format(Locale.ROOT, "%.7f", Math.max(-limit, Math.min(limit, value)));
    }
}
