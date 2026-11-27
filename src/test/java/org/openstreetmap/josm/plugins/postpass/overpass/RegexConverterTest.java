// SPDX-License-Identifier: MIT
package org.openstreetmap.josm.plugins.postpass.overpass;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.openstreetmap.josm.plugins.postpass.JosmTestSetup;

/** Overpass (glibc POSIX ERE) regexes rewritten for PostgreSQL (ARE). */
class RegexConverterTest {
    @RegisterExtension
    static JosmTestSetup josm = new JosmTestSetup();

    @Test
    void ordinaryRegexesAreUnchanged() {
        for (String re : new String[] {"^(cafe|bar|pub|biergarten)$", "^St.", "x{2,3}", "[[:digit:]]+", "a|b*c+d?", "^[^a-z]$", "\u00DCber"}) {
            assertEquals(re, RegexConverter.toPostgres(re), re);
        }
    }

    @Test
    void gnuEscapesBecomeAreEscapes() {
        assertEquals("\\yPlatz\\Y", RegexConverter.toPostgres("\\bPlatz\\B"));
        assertEquals("\\mPlatz\\M", RegexConverter.toPostgres("\\<Platz\\>"));
        assertEquals("\\A\\w\\W\\s\\S\\Z", RegexConverter.toPostgres("\\`\\w\\W\\s\\S\\'"));
        assertEquals("(a)\\1", RegexConverter.toPostgres("(a)\\1"));
    }

    @Test
    void otherLetterEscapesAreTheLetter() {
        assertEquals("d+", RegexConverter.toPostgres("\\d+"), "Overpass: \\d is a plain d (measured)");
        assertEquals("x0", RegexConverter.toPostgres("\\x\\0"));
        assertEquals("\u00E9", RegexConverter.toPostgres("\\\u00E9"));
        assertEquals("\\.\\*\\(", RegexConverter.toPostgres("\\.\\*\\("), "escaped punctuation is literal in both");
    }

    @Test
    void backslashInBracketsIsLiteral() {
        assertEquals("[\\\\.]", RegexConverter.toPostgres("[\\.]"));
        assertEquals("[]a]", RegexConverter.toPostgres("[]a]"));
        assertEquals("[^]\\\\]", RegexConverter.toPostgres("[^]\\]"));
        assertEquals("[[:alpha:]\\\\]x", RegexConverter.toPostgres("[[:alpha:]\\]x"));
    }

    @Test
    void refusedLikeOverpass() {
        assertThrows(IllegalArgumentException.class, () -> RegexConverter.toPostgres("(?i)abc"));
        assertThrows(IllegalArgumentException.class, () -> RegexConverter.toPostgres("^(?=M)"));
        assertThrows(IllegalArgumentException.class, () -> RegexConverter.toPostgres("***=a"));
        assertThrows(IllegalArgumentException.class, () -> RegexConverter.toPostgres("abc\\"));
        assertThrows(IllegalArgumentException.class, () -> RegexConverter.toPostgres("[abc"));
        assertThrows(IllegalArgumentException.class, () -> RegexConverter.toPostgres("[[:alpha]"));
    }

    /**
     * glibc reads b+? as (b+)? ('ac' matches ab+?c); PostgreSQL reads +?, {m}?, *?, ?? as
     * non-greedy and other pairs as errors (measured on Postpass: 'ac' ~ 'ab+?c' is false).
     */
    @Test
    void stackedQuantifiersAreRefused() {
        for (String re : new String[] {"ab+?c", "^.+?street$", "ab{2}?c", "ab{1,3}?c", "ab{2,}?c", "a+?*", "a*?", "a??", "a*+",
            "a++", "a?+", "a**", "a{2}{3}", "a+{2}", "(ab)+?", "[ab]*?", "\\.+?", "x[[:digit:]]{1,2}?"}) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> RegexConverter.toPostgres(re), re);
            assertTrue(e.getMessage().contains("directly after"), re + ": " + e.getMessage());
        }
        assertEquals("The quantifier ? directly after {2} is not supported: Overpass reads b{2}? as (b{2})?, PostgreSQL as something "
                + "else. Write the group yourself, for example (b{2})?, or drop one of them.",
                assertThrows(IllegalArgumentException.class, () -> RegexConverter.toPostgres("ab{2}?c")).getMessage());
    }

    @Test
    void singleQuantifiersAndLiteralsAreNotStacked() {
        for (String re : new String[] {"\\(?[0-9]", "a\\+?", "a\\*+", "[+*?]?", "(a+)?", "(a*)+b", "a+b?c*d{2}e{1,3}", "a{x}?", "a{}+",
            "a{,}*", "[?]+", "a+|b?", "^\\(?[0-9]{3}\\)?"}) {
            assertEquals(re, RegexConverter.toPostgres(re), re);
        }
    }

    @Test
    void onlyAGroupOpeningParenthesisBeforeQuestionMarkIsRefused() {
        assertEquals("^\\(?[0-9]", RegexConverter.toPostgres("^\\(?[0-9]"), "an optional literal parenthesis");
        assertEquals("[(?]", RegexConverter.toPostgres("[(?]"), "( and ? in a bracket expression");
        assertEquals("[^(]?x", RegexConverter.toPostgres("[^(]?x"));
        for (String re : new String[] {"(?i)x", "x(?:y)", "\\\\(?=y)", "[a](?!b)"}) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> RegexConverter.toPostgres(re), re);
            assertTrue(e.getMessage().contains("(?...)"), re + ": " + e.getMessage());
        }
    }
}
