// SPDX-License-Identifier: MIT
package org.openstreetmap.josm.plugins.postpass.overpass;

import static org.openstreetmap.josm.tools.I18n.tr;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import org.openstreetmap.josm.plugins.postpass.overpass.Ast.Bbox;
import org.openstreetmap.josm.plugins.postpass.overpass.Ast.FilterKind;
import org.openstreetmap.josm.plugins.postpass.overpass.Ast.Statement;
import org.openstreetmap.josm.plugins.postpass.overpass.Ast.TagFilter;
import org.openstreetmap.josm.plugins.postpass.overpass.Ast.Type;

/**
 * Recursive-descent parser for the Overpass QL subset. Grammar (README "Overpass QL"):
 *
 * <pre>
 * program   = [ settings ";" ] { statement }
 * settings  = setting { setting }
 * setting   = "[" ( "out:" ("xml"|"json") | "timeout:" int | "maxsize:" int
 *                 | "bbox:" ( bbox4 | "{{bbox}}" ) ) "]"
 * statement = query | union | geocode | "out" { outmod } ";" | "._" ";" | "&gt;" ";"
 * geocode   = "{{geocodeArea:" name "}}" [ "-&gt;" "." setname ] ";"        (not inside a union)
 * union     = "(" { statement-but-out-or-geocode } ")" ";"
 * query     = type { "[" tagfilter "]" | "(" ( bbox4 | "{{bbox}}" ) ")" | "(" "area" [ "." setname ] ")" } ";"
 * type      = "node" | "way" | "relation" | "rel" | "nwr" | "nw" | "nr" | "wr"
 * tagfilter = key | "!" key | key ("=" | "!=") value | key ("~" | "!~") value [ "," "i" ]
 *           | "~" value "~" value [ "," "i" ]
 * bbox4     = number "," number "," number "," number      (south, west, north, east)
 * outmod    = "ids" | "skel" | "body" | "tags" | "meta" | "geom" | "bb" | "center" | "asc" | "qt"
 * </pre>
 *
 * Everything else is refused with an {@link OverpassQlException} naming the feature and where
 * it is. Keywords are case-sensitive, as in Overpass.
 *
 * <p>Areas: a query statement has at most one box or one area filter, not both, and no area
 * filter under a {@code [bbox:...]} setting (Overpass would apply both). A set named in
 * {@code (area.name)} must have been written by an earlier {@code {{geocodeArea:...}}->.name;};
 * whether {@code (area)} finds an area in the default set is decided by {@link Translator}.
 */
final class Parser {
    private static final Set<String> OUT_MODIFIERS = Set.of("ids", "skel", "body", "tags", "meta", "geom", "bb", "center", "asc", "qt");
    private static final Set<String> UNSUPPORTED_STATEMENTS = Set.of("foreach", "for", "if", "complete", "retro", "compare",
            "timeline", "local", "convert", "make", "is_in", "map_to_area", "derived", "query", "changed", "nwr_", "csv");

    /**
     * Deepest nesting of {@code ( ... );} blocks. Far more than any hand-written query needs, and
     * low enough that parsing and {@link Translator} never run out of stack.
     */
    static final int MAX_DEPTH = 100;

    /** The placeholder text that starts a geocodeArea statement, exactly as JOSM's OverpassDownloadReader matches it. */
    static final String GEOCODE_AREA = "{{geocodeArea:";

    private final List<Token> tokens;
    private final Set<String> areaSets = new HashSet<>();
    private Bbox globalBbox;
    private int index;
    private int depth;

    private Parser(List<Token> tokens) {
        this.tokens = tokens;
    }

    /** The program; throws {@link OverpassQlException} for anything outside the subset. */
    static Ast.Program parse(String source) {
        return parse(Lexer.tokenize(source));
    }

    /** The program of tokens from {@link Lexer#tokenize}. */
    static Ast.Program parse(List<Token> tokens) {
        return new Parser(tokens).program();
    }

    // ------------------------------------------------------------------ token helpers

    private Token peek() {
        return tokens.get(index);
    }

