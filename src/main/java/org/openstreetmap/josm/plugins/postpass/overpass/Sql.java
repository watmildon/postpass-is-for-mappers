// SPDX-License-Identifier: MIT
package org.openstreetmap.josm.plugins.postpass.overpass;

/**
 * SQL literals for text from the user's query. Every key, value and regex reaches the SQL only
 * through {@link #literal}: a standard string literal with {@code '} doubled. Backslashes stay
 * as they are, because PostgreSQL's {@code standard_conforming_strings} is on (verified on the
 * public Postpass, PostgreSQL 16, 2026-11-26); {@code E'...'} is never used.
 *
 * Text containing {@code {{} or {@code }}} is split into concatenated pieces
 * ({@code 'a{' || '{b'}), so that a placeholder written inside an Overpass string stays text
 * and is never expanded or reported as an unknown placeholder later.
 */
final class Sql {
    private Sql() {
    }

    /** {@code s} as an SQL text literal (parenthesised concatenation when it holds braces). */
    static String literal(String s) {
        if (!s.contains("{{") && !s.contains("}}")) {
            return quote(s);
        }
        StringBuilder sb = new StringBuilder("(");
        int start = 0;
        for (int i = 0; i + 1 < s.length(); i++) {
            char c = s.charAt(i);
            if ((c == '{' || c == '}') && s.charAt(i + 1) == c) {
                sb.append(quote(s.substring(start, i + 1))).append(" || ");
                start = i + 1;
            }
        }
        sb.append(quote(s.substring(start))).append(')');
        return sb.toString();
    }

    private static String quote(String s) {
        return "'" + s.replace("'", "''") + "'";
    }

    /** {@code {"key":"value"}} as a jsonb literal, for {@code @>}. */
    static String jsonObject(String key, String value) {
        return literal("{" + json(key) + ":" + json(value) + "}") + "::jsonb";
    }

    /** A JSON string: quotes, backslashes and control characters escaped. */
    static String json(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 2).append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
            case '"':
                sb.append("\\\"");
                break;
            case '\\':
                sb.append("\\\\");
                break;
            default:
                if (c < 0x20 || c == 0x7f || c == '\u2028' || c == '\u2029') {
                    sb.append(String.format(java.util.Locale.ROOT, "\\u%04x", (int) c));
                } else {
                    sb.append(c);
                }
            }
        }
        return sb.append('"').toString();
    }
}
