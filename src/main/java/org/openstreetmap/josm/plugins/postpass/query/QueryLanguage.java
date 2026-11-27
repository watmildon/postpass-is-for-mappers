// SPDX-License-Identifier: MIT
package org.openstreetmap.josm.plugins.postpass.query;

import java.util.Locale;
import java.util.Set;

/**
 * Which language a query is written in. The rule, applied after a pasted Turbo
 * {@code {{data:sql,...}}} line or Ultra front matter has been stripped:
 * <ol>
 * <li>skip whitespace (including no-break spaces, byte-order marks and zero-width spaces),
 * comments of either language ({@code -- ...}, {@code // ...} and {@code /* ... *}{@code /}) and
 * any number of opening parentheses;</li>
 * <li>if the next word is {@code SELECT}, {@code WITH}, {@code VALUES} or {@code TABLE} (any
 * case), the query is {@link #SQL}. This is tried twice: with {@code /* *}{@code /} comments
 * nesting as in PostgreSQL ({@code /* a /* b *}{@code / c *}{@code / SELECT ...} is SQL), and
 * closing at the first {@code *}{@code /} as in Overpass QL;</li>
 * <li>a query with nothing left after the comments (read the Overpass QL way) counts as SQL, whose
 * checks report it as empty;</li>
 * <li>anything else is {@link #OVERPASS_QL}, and errors are reported in Overpass QL terms.</li>
 * </ol>
 * Overpass QL never starts with one of those words (its statements are {@code node},
 * {@code way}, {@code (}, {@code [out:...]} and so on, all case-sensitive), so the rule cannot
 * take a valid query of one language for the other, except for a contrived text that is valid in
 * both because the two languages end a nested comment at different places; such a text is SQL. A
 * pasted {@code {{data:sql}}} header is stripped before the rule runs.
 */
public enum QueryLanguage {
    /** PostgreSQL, sent as written. */
    SQL,
    /** The Overpass QL subset, translated to SQL. */
    OVERPASS_QL;

    private static final Set<String> SQL_STARTS = Set.of("select", "with", "values", "table");

    /** The language of {@code query} (header not yet stripped). */
    public static QueryLanguage detect(String query) {
        String s = QueryText.stripHeader(query);
        if (sqlWordAt(s, skip(s, true, true))) {
            return SQL;
        }
        int flat = skip(s, true, false);
        return flat >= s.length() || sqlWordAt(s, flat) ? SQL : OVERPASS_QL;
    }

    /**
     * True when nothing but whitespace and comments is left after the header, with SQL's nested
     * {@code /* *}{@code /} comments ({@code //} lines count as comments too). For SQL text; an
     * Overpass QL query is checked by its own tokenizer.
     */
    public static boolean isBlank(String query) {
        String s = QueryText.stripHeader(query);
        return skip(s, false, true) >= s.length();
    }

    private static boolean sqlWordAt(String s, int i) {
        if (i >= s.length()) {
            return false;
        }
        int end = i;
        while (end < s.length() && (Character.isLetter(s.charAt(end)) || s.charAt(end) == '_')) {
            end++;
        }
        String word = s.substring(i, end).toLowerCase(Locale.ROOT);
        boolean wordEnds = end >= s.length() || !Character.isLetterOrDigit(s.charAt(end)) && s.charAt(end) != '_';
        return wordEnds && SQL_STARTS.contains(word);
    }

    /**
     * Index of the first character after whitespace and comments (and, if asked, opening
     * parentheses); block comments nest when {@code nested} is true.
     */
    private static int skip(String s, boolean parens, boolean nested) {
        int i = 0;
        while (i < s.length()) {
            char c = s.charAt(i);
            if (Character.isWhitespace(c) || SqlScanner.isInvisible(c)) {
                i++;
            } else if (c == '-' && i + 1 < s.length() && s.charAt(i + 1) == '-'
                    || c == '/' && i + 1 < s.length() && s.charAt(i + 1) == '/') {
                while (i < s.length() && s.charAt(i) != '\n' && s.charAt(i) != '\r') {
                    i++;
                }
            } else if (c == '/' && i + 1 < s.length() && s.charAt(i + 1) == '*') {
                i = nested ? nestedCommentEnd(s, i) : flatCommentEnd(s, i);
            } else if (parens && c == '(') {
                i++;
            } else {
                return i;
            }
        }
        return i;
    }

    private static int flatCommentEnd(String s, int open) {
        int close = s.indexOf("*/", open + 2);
        return close < 0 ? s.length() : close + 2;
    }

    private static int nestedCommentEnd(String s, int open) {
        int depth = 0;
        int i = open;
        while (i < s.length()) {
            if (s.startsWith("/*", i)) {
                depth++;
                i += 2;
            } else if (s.startsWith("*/", i)) {
                i += 2;
                if (--depth == 0) {
                    return i;
                }
            } else {
                i++;
            }
        }
        return s.length();
    }
}