    private Token peek(int ahead) {
        return tokens.get(Math.min(index + ahead, tokens.size() - 1));
    }

    private Token next() {
        Token t = tokens.get(index);
        if (t.kind() != Token.Kind.EOF) {
            index++;
        }
        return t;
    }

    private static OverpassQlException error(Token t, String reason) {
        return new OverpassQlException(t.line(), t.column(), reason);
    }

    private Token expect(String symbol, String what) {
        Token t = next();
        if (!t.is(symbol)) {
            throw error(t, tr("Expected {0} {1}, found {2}.", symbol, what, t.describe()));
        }
        return t;
    }

    // ------------------------------------------------------------------ program and settings

    private Ast.Program program() {
        Bbox global = null;
        if (peek().is("[")) {
            global = settings();
        }
        globalBbox = global;
        List<Statement> statements = new ArrayList<>();
        while (peek().kind() != Token.Kind.EOF) {
            statements.add(statement(false));
        }
        if (statements.isEmpty()) {
            throw error(peek(), tr("The query has no statements."));
        }
        return new Ast.Program(global, Collections.unmodifiableList(statements));
    }

    private Bbox settings() {
        Bbox global = null;
        while (peek().is("[")) {
            next();
            Token name = next();
            if (name.kind() != Token.Kind.WORD) {
                throw error(name, tr("Expected a setting name such as out, timeout or bbox, found {0}.", name.describe()));
            }
            expect(":", tr("after the setting name"));
            switch (name.text()) {
            case "out":
                Token f = next();
                if (f.isWord("csv")) {
                    throw error(f, tr("[out:csv] is not supported: the plugin downloads the objects themselves. Use [out:xml] or [out:json]."));
                }
                if (!f.isWord("xml") && !f.isWord("json")) {
                    throw error(f, tr("The output format {0} is not supported. Use [out:xml] or [out:json] "
                            + "(the objects are downloaded from the OSM API either way).", f.describe()));
                }
                break;
            case "timeout":
            case "maxsize":
                Token n = next();
                if (n.kind() != Token.Kind.NUMBER || n.text().contains(".") || n.text().startsWith("-")) {
                    throw error(n, tr("Expected a whole number for [{0}:...], found {1}.", name.text(), n.describe()));
                }
                break; // accepted and ignored: the plugin has its own timeout and limits
            case "bbox":
                if (global != null) {
                    throw error(name, tr("The [bbox:...] setting is given twice."));
                }
                Token b = peek();
                if (b.kind() == Token.Kind.PLACEHOLDER) {
                    next();
                    if (!"bbox".equals(b.value())) {
                        throw unsupportedPlaceholder(b);
                    }
                    global = Bbox.area(b.line(), b.column());
                } else {
                    global = bbox4();
                }
                break;
            case "date":
            case "diff":
            case "adiff":
                throw error(name, tr("[{0}:...] (old versions of the data) is not supported: Postpass has only current data.", name.text()));
            default:
                throw error(name, tr("The setting [{0}:...] is not supported.", name.text()));
            }
            expect("]", tr("to close the setting"));
        }
        expect(";", tr("after the settings"));
        return global;
    }

    // ------------------------------------------------------------------ statements

