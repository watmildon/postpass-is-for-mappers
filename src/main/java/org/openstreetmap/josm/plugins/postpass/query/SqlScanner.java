// SPDX-License-Identifier: MIT
package org.openstreetmap.josm.plugins.postpass.query;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Splits PostgreSQL text into code, quoted text and comments, just enough to tell where the
 * real end of a query is. Understands {@code '...'} with {@code ''} escapes, {@code E'...'}
 * with backslash escapes, {@code "..."} identifiers, {@code $tag$...$tag$} dollar quoting,
 * {@code --} line comments and nested {@code /* ... * /} block comments. An unterminated quote
 * or comment runs to the end of the text. Character positions are those of the input; nothing
 * is rewritten.
 */
final class SqlScanner {

    /** What a run of characters is. */
    enum Kind {
        /** Plain SQL: keywords, names, operators, numbers, whitespace, semicolons. */
        CODE,
        /** A string literal, quoted identifier or dollar-quoted string, quotes included. */
        QUOTED,
        /** A {@code --} comment (without its line break). */
        LINE_COMMENT,
        /** A {@code /* ... * /} comment, delimiters included. */
        BLOCK_COMMENT
    }

    /** One run of characters, {@code [start, end)}. */
    static final class Segment {
        final Kind kind;
        final int start;
        final int end;

        Segment(Kind kind, int start, int end) {
            this.kind = kind;
            this.start = start;
            this.end = end;
        }

        @Override
        public String toString() {
            return kind + "[" + start + "," + end + ")";
        }
    }

    private SqlScanner() {
    }

    /** The segments of {@code sql}, in order and covering every character. */
    static List<Segment> scan(String sql) {
        if (sql == null || sql.isEmpty()) {
            return Collections.emptyList();
        }
        List<Segment> out = new ArrayList<>();
        int n = sql.length();
        int codeStart = 0;
        int i = 0;
        while (i < n) {
            char c = sql.charAt(i);
            int end = -1;
            Kind kind = null;
            if (c == '-' && i + 1 < n && sql.charAt(i + 1) == '-') {
                kind = Kind.LINE_COMMENT;
                end = i + 2;
                while (end < n && sql.charAt(end) != '\n' && sql.charAt(end) != '\r') {
                    end++;
                }
            } else if (c == '/' && i + 1 < n && sql.charAt(i + 1) == '*') {
                kind = Kind.BLOCK_COMMENT;
                end = blockCommentEnd(sql, i);
            } else if (c == '\'') {
                kind = Kind.QUOTED;
                boolean escapes = i > 0 && (sql.charAt(i - 1) == 'E' || sql.charAt(i - 1) == 'e')
                        && (i < 2 || !isIdentifierChar(sql.charAt(i - 2)));
                end = quoteEnd(sql, i, '\'', escapes);
            } else if (c == '"') {
                kind = Kind.QUOTED;
                end = quoteEnd(sql, i, '"', false);
            } else if (c == '$' && (i == 0 || !isIdentifierChar(sql.charAt(i - 1)))) {
                String tag = dollarTag(sql, i);
                if (tag != null) {
                    kind = Kind.QUOTED;
                    int close = sql.indexOf(tag, i + tag.length());
                    end = close < 0 ? n : close + tag.length();
                }
            }
            if (kind == null) {
                i++;
                continue;
            }
            // An E'...' prefix belongs to the literal.
            int start = kind == Kind.QUOTED && c == '\'' && i > codeStart && (sql.charAt(i - 1) == 'E' || sql.charAt(i - 1) == 'e')
                    && (i < 2 || !isIdentifierChar(sql.charAt(i - 2))) ? i - 1 : i;
            if (start > codeStart) {
                out.add(new Segment(Kind.CODE, codeStart, start));
            }
            out.add(new Segment(kind, start, end));
            codeStart = end;
            i = end;
        }
        if (codeStart < n) {
            out.add(new Segment(Kind.CODE, codeStart, n));
        }
        return out;
    }

    /** Index after the closing quote, honouring doubled quotes and, if asked, backslash escapes. */
    private static int quoteEnd(String sql, int open, char quote, boolean backslashEscapes) {
        int n = sql.length();
        int i = open + 1;
        while (i < n) {
            char c = sql.charAt(i);
            if (backslashEscapes && c == '\\') {
                i += 2;
            } else if (c == quote) {
                if (i + 1 < n && sql.charAt(i + 1) == quote) {
                    i += 2;
                } else {
                    return i + 1;
                }
            } else {
                i++;
            }
        }
        return n;
    }

    /** Index after the {@code * /} that closes the comment opened at {@code open}, counting nesting. */
    private static int blockCommentEnd(String sql, int open) {
        int n = sql.length();
        int depth = 0;
        int i = open;
        while (i < n) {
            if (sql.startsWith("/*", i)) {
                depth++;
                i += 2;
            } else if (sql.startsWith("*/", i)) {
                depth--;
                i += 2;
                if (depth == 0) {
                    return i;
                }
            } else {
                i++;
            }
        }
        return n;
    }

    /** The {@code $tag$} starting at {@code i}, or null when there is none (a {@code $1} parameter, say). */
    private static String dollarTag(String sql, int i) {
        int n = sql.length();
        int j = i + 1;
        if (j < n && (Character.isLetter(sql.charAt(j)) || sql.charAt(j) == '_')) {
            j++;
            while (j < n && (Character.isLetterOrDigit(sql.charAt(j)) || sql.charAt(j) == '_')) {
                j++;
            }
        }
        return j < n && sql.charAt(j) == '$' ? sql.substring(i, j + 1) : null;
    }

    private static boolean isIdentifierChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '$';
    }

    /**
     * True for characters that do not count as a code token: whitespace, statement separators,
     * and the invisible characters copy-paste brings along ({@link #isInvisible}).
     */
    static boolean isFiller(char c) {
        return c == ';' || Character.isWhitespace(c) || Character.isSpaceChar(c) || isInvisible(c);
    }

    /** No-break space, byte-order mark and zero-width space: pasted in, never meant as SQL. */
    static boolean isInvisible(char c) {
        return c == 0x00A0 || c == 0xFEFF || c == 0x200B;
    }

    /**
     * Index just after the last code token (a quoted run or a code character other than
     * whitespace and {@code ;}), or 0 when there is none.
     */
    static int lastCodeEnd(String sql, List<Segment> segments) {
        for (int s = segments.size() - 1; s >= 0; s--) {
            Segment seg = segments.get(s);
            if (seg.kind == Kind.QUOTED) {
                return seg.end;
            }
            if (seg.kind == Kind.CODE) {
                for (int i = seg.end - 1; i >= seg.start; i--) {
                    if (!isFiller(sql.charAt(i))) {
                        return i + 1;
                    }
                }
            }
        }
        return 0;
    }
}
