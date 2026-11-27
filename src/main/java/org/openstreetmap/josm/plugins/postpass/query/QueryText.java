// SPDX-License-Identifier: MIT
package org.openstreetmap.josm.plugins.postpass.query;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Clean-up of the query text as typed or pasted, before placeholders are expanded.
 *
 * Queries copied from Overpass Turbo start with a {@code {{data:sql,server=...}}} line, and
 * queries from Ultra with {@code ---}-delimited YAML front matter; both are stripped. A trailing
 * {@code ;} is stripped too: Postpass wraps the SQL in a subquery, where it is a syntax error.
 * Apart from that and trimming the ends, the query reaches the server exactly as written, with
 * one deliberate exception: no-break spaces (U+00A0), byte-order marks (U+FEFF) and zero-width
 * spaces (U+200B) in code position, which copy-paste from web pages brings along and PostgreSQL
 * rejects, become plain spaces. Inside literals, quoted identifiers and comments they are kept.
 *
 * SQL text never goes through {@code tr()} or {@code MessageFormat}: braces and apostrophes
 * would be mangled.
 */
public final class QueryText {
    /** The query shown in an empty editor: small, and showing the shape the plugin needs. */
    public static final String DEFAULT_QUERY = "-- Objects with a fixme tag in the selected area\n"
            + "SELECT osm_type, osm_id\n"
            + "FROM postpass_pointlinepolygon\n"
            + "WHERE tags ? 'fixme'\n"
            + "  AND geom && {{bbox}}";

    /**
     * The query the editor starts with: the same request as {@link #DEFAULT_QUERY}, in Overpass QL,
     * in the form JOSM's Overpass wizard writes. {@link #DEFAULT_QUERY} stays as the SQL example.
     */
    public static final String DEFAULT_OVERPASS_QUERY = "// Objects with a fixme tag in the selected area\n"
            + "[out:xml][timeout:90][bbox:{{bbox}}];\n"
            + "nwr[\"fixme\"];\n"
            + "(._;>;);\n"
            + "out meta;";

    /** Longest label taken from the SQL itself, when the query has no comment line. */
    static final int LABEL_LENGTH = 40;
    /** Longest label taken from a comment line. */
    static final int COMMENT_LABEL_LENGTH = 80;