    private Statement statement(boolean inUnion) {
        Token t = peek();
        if (t.is("(")) {
            return union();
        }
        if (t.is(".")) {
            Token name = peek(1);
            if (name.isWord("_")) {
                next();
                next();
                if (peek().is("->")) {
                    throw error(peek(), tr("Named sets (->.name) are not supported."));
                }
                expect(";", tr("after ._"));
                return new Ast.Item(t.line(), t.column());
            }
            throw error(t, tr("Named sets (.name) are not supported; only ._ is."));
        }
        if (t.is(">")) {
            next();
            if (peek().is("->")) {
                throw error(peek(), tr("Named sets (->.name) are not supported."));
            }
            expect(";", tr("after >"));
            return new Ast.RecurseDown(t.line(), t.column());
        }
        if (t.is(">>")) {
            throw error(t, tr(">> (recurse down into sub-relations) is not supported: the plugin downloads relations with their "
                    + "members, but not the members of member relations."));
        }
        if (t.is("<") || t.is("<<")) {
            throw error(t, tr("{0} (recurse up) is not supported. The plugin''s \"Download parent relations\" and "
                    + "\"Download referrers\" options download parents.", t.text()));
        }
        if (t.is("-")) {
            throw error(t, tr("The difference operator (-) is not supported."));
        }
        if (t.kind() == Token.Kind.PLACEHOLDER) {
            if (t.text().startsWith(GEOCODE_AREA)) {
                if (inUnion) {
                    throw error(t, tr("{0} inside ( ... ) is not supported. Write it before the block, as {1}, and use (area.a) "
                            + "inside.", "{{geocodeArea:...}}", "{{geocodeArea:...}}->.a;"));
                }
                return geocodeArea();
            }
            throw unsupportedPlaceholder(t);
        }
        if (t.kind() == Token.Kind.WORD) {
            switch (t.text()) {
            case "node":
            case "way":
            case "relation":
            case "rel":
            case "nwr":
            case "nw":
            case "nr":
            case "wr":
                return query();
            case "area":
                throw error(t, tr("Areas from area statements (area[...], area(...)) are not supported: Postpass has no Overpass "
                        + "areas. Use {0} with (area.a), or a bounding box.", "{{geocodeArea:...}}->.a;"));
            case "out":
                if (inUnion) {
                    throw error(t, tr("out inside ( ... ) is not supported."));
                }
                return out();
            default:
                if (UNSUPPORTED_STATEMENTS.contains(t.text())) {
                    throw error(t, tr("The {0} statement is not supported.", t.text()));
                }
                throw error(t, tr("Unknown statement {0}. The query is read as Overpass QL; an SQL query starts with "
                        + "SELECT, WITH, VALUES, TABLE or a parenthesised SELECT.", t.describe()));
            }
        }
        throw error(t, tr("Expected a statement, found {0}.", t.describe()));
    }

    /** {@code {{geocodeArea:name}}} [ {@code ->.set} ] {@code ;} */
    private Statement geocodeArea() {
        Token t = next();
        String name = geocodeName(t);
        String set = null;
        if (peek().is("->")) {
            next();
            expect(".", tr("after ->"));
            set = setName();
        } else if (peek().is("[") || peek().is("(")) {
            throw error(peek(), tr("Filters after {0} are not supported.", "{{geocodeArea:...}}"));
        }
        expect(";", tr("after {0}", "{{geocodeArea:...}}"));
        if (set != null) {
            areaSets.add(set);
        }
        return new Ast.GeocodeArea(name, set, t.line(), t.column());
    }

    /**
     * The search text of a {@code {{geocodeArea:...}}} placeholder: everything between the colon
     * and the closing braces, unchanged. JOSM's Overpass download and Overpass Turbo send exactly
     * that to Nominatim (quotes, commas and spaces included), so it is neither trimmed nor unquoted.
     */
    private static String geocodeName(Token t) {
        String name = t.text().substring(GEOCODE_AREA.length(), t.text().length() - 2);
        if (name.isBlank()) {
            throw error(t, tr("{0} needs a place name after the colon, for example {1}.", "{{geocodeArea:...}}",
                    "{{geocodeArea:Karlsruhe}}"));
        }
        if (name.indexOf('{') >= 0 || name.indexOf('}') >= 0) {
            throw error(t, tr("The place name in {0} must not contain braces.", "{{geocodeArea:...}}"));
        }
        return name;
    }

    /** A set name after {@code ->.} or {@code area.}; null for the default set {@code _}. */
    private String setName() {
        Token n = next();
        if (n.kind() != Token.Kind.WORD || Character.isDigit(n.text().charAt(0))) {
            throw error(n, tr("Expected a set name (letters, digits and _, not starting with a digit), found {0}.", n.describe()));
        }
        return "_".equals(n.text()) ? null : n.text();
    }

