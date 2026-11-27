// SPDX-License-Identifier: MIT
package org.openstreetmap.josm.plugins.postpass.overpass;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.EnumSet;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.openstreetmap.josm.plugins.postpass.JosmTestSetup;
import org.openstreetmap.josm.plugins.postpass.overpass.Ast.FilterKind;
import org.openstreetmap.josm.plugins.postpass.overpass.Ast.Query;
import org.openstreetmap.josm.plugins.postpass.overpass.Ast.TagFilter;
import org.openstreetmap.josm.plugins.postpass.overpass.Ast.Type;

/** What the subset accepts, and what it refuses, with positions. */
class ParserTest {
    @RegisterExtension
    static JosmTestSetup josm = new JosmTestSetup();

    private static Query only(String src) {
        Ast.Program p = Parser.parse(src);
        return (Query) p.statements().get(0);
    }

    private static OverpassQlException refused(String src, int line, int column, String reasonPart) {
        OverpassQlException e = assertThrows(OverpassQlException.class, () -> Parser.parse(src), src);
        assertEquals(line, e.getLine(), src + ": " + e.getMessage());
        assertEquals(column, e.getColumn(), src + ": " + e.getMessage());
        assertTrue(e.getReason().contains(reasonPart), src + ": " + e.getReason());
        return e;
    }

    // ------------------------------------------------------------------ accepted

    @Test
    void wizardQuery() {
        Ast.Program p = Parser.parse("[out:xml][timeout:90][bbox:{{bbox}}];\n(\n  nwr[\"amenity\"=\"parking\"];\n);\n(._;>;);\nout meta;");
        assertTrue(p.globalBbox().downloadArea());
        assertEquals(3, p.statements().size());
        Ast.Union u = assertInstanceOf(Ast.Union.class, p.statements().get(0));
        Query q = (Query) u.members().get(0);
        assertEquals(EnumSet.allOf(Type.class), q.types());
        assertNull(q.bbox());
        assertEquals(List.of(new TagFilter(FilterKind.EQ, "amenity", "parking", false, 3, 6)), q.filters());
        Ast.Union recursion = assertInstanceOf(Ast.Union.class, p.statements().get(1));
        assertInstanceOf(Ast.Item.class, recursion.members().get(0));
        assertInstanceOf(Ast.RecurseDown.class, recursion.members().get(1));
        assertInstanceOf(Ast.Out.class, p.statements().get(2));
    }

    @Test
    void settings() {
        Ast.Program p = Parser.parse("[out:json][maxsize:1073741824][bbox:49.006,8.398,49.0125,8.409];node[a];");
        Ast.Bbox b = p.globalBbox();
        assertFalse(b.downloadArea());
        assertEquals(49.006, b.s());
        assertEquals(8.398, b.w());
        assertEquals(49.0125, b.n());
        assertEquals(8.409, b.e());
        assertNull(Parser.parse("node[a];").globalBbox());
    }

    @Test
    void types() {
        assertEquals(EnumSet.of(Type.NODE), only("node[a];").types());
        assertEquals(EnumSet.of(Type.WAY), only("way[a];").types());
        assertEquals(EnumSet.of(Type.RELATION), only("relation[a];").types());
        assertEquals(EnumSet.of(Type.RELATION), only("rel[a];").types());
        assertEquals(EnumSet.of(Type.NODE, Type.WAY), only("nw[a];").types());
        assertEquals(EnumSet.of(Type.NODE, Type.RELATION), only("nr[a];").types());
        assertEquals(EnumSet.of(Type.WAY, Type.RELATION), only("wr[a];").types());
        assertEquals(EnumSet.allOf(Type.class), only("nwr[a];").types());
    }

