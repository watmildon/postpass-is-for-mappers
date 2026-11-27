// SPDX-License-Identifier: MIT
package org.openstreetmap.josm.plugins.postpass.overpass;

import static org.openstreetmap.josm.tools.I18n.tr;

/**
 * One Overpass QL token.
 *
 * @param kind what the token is
 * @param text the token as written (for a string, with its quotes and escapes)
 * @param value for {@link Kind#STRING} the text after Overpass's unescaping, for
 *        {@link Kind#PLACEHOLDER} the name between the braces, otherwise the text
 * @param line line, from 1
 * @param column column, from 1
 */
record Token(Kind kind, String text, String value, int line, int column) {

    /** Token kinds. */
    enum Kind {
        /** A bare word: letters, digits and {@code _} (Overpass's unquoted token). */
        WORD,
        /** A number such as {@code 49.0060} or {@code -8.5}. */
        NUMBER,
        /** A single- or double-quoted string. */
        STRING,
        /** An Overpass Turbo placeholder, {@code {{...}}}. */
        PLACEHOLDER,
        /** Punctuation and operators: {@code [ ] ( ) ; , : = != ~ !~ ! . -> > >> < << -}. */
        SYMBOL,
        /** The end of the query. */
        EOF
    }

    boolean is(String symbol) {
        return kind == Kind.SYMBOL && text.equals(symbol);
    }

    boolean isWord(String word) {
        return kind == Kind.WORD && text.equals(word);
    }

    /** A key or value without quotes: a word or a number, as Overpass accepts them. */
    boolean isBare() {
        return kind == Kind.WORD || kind == Kind.NUMBER;
    }

    /** How the token is named in an error message. */
    String describe() {
        return kind == Kind.EOF ? tr("the end of the query") : "'" + text + "'";
    }
}