    private Statement union() {
        Token open = next();
        if (++depth > MAX_DEPTH) {
            throw error(open, tr("The ( ... ); blocks are nested more than {0} deep. That is not supported.", MAX_DEPTH));
        }
        List<Statement> members = new ArrayList<>();
        while (!peek().is(")")) {
            if (peek().kind() == Token.Kind.EOF) {
                throw error(open, tr("This ( is not closed with );."));
            }
            members.add(statement(true));
        }
        next();
        if (peek().is("->")) {
            throw error(peek(), tr("Named sets (->.name) are not supported."));
        }
        expect(";", tr("after the closing )"));
        depth--;
        return new Ast.Union(Collections.unmodifiableList(members), open.line(), open.column());
    }

    private Statement out() {
        Token o = next();
        while (!peek().is(";")) {
            Token m = next();
            if (m.kind() == Token.Kind.WORD && OUT_MODIFIERS.contains(m.text())) {
                continue; // what out prints of each object; the plugin downloads whole objects anyway
            }
            if (m.isWord("count")) {
                throw error(m, tr("out count is not supported: it prints only counts, and the plugin always downloads the objects."));
            }
            if (m.isWord("noids")) {
                throw error(m, tr("out noids is not supported: the plugin downloads objects by their ids."));
            }
            if (m.kind() == Token.Kind.NUMBER) {
                throw error(m, tr("A limit after out ({0}) is not supported. Remove it; the plugin''s own maximum "
                        + "number of objects applies.", m.text()));
            }
            if (m.is("(")) {
                throw error(m, tr("A bounding box after out is not supported."));
            }
            if (m.kind() == Token.Kind.EOF) {
                throw error(m, tr("Expected ; after out, found {0}.", m.describe()));
            }
            throw error(m, tr("Unknown out modifier {0}.", m.describe()));
        }
        next();
        return new Ast.Out(o.line(), o.column());
    }

    private Statement query() {
        Token typeToken = next();
        Set<Type> types = types(typeToken.text());
        List<TagFilter> filters = new ArrayList<>();
        Bbox bbox = null;
        Ast.AreaFilter area = null;
        StringBuilder text = new StringBuilder(typeToken.text());
        while (true) {
            Token t = peek();
            if (t.is("[")) {
                TagFilter f = tagFilter();
                filters.add(f);
                text.append(canonical(f));
            } else if (t.is("(") && peek(1).isWord("area")) {
                Ast.AreaFilter a = areaFilter();
                if (area != null) {
                    throw error(t, tr("Only one area filter per statement is supported."));
                }
                if (bbox != null) {
                    throw error(t, areaAndBox());
                }
                if (globalBbox != null) {
                    throw error(t, tr("An area filter cannot be combined with the [bbox:...] setting: Overpass would apply both. "
                            + "Remove the setting or the area filter."));
                }
                area = a;
                text.append(a.set() == null ? "(area)" : "(area." + a.set() + ")");
            } else if (t.is("(")) {
                Bbox b = parenFilter();
                if (bbox != null) {
                    throw error(t, tr("Only one bounding box per statement is supported."));
                }
                if (area != null) {
                    throw error(t, areaAndBox());
                }
                bbox = b;
                text.append(b.downloadArea() ? "({{bbox}})"
                        : String.format(Locale.ROOT, "(%s,%s,%s,%s)", num(b.s()), num(b.w()), num(b.n()), num(b.e())));
            } else if (t.is(".")) {
                throw error(t, tr("Input sets (.name after the type) are not supported."));
            } else if (t.is("->")) {
                throw error(t, tr("Named sets (->.name) are not supported."));
            } else if (t.is(";")) {
                next();
                break;
            } else {
                throw error(t, tr("Expected [, ( or ; in the {0} statement, found {1}.", typeToken.text(), t.describe()));
            }
        }
        if (filters.stream().noneMatch(f -> f.kind().impliesKey())) {
            throw error(typeToken, tr("This statement needs a filter that requires a tag, such as [key], [key=value] or "
                    + "[key~regex]. Postpass does not store untagged nodes and ways, and [!key], [key!=value] and "
                    + "[key!~regex] also match objects without the key."));
        }
        return new Ast.Query(types, Collections.unmodifiableList(filters), bbox, area, text.toString(), typeToken.line(),
                typeToken.column());
    }