    @Test
    void tagFilters() {
        Query q = only("node[a][!b][c=d][e!=f][g~\"^h\"][i!~'j',i][~\"^k\"~\"l\",i][ \"m\" ~ \"n\" , i ];");
        List<TagFilter> f = q.filters();
        assertEquals(FilterKind.HAS, f.get(0).kind());
        assertEquals(FilterKind.NOT_HAS, f.get(1).kind());
        assertEquals("b", f.get(1).key());
        assertEquals(FilterKind.EQ, f.get(2).kind());
        assertEquals("d", f.get(2).value());
        assertEquals(FilterKind.NEQ, f.get(3).kind());
        assertEquals(FilterKind.REGEX, f.get(4).kind());
        assertFalse(f.get(4).ignoreCase());
        assertEquals(FilterKind.NOT_REGEX, f.get(5).kind());
        assertTrue(f.get(5).ignoreCase());
        assertEquals(FilterKind.KEY_REGEX, f.get(6).kind());
        assertEquals("^k", f.get(6).key());
        assertEquals("l", f.get(6).value());
        assertTrue(f.get(6).ignoreCase());
        assertTrue(f.get(7).ignoreCase(), "whitespace is allowed inside filters");
        assertEquals("node[\"a\"][!\"b\"][\"c\"=\"d\"][\"e\"!=\"f\"][\"g\"~\"^h\"][\"i\"!~\"j\",i][~\"^k\"~\"l\",i][\"m\"~\"n\",i]", q.text());
    }

    @Test
    void bareValuesNumbersAndQuotes() {
        assertEquals("8", only("way[admin_level=8];").filters().get(0).value());
        assertEquals("-1", only("node[layer=-1][a];").filters().get(0).value());
        assertEquals("115.5", only("node[ele=115.5];").filters().get(0).value());
        assertEquals("addr:street", only("node['addr:street'];").filters().get(0).key());
        assertEquals("say \"hi\"", only("node[name=\"say \\\"hi\\\"\"];").filters().get(0).value());
    }

    @Test
    void bboxFilters() {
        Query q = only("node[a](49.0060, 8.3980 ,49.0125,8.4090);");
        assertEquals(49.006, q.bbox().s());
        assertEquals(8.409, q.bbox().e());
        assertEquals("node[\"a\"](49.006,8.398,49.0125,8.409)", q.text());
        assertTrue(only("node({{bbox}})[a];").bbox().downloadArea(), "a bbox may come before the tag filters");
        assertEquals("node[\"a\"]({{bbox}})", only("node[a]({{bbox}});").text());
    }

    @Test
    void outForms() {
        for (String out : new String[] {"out;", "out meta;", "out body;", "out skel qt;", "out ids;", "out tags;", "out center;",
            "out geom;", "out bb;", "out body asc;"}) {
            Ast.Program p = Parser.parse("node[a];" + out);
            assertInstanceOf(Ast.Out.class, p.statements().get(1), out);
        }
        assertEquals(4, Parser.parse("node[a]; out body; >; out skel qt;").statements().size());
    }

    @Test
    void commentsAnywhere() {
        Query q = only("/* head */ node // the type\n [a] /* x */ ;");
        assertEquals("a", q.filters().get(0).key());
    }

    // ------------------------------------------------------------------ refused, with positions

    @Test
    void statementsWithoutAKeyFilterAreRefused() {
        refused("node({{bbox}});", 1, 1, "needs a filter that requires a tag");
        refused("way[!highway];", 1, 1, "needs a filter that requires a tag");
        refused("\n  nwr[a!=b][c!~d];", 2, 3, "also match objects without the key");
    }

    @Test
    void emptyValues() {
        refused("node[a=\"\"];", 1, 8, "Overpass treats");
        refused("node[a][b!=\"\"];", 1, 12, "no filter at all");
        refused("node[a][b!~\"\"];", 1, 12, "as [k]");
        assertEquals("", only("node[a~\"\"];").filters().get(0).value(), "[k~\"\"] is [k] in Overpass and here");
        refused("node[~\"\"~\".\"];", 1, 7, "must not be empty");
        refused("node[~\"a\"~\"\"];", 1, 11, "must not be empty");
    }

    @Test
    void areasAndGeocoding() {
        refused("area[name=Karlsruhe]->.a;", 1, 1, "Areas");
        refused("node[a](area.a);", 1, 14, "not defined");
        refused("node[a](area:3600062611);", 1, 9, "Areas");
        Ast.GeocodeArea g = assertInstanceOf(Ast.GeocodeArea.class, Parser.parse("{{geocodeArea:Karlsruhe}}->.a;").statements().get(0));
        assertEquals(new Ast.GeocodeArea("Karlsruhe", "a", 1, 1), g);
        refused("node[a]({{geocodeArea:Karlsruhe}});", 1, 9, "statement of its own");
        refused("node[a]({{center}});", 1, 9, "Unknown placeholder {{center}}");
        refused("[bbox:{{geocodeBbox:x}}];node[a];", 1, 7, "only {{geocodeArea:...}} is");
        refused("{{data:overpass,server=x}}\nnode[a];", 1, 1, "{{data:...}}");
    }

