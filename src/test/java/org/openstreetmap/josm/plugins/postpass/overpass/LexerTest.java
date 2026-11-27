// SPDX-License-Identifier: MIT
package org.openstreetmap.josm.plugins.postpass.overpass;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.openstreetmap.josm.plugins.postpass.JosmTestSetup;

/** The Overpass QL tokenizer: token kinds, positions, comments, strings and their escapes. */
class LexerTest {
    @RegisterExtension
    static JosmTestSetup josm = new JosmTestSetup();

    private static String kinds(String src) {
        return Lexer.tokenize(src).stream().map(t -> t.kind().name().charAt(0) + ":" + t.value()).collect(Collectors.joining(" "));
    }

    @Test
    void tokensOfATypicalQuery() {
        assertEquals("S:[ W:out S:: W:json S:] S:; W:nwr S:[ S:amenity S:= W:cafe S:] S:( P:bbox S:) S:; W:out S:; E:",
                kinds("[out:json];nwr[\"amenity\"=cafe]({{bbox}});out;"));
    }

    @Test
    void numbersAndBareWords() {
        assertEquals("S:( N:49.0060 S:, N:-8.5 S:, N:49 S:, N:8 S:) E:", kinds("(49.0060,-8.5,49,8)"));
        assertEquals("W:admin_level S:= N:8 E:", kinds("admin_level=8"));
        assertEquals("W:8a W:_x1 E:", kinds("8a _x1"), "a run starting with a digit but not a number is a word");
        assertEquals("S:- W:a E:", kinds("- a"), "a minus not before a digit is the difference operator");
    }

    @Test
    void twoCharacterSymbols() {
        assertEquals("S:!= S:!~ S:-> S:>> S:<< S:! S:~ S:. S:> S:<", kinds("!= !~ -> >> << ! ~ . > <").replace(" E:", ""));
    }

    @Test
    void commentsAndInvisibleSpaceSeparateTokens() {
        assertEquals("W:node W:way E:", kinds("// first\nnode/* x\n y */\u00A0\uFEFF\u200Bway // last"));
    }

    @Test
    void positionsAreLineAndColumnFromOne() {
        List<Token> t = Lexer.tokenize("node\n  [\"a\"]\r\n;");
        assertEquals(1, t.get(0).line());
        assertEquals(1, t.get(0).column());
        assertEquals(2, t.get(1).line());
        assertEquals(3, t.get(1).column());
        assertEquals(2, t.get(2).line());
        assertEquals(4, t.get(2).column());
        assertEquals(3, t.get(4).line());
        assertEquals(1, t.get(4).column());
    }

    @Test
    void stringsSingleAndDoubleQuoted() {
        assertEquals("S:it's S:say \"hi\" E:", kinds("'it\\'s' \"say \\\"hi\\\"\""));
        assertEquals("S:a\nb\tc S:\u00E9 E:", kinds("\"a\\nb\\tc\" \"\\u00e9\""));
        assertEquals("S:Caf\u00E9 E:", kinds("\"Caf\\u00E9\""));
    }

    /** Overpass resolves escapes twice (measured on 0.7.62); four backslashes are one. */
    @Test
    void escapesAreResolvedTwice() {
        assertEquals("S:. E:", kinds("\"\\\\.\""), "\\\\. -> \\. -> .");
        assertEquals("S:\\. E:", kinds("\"\\\\\\\\.\""), "four backslashes reach the regex as one");
        assertEquals("S:\n E:", kinds("\"\\\\n\""), "\\\\n is a newline");
        assertEquals("S:addr:street E:", kinds("\"addr\\:street\""));
        assertEquals("S:[] E:", kinds("\"[\\\\]\""), "Overpass's own error message shows [] for this");
    }

    @Test
    void placeholderToken() {
        Token t = Lexer.tokenize("{{geocodeArea:Karlsruhe}}").get(0);
        assertEquals(Token.Kind.PLACEHOLDER, t.kind());
        assertEquals("geocodeArea:Karlsruhe", t.value());
        assertEquals("{{geocodeArea:Karlsruhe}}", t.text());
    }

    @Test
    void errorsCarryPositions() {
        OverpassQlException e = assertThrows(OverpassQlException.class, () -> Lexer.tokenize("node\n  [\"amenity]"));
        assertEquals(2, e.getLine());
        assertEquals(4, e.getColumn());
        assertTrue(e.getMessage().startsWith("Overpass QL, line 2, column 4: "), e.getMessage());
        e = assertThrows(OverpassQlException.class, () -> Lexer.tokenize("node /* open"));
        assertEquals(6, e.getColumn());
        e = assertThrows(OverpassQlException.class, () -> Lexer.tokenize("node[a=b] @"));
        assertEquals("Unexpected character '@'.", e.getReason());
        e = assertThrows(OverpassQlException.class, () -> Lexer.tokenize("{{bbox\n}}"));
        assertEquals(1, e.getColumn());
        assertThrows(OverpassQlException.class, () -> Lexer.tokenize("\"\\u12\""), "short \\u escape");
        assertThrows(OverpassQlException.class, () -> Lexer.tokenize("\"\\u0000\""), "NUL cannot reach PostgreSQL");
        assertThrows(OverpassQlException.class, () -> Lexer.tokenize("node[a=\u00FC]"), "bare words are ASCII only, as in Overpass");
    }