    private static String areaAndBox() {
        return tr("An area filter and a bounding box on the same statement are not supported (Overpass would apply both). "
                + "Use one of them.");
    }

    /** {@code (area)} or {@code (area.name)}; a named set must have been written by an earlier geocodeArea statement. */
    private Ast.AreaFilter areaFilter() {
        Token open = next();
        Token a = next();
        String set = null;
        if (peek().is(".")) {
            next();
            Token nameToken = peek();
            set = setName();
            if (set != null && !areaSets.contains(set)) {
                throw error(nameToken, tr("The set .{0} is not defined before this statement. Write {1} first; areas can only "
                        + "come from {2}.", set, "{{geocodeArea:...}}->." + set + ";", "{{geocodeArea:...}}"));
            }
        } else if (peek().is(":")) {
            throw error(a, tr("Areas by id ((area:...)) are not supported: Postpass has no Overpass areas. Use {0} with (area.a).",
                    "{{geocodeArea:...}}->.a;"));
        }
        if (!peek().is(")")) {
            throw error(peek(), tr("Expected ) after the area filter, found {0}.", peek().describe()));
        }
        next();
        return new Ast.AreaFilter(set, open.line(), open.column());
    }

    private static Set<Type> types(String word) {
        switch (word) {
        case "node":
            return EnumSet.of(Type.NODE);
        case "way":
            return EnumSet.of(Type.WAY);
        case "relation":
        case "rel":
            return EnumSet.of(Type.RELATION);
        case "nw":
            return EnumSet.of(Type.NODE, Type.WAY);
        case "nr":
            return EnumSet.of(Type.NODE, Type.RELATION);
        case "wr":
            return EnumSet.of(Type.WAY, Type.RELATION);
        default:
            return EnumSet.allOf(Type.class);
        }
    }

    // ------------------------------------------------------------------ filters

    private TagFilter tagFilter() {
        Token open = next();
        Token t = peek();
        TagFilter f;
        if (t.is("!")) {
            next();
            String key = text(tr("a key"));
            f = new TagFilter(FilterKind.NOT_HAS, key, null, false, open.line(), open.column());
        } else if (t.is("~")) {
            next();
            Token kt = peek();
            String keyRegex = text(tr("a key regular expression"));
            if (keyRegex.isEmpty()) {
                throw error(kt, tr("The key regular expression must not be empty."));
            }
            regex(kt, keyRegex);
            expect("~", tr("between the key and the value regular expression"));
            Token vt = peek();
            String valueRegex = text(tr("a value regular expression"));
            if (valueRegex.isEmpty()) {
                throw error(vt, tr("The value regular expression must not be empty; use \".\" to match any value."));
            }
            regex(vt, valueRegex);
            f = new TagFilter(FilterKind.KEY_REGEX, keyRegex, valueRegex, ignoreCase(), open.line(), open.column());
        } else {
            String key = text(tr("a key"));
            Token op = next();
            if (op.is("]")) {
                return new TagFilter(FilterKind.HAS, key, null, false, open.line(), open.column());
            }
            FilterKind kind;
            if (op.is("=")) {
                kind = FilterKind.EQ;
            } else if (op.is("!=")) {
                kind = FilterKind.NEQ;
            } else if (op.is("~")) {
                kind = FilterKind.REGEX;
            } else if (op.is("!~")) {
                kind = FilterKind.NOT_REGEX;
            } else {
                String hint = op.is(":") || op.is("-") || op.is(".")
                        ? " " + tr("Put keys and values that contain characters other than letters, digits and _ in quotes, "
                                + "for example \"addr:street\".") : "";
                throw error(op, tr("Expected =, !=, ~, !~ or ] after the key, found {0}.", op.describe()) + hint);
            }
            Token vt = peek();
            String value = text(tr("a value"));
            boolean ci = false;
            if (kind == FilterKind.REGEX || kind == FilterKind.NOT_REGEX) {
                regex(vt, value);
                ci = ignoreCase();
            } else if (peek().is(",")) {
                throw error(peek(), tr("The ,i flag is only allowed after a regular expression (~ or !~)."));
            }
            if (value.isEmpty() && kind != FilterKind.REGEX) {
                throw error(vt, tr("An empty value is not supported here: Overpass treats [k=\"\"] and [k!=\"\"] as no filter at "
                        + "all, and [k!~\"\"] as [k]. Use [k], [!k] or a regular expression such as [k~\"^$\"]."));
            }
            f = new TagFilter(kind, key, value, ci, open.line(), open.column());
        }
        expect("]", tr("to close the filter"));
        return f;
    }