    /** The forms Overpass Turbo's and JOSM's wizards write, and the default-set form. */
    @Test
    void geocodeAreaStatements() {
        Ast.Program p = Parser.parse("[out:json][timeout:180];\n{{geocodeArea:\"Utah ,United States\"}}->.searchArea;\n// gather results\n(\n"
                + "nwr[\"amenity\"=library](area.searchArea);\n);\nout body;\n>;\nout skel qt;");
        assertEquals(new Ast.GeocodeArea("\"Utah ,United States\"", "searchArea", 2, 1), p.statements().get(0),
                "the name as written, quotes and spaces included: JOSM sends exactly that to Nominatim");
        Query q = (Query) ((Ast.Union) p.statements().get(1)).members().get(0);
        assertEquals(new Ast.AreaFilter("searchArea", 5, 23), q.area());
        assertNull(q.bbox());
        assertEquals("nwr[\"amenity\"=\"library\"](area.searchArea)", q.text());

        Ast.Program wizard = Parser.parse("[out:xml][timeout:90];\n{{geocodeArea:Salt Lake City}}->.searchArea;\n(\n"
                + "  nwr[\"amenity\"=\"library\"](area.searchArea);\n);\n(._;>;);\nout meta;");
        assertEquals("Salt Lake City", ((Ast.GeocodeArea) wizard.statements().get(0)).name());

        Ast.Program plain = Parser.parse("{{geocodeArea: Karlsruhe, Germany }};\nnode[shop](area);");
        assertEquals(new Ast.GeocodeArea(" Karlsruhe, Germany ", null, 1, 1), plain.statements().get(0), "not trimmed, as in JOSM");
        assertEquals(new Ast.AreaFilter(null, 2, 11), ((Query) plain.statements().get(1)).area());
        assertEquals("node[\"shop\"](area)", ((Query) plain.statements().get(1)).text());
        assertNull(((Ast.GeocodeArea) Parser.parse("{{geocodeArea:x}}->._;node[a](area._);").statements().get(0)).set(),
                "->._ is the default set");
        assertNull(((Query) Parser.parse("{{geocodeArea:x}};node[a](area._);").statements().get(1)).area().set());

        Ast.Program two = Parser.parse("{{geocodeArea:A}}->.a;{{geocodeArea:B}}->.b;(node[x](area.a);way[y](area.b););");
        assertEquals(3, two.statements().size());
        assertEquals("a", ((Query) ((Ast.Union) two.statements().get(2)).members().get(0)).area().set());
        assertEquals(" [ x ] ", ((Ast.GeocodeArea) Parser.parse("{{geocodeArea: [ x ] }};").statements().get(0)).name());
        // whitespace inside the filter, as Overpass allows
        assertEquals("a", ((Query) Parser.parse("{{geocodeArea:x}}->.a; node[a]( area . a );").statements().get(1)).area().set());
    }

