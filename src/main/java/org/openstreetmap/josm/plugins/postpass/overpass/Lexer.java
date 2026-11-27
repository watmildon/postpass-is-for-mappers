// SPDX-License-Identifier: MIT
package org.openstreetmap.josm.plugins.postpass.overpass;

import static org.openstreetmap.josm.tools.I18n.tr;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Splits Overpass QL into {@link Token}s. Hand-written, no dependencies.
 * <ul>
 * <li>Whitespace (including no-break spaces, byte-order marks and zero-width spaces, which
 * copy-paste brings along) and comments ({@code //} to the end of the line, {@code /* ... *}{@code /})
 * separate tokens.</li>
 * <li>Unquoted keys and values are runs of ASCII letters, digits and {@code _} (Overpass's
 * {@code get_text_token}); {@code -} followed by a digit starts a negative number.</li>
 * <li>Strings are single- or double-quoted. Overpass resolves backslash escapes in them
 * <b>twice</b> (measured on Overpass API 0.7.62: {@code "\\n"}, {@code "\\."} and
 * {@code "[\\]"} reach the comparison as a newline, {@code .} and {@code []}), so
 * {@link #unescape} is applied twice: {@code \n} and {@code \t} become a newline and a tab,
 * {@code \}{@code uXXXX} the character, and a backslash before any other character is dropped.</li>
 * <li>{@code {{...}}} on one line is a placeholder token.</li>
 * <li>Overpass Turbo's MapCSS block, {@code {{style: ...}}}, is skipped like a comment, over as
 * many lines as it has: it styles Turbo's map and does not change which objects match.</li>
 * <li>Refused: half of a UTF-16 surrogate pair, raw or from {@code \}{@code uXXXX} (URL encoding
 * would make it {@code ?}), NUL in a string, and {@code --} (an SQL comment, never valid Overpass
 * QL), which gets a message of its own.</li>
 * </ul>
 */
final class Lexer {
    private final String src;
    private final List<String> ownLineComments;
    private int pos;
    private int line = 1;
    private int col = 1;

    private Lexer(String src, List<String> ownLineComments) {
        this.src = src;
        this.ownLineComments = ownLineComments;
    }

    /** The tokens of {@code src}, ending with an {@link Token.Kind#EOF} token. */
    static List<Token> tokenize(String src) {
        return tokenize(src, null);
    }

    /**
     * The tokens of {@code src}, ending with an {@link Token.Kind#EOF} token.
     *
     * @param ownLineComments if not null, receives the text of every {@code //} comment that is
     *        alone on its line (only whitespace before it), {@code //} included, in order; text
     *        that only looks like one, inside a string or a block comment, is not a comment
     */
    static List<Token> tokenize(String src, List<String> ownLineComments) {
        Lexer lx = new Lexer(src == null ? "" : src, ownLineComments);
        List<Token> out = new ArrayList<>();
        Token t;
        do {
            t = lx.next();
            out.add(t);
        } while (t.kind() != Token.Kind.EOF);
        return out;
    }

    static boolean isSpace(char c) {
        return Character.isWhitespace(c) || c == '\u00A0' || c == '\uFEFF' || c == '\u200B';
    }

    private static boolean isWordChar(char c) {
        return c < 128 && (Character.isLetterOrDigit(c) || c == '_');
    }

    private char peek(int ahead) {
        int i = pos + ahead;
        return i < src.length() ? src.charAt(i) : '\0';
    }

    private boolean atEnd() {
        return pos >= src.length();
    }

    /** Refuses a lone UTF-16 surrogate at {@code pos}: it is not a character and would reach Postpass as {@code ?}. */
    private void checkSurrogate() {
        char c = src.charAt(pos);
        if (Character.isHighSurrogate(c) ? !Character.isLowSurrogate(peek(1))
                : Character.isLowSurrogate(c) && (pos == 0 || !Character.isHighSurrogate(src.charAt(pos - 1)))) {
            throw error(line, col, tr("The query contains half of a surrogate pair (U+{0}), which is not a character.",
                    String.format(Locale.ROOT, "%04X", (int) c)));
        }
    }

    private void advance() {
        checkSurrogate();
        char c = src.charAt(pos++);
        if (c == '\n' || (c == '\r' && peek(0) != '\n')) {
            line++;
            col = 1;
        } else {
            col++;
        }
    }

    private boolean aloneOnLine(int start) {
        for (int i = start - 1; i >= 0; i--) {
            char c = src.charAt(i);
            if (c == '\n' || c == '\r') {
                return true;
            }
            if (!Character.isWhitespace(c)) {
                return false;
            }
        }
        return true;
    }

    private OverpassQlException error(int l, int c, String reason) {
        return new OverpassQlException(l, c, reason);
    }

    private void skipSpaceAndComments() {
        while (!atEnd()) {
            char c = peek(0);
            if (isSpace(c)) {
                advance();
            } else if (c == '/' && peek(1) == '/') {
                int start = pos;
                while (!atEnd() && peek(0) != '\n' && peek(0) != '\r') {
                    advance();
                }
                if (ownLineComments != null && aloneOnLine(start)) {
                    ownLineComments.add(src.substring(start, pos));
                }
            } else if (c == '/' && peek(1) == '*') {
                int l = line;
                int cl = col;
                advance();
                advance();
                while (!(peek(0) == '*' && peek(1) == '/')) {
                    if (atEnd()) {
                        throw error(l, cl, tr("This comment is not closed with */."));
                    }
                    advance();
                }
                advance();
                advance();
            } else if (atStyleBlock()) {
                skipStyleBlock();
            } else {
                return;
            }
        }
    }

    /** True at the start of Overpass Turbo's MapCSS block (two braces, style, colon). */
    private boolean atStyleBlock() {
        if (peek(0) != '{' || peek(1) != '{') {
            return false;
        }
        int i = 2;
        while (peek(i) == ' ' || peek(i) == '\t') {
            i++;
        }
        for (char c : "style".toCharArray()) {
            if (peek(i++) != c) {
                return false;
            }
        }
        while (peek(i) == ' ' || peek(i) == '\t') {
            i++;
        }
        return peek(i) == ':';
    }

    /**
     * Skips to the first closing pair of braces; the block may span lines. A third brace right
     * after them belongs to the block too: it closes a MapCSS rule written without a space
     * before the end, and a closing brace means nothing else in the subset.
     */
    private void skipStyleBlock() {
        int l = line;
        int cl = col;
        while (!(peek(0) == '}' && peek(1) == '}')) {
            if (atEnd()) {
                throw error(l, cl, tr("This {0} block is not closed with {1}.", "{{style:", "}}"));
            }
            advance();
        }
        while (peek(0) == '}') {
            advance();
        }
    }

    private Token next() {
        skipSpaceAndComments();
        int l = line;
        int c = col;
        int start = pos;
        if (atEnd()) {
            return new Token(Token.Kind.EOF, "", "", l, c);
        }
        char ch = peek(0);
        if (ch == '"' || ch == '\'') {
            return string(ch, l, c);
        }
        if (ch == '{' && peek(1) == '{') {
            return placeholder(l, c);
        }
        if (ch == '-' && peek(1) == '-') {
            // Never valid Overpass QL; almost always an SQL comment line above Overpass QL.
            throw error(l, c, tr("-- starts a comment in SQL, not in Overpass QL. Use // for a comment in Overpass QL "
                    + "(an SQL query starts with SELECT, WITH, VALUES or TABLE)."));
        }
        if (isWordChar(ch) || (ch == '-' && Character.isDigit(peek(1)) && peek(1) < 128)) {
            return word(l, c);
        }
        String two = pos + 1 < src.length() ? src.substring(pos, pos + 2) : "";
        for (String sym : new String[] {"!=", "!~", "->", ">>", "<<"}) {
            if (sym.equals(two)) {
                advance();
                advance();
                return new Token(Token.Kind.SYMBOL, sym, sym, l, c);
            }
        }
        if ("[]();,:=~!.<>-".indexOf(ch) >= 0) {
            advance();
            String s = String.valueOf(ch);
            return new Token(Token.Kind.SYMBOL, s, s, l, c);
        }
        checkSurrogate();
        int cp = src.codePointAt(start);
        throw error(l, c, tr("Unexpected character ''{0}''.", new String(Character.toChars(cp))));
    }

    private Token word(int l, int c) {
        int start = pos;
        boolean negative = peek(0) == '-';
        if (negative) {
            advance();
        }
        int runStart = pos;
        while (!atEnd() && isWordChar(peek(0))) {
            advance();
        }
        boolean digits = allDigits(src, runStart, pos);
        if (digits && peek(0) == '.' && Character.isDigit(peek(1)) && peek(1) < 128) {
            advance();
            int fracStart = pos;
            while (!atEnd() && isWordChar(peek(0))) {
                advance();
            }
            digits = allDigits(src, fracStart, pos);
            if (!digits) {
                throw error(l, c, tr("This number is not valid: {0}", src.substring(start, pos)));
            }
        }
        String text = src.substring(start, pos);
        return new Token(digits ? Token.Kind.NUMBER : Token.Kind.WORD, text, text, l, c);
    }

    private static boolean allDigits(String s, int from, int to) {
        if (from >= to) {
            return false;
        }
        for (int i = from; i < to; i++) {
            if (!Character.isDigit(s.charAt(i)) || s.charAt(i) >= 128) {
                return false;
            }
        }
        return true;
    }

    private Token placeholder(int l, int c) {
        int start = pos;
        advance();
        advance();
        while (!(peek(0) == '}' && peek(1) == '}')) {
            if (atEnd() || peek(0) == '\n' || peek(0) == '\r') {
                throw error(l, c, tr("This {0} is not closed with {1} on the same line.", "{{", "}}"));
            }
            advance();
        }
        advance();
        advance();
        String text = src.substring(start, pos);
        return new Token(Token.Kind.PLACEHOLDER, text, text.substring(2, text.length() - 2).strip(), l, c);
    }

    private Token string(char quote, int l, int c) {
        int start = pos;
        advance();
        while (true) {
            if (atEnd()) {
                throw error(l, c, tr("This string is not closed with {0}.", String.valueOf(quote)));
            }
            char ch = peek(0);
            if (ch == '\\') {
                advance();
                if (atEnd()) {
                    throw error(l, c, tr("This string is not closed with {0}.", String.valueOf(quote)));
                }
                advance();
            } else if (ch == quote) {
                advance();
                break;
            } else {
                advance();
            }
        }
        String text = src.substring(start, pos);
        String inner = text.substring(1, text.length() - 1);
        String value;
        try {
            value = unescape(unescape(inner));
        } catch (IllegalArgumentException e) {
            throw error(l, c, e.getMessage());
        }
        if (value.indexOf('\0') >= 0) {
            throw error(l, c, tr("A string must not contain the character U+0000."));
        }
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (Character.isHighSurrogate(ch) && i + 1 < value.length() && Character.isLowSurrogate(value.charAt(i + 1))) {
                i++;
            } else if (Character.isSurrogate(ch)) {
                throw error(l, c, tr("A string must not contain half of a surrogate pair (U+{0}); write a character outside "
                        + "the Basic Multilingual Plane as both halves, for example \\uD83D\\uDE00, or as the character itself.",
                        String.format(Locale.ROOT, "%04X", (int) ch)));
            }
        }
        return new Token(Token.Kind.STRING, text, value, l, c);
    }

    /**
     * One level of Overpass's string unescaping ({@code get_text_token} in Overpass's
     * {@code tokenizer_utils.cc}): {@code \n}, {@code \t}, {@code \}{@code uXXXX}; any other
     * escaped character stands for itself. A backslash at the very end is kept.
     */
    static String unescape(String s) {
        if (s.indexOf('\\') < 0) {
            return s;
        }
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch != '\\' || i + 1 >= s.length()) {
                sb.append(ch);
                continue;
            }
            char n = s.charAt(++i);
            switch (n) {
            case 'n':
                sb.append('\n');
                break;
            case 't':
                sb.append('\t');
                break;
            case 'u':
                String hex = i + 4 < s.length() ? s.substring(i + 1, i + 5) : "";
                if (!hex.matches("[0-9A-Fa-f]{4}")) {
                    throw new IllegalArgumentException(tr("\\u must be followed by four hexadecimal digits."));
                }
                sb.append((char) Integer.parseInt(hex, 16));
                i += 4;
                break;
            default:
                sb.append(n);
            }
        }
        return sb.toString();
    }
}