    private void regex(Token at, String re) {
        try {
            RegexConverter.toPostgres(re);
        } catch (IllegalArgumentException e) {
            throw error(at, e.getMessage());
        }
    }

    private boolean ignoreCase() {
        if (!peek().is(",")) {
            return false;
        }
        next();
        Token i = next();
        if (!i.isWord("i")) {
            throw error(i, tr("Expected i after the comma, found {0}.", i.describe()));
        }
        return true;
    }

    /** A key or value: a quoted string, or a bare word or number. */
    private String text(String what) {
        Token t = next();
        if (t.kind() == Token.Kind.STRING) {
            return t.value();
        }
        if (t.isBare()) {
            return t.text();
        }
        if (t.kind() == Token.Kind.PLACEHOLDER) {
            throw unsupportedPlaceholder(t);
        }
        checkLeadingDot(t, peek());
        throw error(t, tr("Expected {0}, found {1}.", what, t.describe()));
    }

    private Bbox parenFilter() {
        Token open = next();
        Token a = peek();
        if (a.kind() == Token.Kind.PLACEHOLDER) {
            next();
            if (!"bbox".equals(a.value())) {
                throw unsupportedPlaceholder(a);
            }
            expect(")", tr("after {0}", "{{bbox}}"));
            return Bbox.area(a.line(), a.column());
        }
        if (a.kind() == Token.Kind.NUMBER) {
            if (!peek(1).is(",")) {
                throw error(a, tr("Id filters such as (123) or (id:...) are not supported."));
            }
            Bbox b = bbox4();
            expect(")", tr("after the bounding box"));
            return b;
        }
        if (a.kind() == Token.Kind.WORD) {
            switch (a.text()) {
            case "id":
                throw error(a, tr("Id filters such as (123) or (id:...) are not supported."));
            case "around":
                throw error(a, tr("(around:...) is not supported. Use a bounding box."));
            case "poly":
                throw error(a, tr("(poly:...) is not supported. Use a bounding box."));
            case "pivot":
                throw error(a, tr("(pivot) is not supported: Postpass has no Overpass areas."));
            case "newer":
            case "changed":
            case "user":
            case "uid":
            case "user_touched":
            case "uid_touched":
                throw error(a, tr("Filters on edits ({0}) are not supported: Postpass has no version history or user data.", a.text()));
            case "if":
                throw error(a, tr("(if:...) filters are not supported."));
            case "r":
            case "w":
            case "n":
            case "bn":
            case "bw":
            case "br":
            case "bwr":
                throw error(a, tr("Recursion filters such as (r), (w) or (bn) are not supported."));
            default:
                throw error(a, tr("The filter ({0}...) is not supported.", a.text()));
            }
        }
        if (a.is(".")) {
            checkLeadingDot(a, peek(1));
            throw error(a, tr("Named sets (.name) are not supported; only ._ is."));
        }
        throw error(open, tr("Expected a bounding box (south,west,north,east) or {0} after (, found {1}.", "{{bbox}}", a.describe()));
    }