    @Test
    void geocodeAreaRefusals() {
        refused("{{geocodeArea:}}->.a;", 1, 1, "needs a place name");
        refused("{{geocodeArea:   }};", 1, 1, "needs a place name");
        refused("{{geocodeArea:a}b}};", 1, 1, "must not contain braces");
        refused("{{geocodeArea:x}}", 1, 18, "Expected ;");
        refused("{{geocodeArea:x}}[admin_level=4]->.a;", 1, 18, "Filters after");
        refused("{{geocodeArea:x}}->a;", 1, 20, "Expected .");
        refused("{{geocodeArea:x}}->.1a;", 1, 21, "set name");
        refused("( {{geocodeArea:x}}->.a; node[a](area.a); );", 1, 3, "inside ( ... )");
        refused("{{geocodeArea:x}}->.a; node[a](area.b);", 1, 37, "The set .b is not defined");
        refused("node[a](area.a); {{geocodeArea:x}}->.a;", 1, 14, "not defined before this statement");
        refused("{{geocodeArea:x}}->.a; node[a](area.a)(area.a);", 1, 39, "Only one area filter");
        refused("{{geocodeArea:x}}->.a; node[a](area.a)(49,8,49.1,8.1);", 1, 39, "area filter and a bounding box");
        refused("{{geocodeArea:x}}->.a; node[a]({{bbox}})(area.a);", 1, 41, "area filter and a bounding box");
        refused("[bbox:{{bbox}}];{{geocodeArea:x}}->.a; node[a](area.a);", 1, 47, "[bbox:...] setting");
        refused("{{geocodeArea:x}}->.a; node[a](area.a;", 1, 38, "Expected )");
        refused("{{geocodeArea:x}}->.a; node[a](pivot.a);", 1, 32, "(pivot)");
        refused("{{geocodeId:Karlsruhe}};", 1, 1, "only {{geocodeArea:...}} is");
        refused("node[a](around:100,{{geocodeCoords:Karlsruhe}});", 1, 9, "(around:...)");
        refused("node[a]({{geocodeBbox:Karlsruhe}});", 1, 9, "only {{geocodeArea:...}} is");
        refused("{{nominatimArea:Karlsruhe}};", 1, 1, "only {{geocodeArea:...}} is");
        refused("{{ geocodeArea:Karlsruhe}};", 1, 1, "nothing between the opening braces"); // JOSM does not expand it either
        refused("{{geocodearea:Karlsruhe}};", 1, 1, "only {{geocodeArea:...}} is");
        refused("area(3600062518)->.a;", 1, 1, "Areas from area statements");
        refused("{{geocodeArea:x}}->.a; .a out;", 1, 24, "Named sets");
        refused("{{geocodeArea:x}}->.a; node.a[x];", 1, 28, "Input sets");
        refused("{{geocodeArea:x}}->.a; map_to_area;", 1, 24, "map_to_area");
        refused("{{geocodeArea:x}}->.a; is_in(49,8);", 1, 24, "is_in");
        refused("{{geocodeArea:x}}->.a; node[a](area.a)->.b;", 1, 39, "Named sets");
    }

    @Test
    void otherFilters() {
        refused("node[a](around:100,49,8);", 1, 9, "(around:...)");
        refused("node[a](poly:\"49 8 49.1 8 49 8.1\");", 1, 9, "(poly:...)");
        refused("node(123);", 1, 6, "Id filters");
        refused("node(id:1,2);", 1, 6, "Id filters");
        refused("way[a](newer:\"2026-01-01T00:00:00Z\");", 1, 8, "Filters on edits");
        refused("way[a](user:\"x\");", 1, 8, "Filters on edits");
        refused("node[a](if:t[\"b\"]>1);", 1, 9, "(if:...)");
        refused("node[a](r);", 1, 9, "Recursion filters");
        refused("node[a](bn);", 1, 9, "Recursion filters");
        refused("node[a](1,2,3,4)(5,6,7,8);", 1, 17, "Only one bounding box");
        refused("node[a](50,8,49,9);", 1, 9, "south above its north");
        refused("node[a](49,179,50,-179);", 1, 9, "180th meridian");
        refused("node[a](49,8,95,9);", 1, 9, "out of range");
    }

    @Test
    void namedSetsAndRecursion() {
        refused("node[a]->.x;", 1, 8, "Named sets");
        refused("node.x[a];", 1, 5, "Input sets");
        refused(".x out;", 1, 1, "Named sets");
        refused("(node[a];)->.x;", 1, 11, "Named sets");
        refused("node[a];<;", 1, 9, "recurse up");
        refused("node[a];<<;", 1, 9, "recurse up");
        refused("rel[a];>>;", 1, 8, "sub-relations");
        refused("(node[a]; - node[b];);", 1, 11, "difference");
    }

