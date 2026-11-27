// SPDX-License-Identifier: MIT
package org.openstreetmap.josm.plugins.postpass.overpass;

import static org.openstreetmap.josm.tools.I18n.tr;

/**
 * Rewrites an Overpass regular expression as a PostgreSQL one with the same meaning.
 *
 * Overpass uses POSIX extended regular expressions as glibc implements them (measured on
 * Overpass API 0.7.62: {@code \d} is a plain {@code d}, {@code \w} and {@code \s} are word and
 * space classes, {@code (?i)} and look-ahead are errors; matching is by character, not byte).
 * PostgreSQL's default flavour is the "advanced" one (ARE), which differs in a few places:
 * <ul>
 * <li>GNU escapes: {@code \b}, {@code \B}, {@code \<}, {@code \>}, {@code \`}, {@code \'} become
 * ARE's {@code \y}, {@code \Y}, {@code \m}, {@code \M}, {@code \A}, {@code \Z};
 * {@code \w \W \s \S} and back references {@code \1}..{@code \9} are the same in both.</li>
 * <li>Any other backslash before a letter or digit is that character in glibc but an escape (or
 * an error) in ARE, so the backslash is dropped ({@code \d} becomes {@code d}).</li>
 * <li>Inside a bracket expression a backslash is an ordinary character in POSIX and an escape in
 * ARE, so it is doubled.</li>
 * <li>{@code (?...)} and a leading {@code ***} mean something in ARE and are errors in Overpass,
 * so they are refused. Only a group-opening {@code (} counts: {@code \(?} (an optional literal
 * parenthesis) and {@code [(?]} are fine.</li>
 * <li>A quantifier directly after a quantifier ({@code b+?}, {@code b{2}?}, {@code b*?},
 * {@code b??}, {@code b*+}, {@code b**}, ...) is refused. glibc applies the second to the first
 * ({@code ab+?c} is {@code a(b+)?c} and matches {@code ac}); ARE reads {@code +? *? ?? {m,n}?}
 * as non-greedy quantifiers ({@code 'ac' ~ 'ab+?c'} is false, measured on Postpass) and any
 * other pair as an error. {@code *?} and {@code ??} would happen to match the same strings, but
 * they are refused with the others so that the rule is one rule.</li>
 * </ul>
 * The rest (anchors, alternation, groups, {@code * + ? {m,n}}, POSIX classes such as
 * {@code [[:digit:]]}) is the same in both. The text returned is a regex, not yet an SQL literal.
 */
final class RegexConverter {
    private RegexConverter() {
    }

    /**
     * @param ere the regex as Overpass reads it (after unescaping the string literal)
     * @return the same regex for PostgreSQL's {@code ~} and {@code ~*}
     * @throws IllegalArgumentException with a message for the user when the regex uses
     *         something Overpass would refuse
     */
    static String toPostgres(String ere) {
        if (ere.startsWith("***")) {
            throw new IllegalArgumentException(tr("A regular expression must not start with ***."));
        }
        StringBuilder out = new StringBuilder(ere.length() + 8);
        boolean afterQuantifier = false;
        int i = 0;
        while (i < ere.length()) {
            char c = ere.charAt(i);
            int q = quantifierEnd(ere, i);
            if (q > i) {
                if (afterQuantifier) {
                    String first = ere.substring(quantifierStart(ere, i), i);
                    throw new IllegalArgumentException(tr("The quantifier {0} directly after {1} is not supported: Overpass reads "
                            + "b{1}{0} as (b{1}){0}, PostgreSQL as something else. Write the group yourself, for example (b{1}){0}, "
                            + "or drop one of them.", ere.substring(i, q), first));
                }
                out.append(ere, i, q);
                i = q;
                afterQuantifier = true;
                continue;
            }
            afterQuantifier = false;
            if (c == '\\') {
                if (i + 1 >= ere.length()) {
                    throw new IllegalArgumentException(tr("A regular expression must not end with a backslash."));
                }
                out.append(escape(ere.charAt(i + 1)));
                i += 2;
            } else if (c == '[') {
                i = bracket(ere, i, out);
            } else if (c == '(' && i + 1 < ere.length() && ere.charAt(i + 1) == '?') {
                throw new IllegalArgumentException(tr("Overpass regular expressions do not support (?...) groups."));
            } else {
                out.append(c);
                i++;
            }
        }
        return out.toString();
    }

    /**
     * The index after the quantifier at {@code i} ({@code * + ?} or a bound such as
     * {@code {2}}, {@code {1,3}}, {@code {2,}}), or {@code i} when there is none.
     */
    private static int quantifierEnd(String re, int i) {
        char c = re.charAt(i);
        if (c == '*' || c == '+' || c == '?') {
            return i + 1;
        }
        if (c != '{') {
            return i;
        }
        int j = i + 1;
        int digits = 0;
        while (j < re.length() && Character.isDigit(re.charAt(j)) && re.charAt(j) < 128) {
            j++;
            digits++;
        }
        if (j < re.length() && re.charAt(j) == ',') {
            j++;
            while (j < re.length() && Character.isDigit(re.charAt(j)) && re.charAt(j) < 128) {
                j++;
                digits++;
            }
        }
        return digits > 0 && j < re.length() && re.charAt(j) == '}' ? j + 1 : i;
    }

    /** The start of the quantifier that ends at {@code end} (for the message). */
    private static int quantifierStart(String re, int end) {
        if (re.charAt(end - 1) == '}') {
            return re.lastIndexOf('{', end - 1);
        }
        return end - 1;
    }

    private static String escape(char n) {
        switch (n) {
        case 'w':
        case 'W':
        case 's':
        case 'S':
            return "\\" + n;
        case 'b':
            return "\\y";
        case 'B':
            return "\\Y";
        case '<':
            return "\\m";
        case '>':
            return "\\M";
        case '`':
            return "\\A";
        case '\'':
            return "\\Z";
        default:
            if (n >= '1' && n <= '9') {
                return "\\" + n; // back reference
            }
            if (n >= 128 || Character.isLetterOrDigit(n)) {
                return String.valueOf(n); // glibc: the character itself
            }
            return "\\" + n; // escaped punctuation: literal in both
        }
    }

    /** Copies the bracket expression starting at {@code start}; returns the index after it. */
    private static int bracket(String re, int start, StringBuilder out) {
        int j = start + 1;
        out.append('[');
        if (j < re.length() && re.charAt(j) == '^') {
            out.append('^');
            j++;
        }
        if (j < re.length() && re.charAt(j) == ']') {
            out.append(']'); // a leading ] is literal in both flavours
            j++;
        }
        while (j < re.length()) {
            char c = re.charAt(j);
            if (c == ']') {
                out.append(']');
                return j + 1;
            }
            if (c == '[' && j + 1 < re.length() && ":=.".indexOf(re.charAt(j + 1)) >= 0) {
                String close = re.charAt(j + 1) + "]";
                int end = re.indexOf(close, j + 2);
                if (end < 0) {
                    throw new IllegalArgumentException(tr("A [ in a regular expression is not closed."));
                }
                out.append(re, j, end + 2);
                j = end + 2;
            } else if (c == '\\') {
                out.append("\\\\");
                j++;
            } else {
                out.append(c);
                j++;
            }
        }
        throw new IllegalArgumentException(tr("A [ in a regular expression is not closed."));
    }
}