    /**
     * Any {@code {{...}}} on one line; group 1 is the name. Line breaks are excluded, so an
     * "Unknown placeholder" message never spans lines (Swing renders a line starting with
     * {@code <html>} as HTML).
     */
    static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{([^{}\\n\\r\\u000B\\f\\u0085\\u2028\\u2029]*)\\}\\}");

    /** Overpass Turbo's first line, {@code {{data:sql}}} or {@code {{data:sql,server=...,geojson=false}}}. */
    private static final Pattern TURBO_HEADER = Pattern.compile("\\A\\s*\\{\\{data:sql(,[^\\r\\n]*?)?\\}\\}[ \\t]*(\\R|\\z)");
    /** The opening line of Ultra's YAML front matter. */
    private static final Pattern FRONT_MATTER_OPEN = Pattern.compile("\\A\\s*---[ \\t]*\\R");
    private static final Pattern FRONT_MATTER_CLOSE = Pattern.compile("---[ \\t]*");
    /** What a front-matter line may be: blank, a {@code #} comment, a YAML {@code key:} line or a {@code - } list item. */
    private static final Pattern YAML_LINE = Pattern.compile("\\s*(#.*|-\\s.*|[A-Za-z0-9_.-]+\\s*:.*)?");
    private static final Pattern LINE_BREAK = Pattern.compile("\\R");
    private static final Pattern TURBO_SERVER = Pattern.compile("(^|,)\\s*server\\s*=");
    private static final Pattern YAML_SERVER = Pattern.compile("(?m)^\\s*server\\s*:");

    private QueryText() {
    }

    /** The query without a Turbo {@code {{data:sql,...}}} line or Ultra front matter. */
    public static String stripHeader(String sql) {
        if (sql == null) {
            return "";
        }
        int end = headerEnd(sql);
        return end < 0 ? sql : sql.substring(end);
    }

    /**
     * The query with a Turbo or Ultra header replaced by spaces, its line breaks kept: what
     * follows the header stays at the line and column the user sees in the editor, so error
     * positions (Overpass QL) are right.
     */
    public static String blankHeader(String sql) {
        if (sql == null) {
            return "";
        }
        int end = headerEnd(sql);
        if (end < 0) {
            return sql;
        }
        StringBuilder sb = new StringBuilder(sql.length());
        for (int i = 0; i < end; i++) {
            char c = sql.charAt(i);
            sb.append(c == '\n' || c == '\r' ? c : ' ');
        }
        return sb.append(sql, end, sql.length()).toString();
    }

    /**
     * True when a pasted Turbo or Ultra header names a server. The plugin ignores it (it never
     * switches servers silently); the caller logs that once per download attempt.
     */
    public static boolean namesServer(String sql) {
        if (sql == null) {
            return false;
        }
        Matcher m = TURBO_HEADER.matcher(sql);
        if (m.find()) {
            return m.group(1) != null && TURBO_SERVER.matcher(m.group(1)).find();
        }
        int end = frontMatterEnd(sql);
        return end >= 0 && YAML_SERVER.matcher(sql.substring(0, end)).find();
    }

    /** Where the header ends, or -1 when there is none. */
    private static int headerEnd(String sql) {
        Matcher m = TURBO_HEADER.matcher(sql);
        if (m.find()) {
            return m.end();
        }
        return frontMatterEnd(sql);
    }

    /**
     * Where Ultra front matter ends, or -1. Only a leading {@code ---} block whose every line is
     * blank, a {@code #} comment or a YAML {@code key:} line counts: {@code ---} is also an SQL
     * comment, and a query between two such lines must not be swallowed.
     */
    private static int frontMatterEnd(String sql) {
        Matcher open = FRONT_MATTER_OPEN.matcher(sql);
        if (!open.find()) {
            return -1;
        }
        int pos = open.end();
        Matcher br = LINE_BREAK.matcher(sql);
        while (pos <= sql.length()) {
            boolean found = br.find(pos);
            int lineEnd = found ? br.start() : sql.length();
            String line = sql.substring(pos, lineEnd);
            if (FRONT_MATTER_CLOSE.matcher(line).matches()) {
                return found ? br.end() : sql.length();
            }
            if (!YAML_LINE.matcher(line).matches() || !found) {
                return -1;
            }
            pos = br.end();
        }
        return -1;
    }

    /**
     * The query trimmed, without trailing {@code ;}. Semicolons count as trailing when only
     * whitespace, semicolons and comments follow them; ones inside comments and quoted text are
     * left alone, and so is every other character.
     */
    public static String stripTrailingSemicolons(String sql) {
        if (sql == null) {
            return "";
        }
        List<SqlScanner.Segment> segments = SqlScanner.scan(sql);
        int lastCode = SqlScanner.lastCodeEnd(sql, segments);
        StringBuilder sb = new StringBuilder(sql.length());
        sb.append(sql, 0, lastCode);
        for (SqlScanner.Segment seg : segments) {
            if (seg.end <= lastCode) {
                continue;
            }
            int from = Math.max(seg.start, lastCode);
            if (seg.kind == SqlScanner.Kind.CODE) {
                for (int i = from; i < seg.end; i++) {
                    char c = sql.charAt(i);
                    if (c != ';') {
                        sb.append(c);
                    }
                }
            } else {
                sb.append(sql, from, seg.end);
            }
        }
        return sb.toString().strip();
    }

    /**
     * Header stripped, invisible characters in code position made spaces, trimmed, trailing
     * {@code ;} removed: the text placeholders are expanded in.
     */
    public static String normalise(String sql) {
        return stripTrailingSemicolons(replaceInvisible(stripHeader(sql)));
    }

    /**
     * The query with U+00A0, U+FEFF and U+200B replaced by a plain space where they are in code
     * position; inside literals, quoted identifiers and comments they are left alone.
     */
    static String replaceInvisible(String sql) {
        if (sql == null) {
            return "";
        }
        StringBuilder sb = null;
        for (SqlScanner.Segment seg : SqlScanner.scan(sql)) {
            if (seg.kind != SqlScanner.Kind.CODE) {
                continue;
            }
            for (int i = seg.start; i < seg.end; i++) {
                if (SqlScanner.isInvisible(sql.charAt(i))) {
                    if (sb == null) {
                        sb = new StringBuilder(sql);
                    }
                    sb.setCharAt(i, ' ');
                }
            }
        }
        return sb == null ? sql : sb.toString();
    }

    /** True when the query has no code token: only whitespace, semicolons and comments. */
    public static boolean isEmpty(String sql) {
        String s = stripHeader(sql);
        return SqlScanner.lastCodeEnd(s, SqlScanner.scan(s)) == 0;
    }

    /**
     * A short name for the query, for the layer: the first {@code --} comment on a line of its
     * own (at most {@value #COMMENT_LABEL_LENGTH} characters), or else the SQL with whitespace
     * collapsed (at most {@value #LABEL_LENGTH} characters).
     */
    public static String label(String sql) {
        String s = normalise(sql);
        for (SqlScanner.Segment seg : SqlScanner.scan(s)) {
            if (seg.kind == SqlScanner.Kind.LINE_COMMENT && aloneOnLine(s, seg.start)) {
                String text = s.substring(seg.start, seg.end).replaceFirst("^-+", "").strip();
                if (!text.isEmpty()) {
                    return cut(text, COMMENT_LABEL_LENGTH);
                }
            }
        }
        return cut(s.replaceAll("\\s+", " ").strip(), LABEL_LENGTH);
    }

    private static boolean aloneOnLine(String s, int start) {
        for (int i = start - 1; i >= 0; i--) {
            char c = s.charAt(i);
            if (c == '\n' || c == '\r') {
                return true;
            }
            if (!Character.isWhitespace(c)) {
                return false;
            }
        }
        return true;
    }

    /** At most {@code max} characters, never ending in half a surrogate pair. */
    private static String cut(String text, int max) {
        if (text.length() <= max) {
            return text;
        }
        int end = Character.isHighSurrogate(text.charAt(max - 1)) ? max - 1 : max;
        return text.substring(0, end).strip();
    }

    /** True when the query uses any {@code {{...}}} placeholder. */
    public static boolean hasPlaceholder(String sql) {
        return sql != null && PLACEHOLDER.matcher(sql).find();
    }

    /** Every placeholder in the query, as written ({@code {{bbox}}}), in order. */
    public static List<String> placeholders(String sql) {
        List<String> found = new ArrayList<>();
        if (sql != null) {
            Matcher m = PLACEHOLDER.matcher(sql);
            while (m.find()) {
                found.add(m.group());
            }
        }
        return found;
    }
}