    @Test
    void unsupportedStatementsAndOut() {
        refused("node[a];\nforeach(out;);", 2, 1, "foreach");
        refused("make stat n=1;", 1, 1, "make");
        refused("is_in(49,8);", 1, 1, "is_in");
        refused("node[a];out count;", 1, 13, "out count");
        refused("node[a];out 10;", 1, 13, "limit");
        refused("node[a];out noids;", 1, 13, "noids");
        refused("node[a];out geom(1,2,3,4);", 1, 17, "bounding box after out");
        refused("node[a];out foo;", 1, 13, "Unknown out modifier");
        refused("(node[a]; out;);", 1, 11, "out inside");
        refused("NODE[a];", 1, 1, "Unknown statement 'NODE'");
        refused("SELCT osm_id FROM x", 1, 1, "an SQL query starts with");
    }

    @Test
    void settingsRefused() {
        refused("[out:csv(name)];node[a];", 1, 6, "[out:csv]");
        refused("[out:popup];node[a];", 1, 6, "output format");
        refused("[date:\"2020-01-01T00:00:00Z\"];node[a];", 1, 2, "old versions");
        refused("[adiff:\"2020-01-01T00:00:00Z\"];node[a];", 1, 2, "old versions");
        refused("[timeout:abc];node[a];", 1, 10, "whole number");
        refused("[foo:1];node[a];", 1, 2, "not supported");
        refused("[bbox:1,2,3,4][bbox:1,2,3,4];node[a];", 1, 16, "twice");
        refused("[out:json]node[a];", 1, 11, "Expected ;");
    }

    @Test
    void syntaxErrors() {
        refused("node[a]", 1, 8, "Expected [, ( or ;");
        refused("node[addr:street];", 1, 10, "in quotes");
        refused("node[a=b,i];", 1, 9, ",i flag is only allowed");
        refused("node[a~b,x];", 1, 10, "Expected i");
        refused("node[a~\"(?i)b\"];", 1, 8, "(?...)");
        refused("node[a~\"[b\"];", 1, 8, "not closed");
        refused("(node[a];", 1, 1, "not closed");
        refused("[out:json];", 1, 12, "no statements");
        refused("node[a] ;\nway[b] x;", 2, 8, "found 'x'");
        refused("node[a=];", 1, 8, "Expected a value");
    }

    private static String nested(int depth) {
        return "(".repeat(depth) + "node[a];" + ");".repeat(depth);
    }

    /** A StackOverflowError would get past every catch (IllegalArgumentException) on the EDT. */
    @Test
    void nestingIsLimited() {
        Ast.Program p = Parser.parse(nested(Parser.MAX_DEPTH));
        assertInstanceOf(Ast.Union.class, p.statements().get(0));
        refused(nested(Parser.MAX_DEPTH + 1), 1, Parser.MAX_DEPTH + 1, "nested more than 100 deep");
        refused(nested(3000), 1, Parser.MAX_DEPTH + 1, "nested more than 100 deep");
        refused("(".repeat(3000), 1, Parser.MAX_DEPTH + 1, "nested more than 100 deep");
        refused("(node[a];);\n" + "( ".repeat(200), 2, 2 * Parser.MAX_DEPTH + 1, "nested more than 100 deep");
        assertEquals(2, Parser.parse("((node[a];);); ((way[b];););").statements().size(), "depth goes down again after a block");
        Ast.Program wide = Parser.parse("(node[a];);".repeat(Parser.MAX_DEPTH + 10));
        assertEquals(Parser.MAX_DEPTH + 10, wide.statements().size(), "siblings are not nesting");
    }

    @Test
    void leadingDotNumbersAreNamedAsNumbers() {
        refused("node[a](.5,1,2,3);", 1, 9, "The number .5 is not accepted: write it with a digit before the point, as 0.5.");
        refused("node[a](1,.5,2,3);", 1, 11, "The number .5 is not accepted");
        refused("[bbox:49,8,.25,9];node[a];", 1, 12, "The number .25 is not accepted");
        refused("node[ele=.5];", 1, 10, "The number .5 is not accepted");
        refused("node[a](. 5,1,2,3);", 1, 9, "Named sets"); // a dot and a number apart: still read as a set name
        refused("node[a](.x);", 1, 9, "Named sets");
    }

    @Test
    void sqlCommentLineIsExplained() {
        refused("-- cafes\nnode[amenity=cafe];", 1, 1, "-- starts a comment in SQL, not in Overpass QL. Use // for a comment");
    }
}