    /** {@code south, west, north, east}, checked. */
    private Bbox bbox4() {
        Token first = peek();
        double[] v = new double[4];
        for (int k = 0; k < 4; k++) {
            if (k > 0) {
                expect(",", tr("between the bounding box coordinates"));
            }
            Token n = next();
            if (n.kind() != Token.Kind.NUMBER) {
                checkLeadingDot(n, peek());
                throw error(n, tr("Expected a number in the bounding box (south,west,north,east), found {0}.", n.describe()));
            }
            v[k] = Double.parseDouble(n.text());
        }
        double s = v[0];
        double w = v[1];
        double n = v[2];
        double e = v[3];
        if (s < -90 || s > 90 || n < -90 || n > 90 || w < -180 || w > 180 || e < -180 || e > 180) {
            throw error(first, tr("The bounding box is out of range: latitudes go from -90 to 90, longitudes from -180 to 180 "
                    + "(the order is south,west,north,east)."));
        }
        if (s > n) {
            throw error(first, tr("The bounding box has its south above its north (the order is south,west,north,east)."));
        }
        if (w > e) {
            throw error(first, tr("The bounding box crosses the 180th meridian (west is greater than east). "
                    + "That is not supported; use two statements, one on each side."));
        }
        return new Bbox(s, w, n, e, false, first.line(), first.column());
    }

    /** Refuses {@code .5} (a dot directly followed by digits) with a message about the number, not about named sets. */
    private static void checkLeadingDot(Token dot, Token after) {
        if (dot.is(".") && after.kind() == Token.Kind.NUMBER && !after.text().startsWith("-")
                && after.line() == dot.line() && after.column() == dot.column() + 1) {
            throw error(dot, tr("The number .{0} is not accepted: write it with a digit before the point, as 0.{0}.", after.text()));
        }
    }

    private static OverpassQlException unsupportedPlaceholder(Token t) {
        String name = t.value();
        if (t.text().startsWith(GEOCODE_AREA)) {
            return error(t, tr("{0} stands for an area statement of its own. Write {1} before the query and filter with (area.a).",
                    "{{geocodeArea:...}}", "{{geocodeArea:...}}->.a;"));
        }
        if (name.startsWith("geocodeArea:")) {
            return error(t, tr("Write {0} with nothing between the opening braces and geocodeArea; JOSM and Overpass Turbo do not "
                    + "recognise {1} either.", "{{geocodeArea:...}}", t.text()));
        }
        if (name.startsWith("geocode") || name.startsWith("nominatim")) {
            return error(t, tr("{0} is not supported; of the geocoding placeholders only {1} is (with (area.a)). Use it, {2} "
                    + "or a bounding box.", t.text(), "{{geocodeArea:...}}", "{{bbox}}"));
        }
        if (name.startsWith("data:")) {
            return error(t, tr("An Overpass Turbo {0} line is not supported in an Overpass QL query; remove it.", "{{data:...}}"));
        }
        return error(t, tr("Unknown placeholder {0}; only {1} is supported in Overpass QL.", t.text(), "{{bbox}}"));
    }

    // ------------------------------------------------------------------ canonical text (labels)

    private static String num(double d) {
        String s = Double.toString(d);
        return s.endsWith(".0") ? s.substring(0, s.length() - 2) : s;
    }

    private static String quote(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    static String canonical(TagFilter f) {
        String ci = f.ignoreCase() ? ",i" : "";
        switch (f.kind()) {
        case HAS:
            return "[" + quote(f.key()) + "]";
        case NOT_HAS:
            return "[!" + quote(f.key()) + "]";
        case EQ:
            return "[" + quote(f.key()) + "=" + quote(f.value()) + "]";
        case NEQ:
            return "[" + quote(f.key()) + "!=" + quote(f.value()) + "]";
        case REGEX:
            return "[" + quote(f.key()) + "~" + quote(f.value()) + ci + "]";
        case NOT_REGEX:
            return "[" + quote(f.key()) + "!~" + quote(f.value()) + ci + "]";
        default:
            return "[~" + quote(f.key()) + "~" + quote(f.value()) + ci + "]";
        }
    }
}