    /** A lone surrogate would be URL-encoded as a literal ?, changing a regex's meaning. */
    @Test
    void unpairedSurrogatesAreRefused() {
        assertEquals("S:\uD83D\uDE00 E:", kinds("\"\\uD83D\\uDE00\""), "a pair written as two escapes is one character");
        assertEquals("S:\uD83D\uDE00 E:", kinds("\"\\\\uD83D\\\\uDE00\""), "also after the second unescaping");
        assertEquals("S:x\uD83D\uDE00 E:", kinds("\"x\uD83D\uDE00\""), "a raw pair");
        for (String escaped : new String[] {"\"\\uD83D\"", "\"\\uDE00x\"", "\"\\uDE00\\uD83D\"", "\"\\\\uD800\"", "\"a\\uD83Db\""}) {
            OverpassQlException e = assertThrows(OverpassQlException.class, () -> Lexer.tokenize("node[a=" + escaped + "];"), escaped);
            assertEquals(8, e.getColumn(), escaped);
            assertTrue(e.getReason().contains("half of a surrogate pair"), e.getReason());
        }
        OverpassQlException e = assertThrows(OverpassQlException.class, () -> Lexer.tokenize("node\n[a=\"x\uD800\"];"));
        assertEquals(2, e.getLine());
        assertEquals(6, e.getColumn());
        assertTrue(e.getReason().contains("U+D800"), e.getReason());
        e = assertThrows(OverpassQlException.class, () -> Lexer.tokenize("// \uDC00\nnode[a];"));
        assertEquals(4, e.getColumn(), "in a comment too: it would reach the SQL label line");
        e = assertThrows(OverpassQlException.class, () -> Lexer.tokenize("node[a]\uD800;"));
        assertTrue(e.getReason().contains("half of a surrogate pair"), "not 'Unexpected character': " + e.getReason());
        e = assertThrows(OverpassQlException.class, () -> Lexer.tokenize("node[a];\uD800"));
        assertTrue(e.getReason().contains("half of a surrogate pair"), "at the very end: " + e.getReason());
    }

    @Test
    void sqlCommentIsExplained() {
        OverpassQlException e = assertThrows(OverpassQlException.class, () -> Lexer.tokenize("-- it's cafes\nnode[amenity=cafe];"));
        assertEquals(1, e.getLine());
        assertEquals(1, e.getColumn());
        assertTrue(e.getReason().contains("-- starts a comment in SQL") && e.getReason().contains("Use //"), e.getReason());
        e = assertThrows(OverpassQlException.class, () -> Lexer.tokenize("node[a];\n  --x"));
        assertEquals(2, e.getLine());
        assertEquals(3, e.getColumn());
        assertEquals("S:- N:-1 E:", kinds("- -1"), "a minus and a negative number are not a comment");
    }

    @Test
    void ownLineCommentsAreRealCommentsOnly() {
        List<String> comments = new ArrayList<>();
        Lexer.tokenize("/*\n// inside a block\n*/\nnode[name=\"a\n// inside a string\"]; // after code\n  // real\nnode[b];", comments);
        assertEquals(List.of("// real"), comments);
    }

    @Test
    void turboStyleBlockIsSkipped() {
        String plain = "node[amenity=post_box]({{bbox}});out;";
        String styled = "node[amenity=post_box]({{bbox}});out;\n{{style:\nnode\n{ color:red; fill-color: red;}\n"
                + "node[collection_times]\n{ color:green; }\n}}";
        assertEquals(kinds(plain), kinds(styled));
        assertEquals(kinds(plain), kinds("{{ style : node { color:red; } }}\n" + plain), "anywhere, on one line too");
        assertEquals(kinds(plain), kinds("{{style: node { text: eval(\"tag('name')\"); }}}\n" + plain),
                "a rule closed right before the end of the block");
        Token after = Lexer.tokenize("{{style:\nnode { color:red; }\n}}\nnode[a];").get(0);
        assertEquals(4, after.line(), "positions after the block are those of the editor");
        assertEquals(1, after.column());
    }

    @Test
    void unclosedStyleBlockIsReportedWhereItStarts() {
        OverpassQlException e = assertThrows(OverpassQlException.class,
                () -> Lexer.tokenize("node[a];\n{{style:\nnode { color:red; }"));
        assertEquals(2, e.getLine());
        assertEquals(1, e.getColumn());
        assertTrue(e.getMessage().contains("{{style: block is not closed with }}"), e.getMessage());
        assertEquals(Token.Kind.PLACEHOLDER, Lexer.tokenize("{{styles}}").get(0).kind(), "other placeholders are untouched");
    }
}
