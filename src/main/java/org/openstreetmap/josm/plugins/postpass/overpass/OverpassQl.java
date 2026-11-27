// SPDX-License-Identifier: MIT
package org.openstreetmap.josm.plugins.postpass.overpass;

import static org.openstreetmap.josm.tools.I18n.tr;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Function;
import java.util.regex.Pattern;

import org.openstreetmap.josm.data.Bounds;
import org.openstreetmap.josm.plugins.postpass.query.BboxPlaceholders;

/**
 * The Overpass QL subset: parse a query and translate it to Postpass SQL that returns the
 * {@code (osm_type, osm_id)} of the objects Overpass would match (README, "Overpass QL").
 * Pure: no Swing, no network. {@code {{bbox}}} is left in the SQL for
 * {@code BboxPlaceholders} to fill in from the download area, as for SQL queries. The areas of
 * {@code {{geocodeArea:...}}} are looked up by the caller (on the worker thread, see
 * {@code geocode.AreaLookup}) and passed in; without them the SQL shows {@code ?} in their place.
 */
public final class OverpassQl {
    private static final Pattern LINE_BREAK = Pattern.compile("\\R");

    /**
     * Margin added around an area's bounding box, in degrees: more than the 7-decimal rounding,
     * and room for a small edit of the boundary between the lookup and the query (Postpass's
     * backends are updated independently).
     */
    static final double BOX_MARGIN = 0.0001;

    private OverpassQl() {
    }

    /**
     * A translated query.
     *
     * @param sql the SQL, starting with a {@code -- label} line; may contain {@code {{bbox}}}
     * @param label the layer label (one line)
     * @param areas the search texts of the {@code {{geocodeArea:...}}} areas the query uses, in order
     * @param complete false when an area was not looked up: the SQL then shows {@code ?} for it and
     *        must not be sent
     */
    public record Translation(String sql, String label, List<String> areas, boolean complete) {
        /** A translation of a query without areas. */
        public Translation(String sql, String label) {
            this(sql, label, List.of(), true);
        }
    }

    /**
     * The area a {@code {{geocodeArea:...}}} search found: a way or relation with a polygon in
     * Postpass, and that polygon's bounding box.
     *
     * @param type {@code 'W'} or {@code 'R'}
     * @param id the way or relation id
     * @param west the polygon's least longitude
     * @param south the least latitude
     * @param east the greatest longitude
     * @param north the greatest latitude
     */
    public record Area(char type, long id, double west, double south, double east, double north) {
        /** Checks the type, the id and the box. */
        public Area {
            if (type != 'W' && type != 'R') {
                throw new IllegalArgumentException("area type " + type);
            }
            if (id <= 0 || !(west <= east) || !(south <= north)) {
                throw new IllegalArgumentException("area " + type + id);
            }
        }

        /** The box with {@link #BOX_MARGIN} around it, as the SQL of {@code {{bbox}}}. */
        String box() {
            return BboxPlaceholders.box(new Bounds(Math.max(-90, south - BOX_MARGIN), Math.max(-180, west - BOX_MARGIN),
                    Math.min(90, north + BOX_MARGIN), Math.min(180, east + BOX_MARGIN), false));
        }
    }

    /**
     * The translation, with the areas not looked up ({@code ?} in the SQL).
     *
     * @param query the Overpass QL query as typed, a Turbo or Ultra header already stripped or
     *        (so that error positions match the editor) blanked out with
     *        {@code QueryText.blankHeader}
     * @return the SQL and the label
     * @throws OverpassQlException (an {@link IllegalArgumentException}) with a message for the
     *         user, naming line and column, when the query is not valid or not in the subset
     */
    public static Translation translate(String query) {
        return translate(query, name -> null);
    }

    /**
     * The translation.
     *
     * @param query as for {@link #translate(String)}
     * @param areas the looked-up area for a {@code {{geocodeArea:...}}} search text, or null when
     *        it has not been looked up
     * @return the SQL, the label and the areas used
     * @throws OverpassQlException as for {@link #translate(String)}
     */
    public static Translation translate(String query, Function<String, Area> areas) {
        List<String> comments = new ArrayList<>();
        List<Token> tokens = Lexer.tokenize(query, comments);
        if (tokens.stream().allMatch(t -> t.kind() == Token.Kind.EOF || t.is(";"))) {
            // Only whitespace, comments (Overpass QL's: // and non-nesting /* */) and semicolons.
            throw new IllegalArgumentException(tr("The query is empty."));
        }
        Ast.Program program = Parser.parse(tokens);
        Translator.Delivered delivered = Translator.evaluate(program);
        String label = label(comments, delivered.queries());
        List<String> names = Collections.unmodifiableList(delivered.areaNames());
        boolean complete = names.stream().allMatch(n -> areas.apply(n) != null);
        return new Translation(Translator.sql(delivered, program.globalBbox(), label, areas), label, names, complete);
    }

    /**
     * The first {@code //} comment on a line of its own (a real comment: not text inside a
     * string or a block comment), or else the printed query statements in canonical form, joined
     * by {@code "; "}. Control characters become spaces and {@code {{}/{@code }}} are broken up,
     * so the label is one harmless line.
     *
     * @param comments the comments alone on their line, from {@link Lexer#tokenize(String, List)}
     */
    static String label(List<String> comments, List<Ast.Query> queries) {
        String text = null;
        for (String comment : comments) {
            String c = LINE_BREAK.split(comment, 2)[0].replaceFirst("^/+", "").strip();
            if (!c.isEmpty()) {
                text = c;
                break;
            }
        }
        if (text == null) {
            List<String> parts = new ArrayList<>();
            for (Ast.Query q : queries) {
                parts.add(q.text());
            }
            text = String.join("; ", parts);
        }
        return oneLine(text.replace("({{bbox}})", "(bbox)"));
    }

    /** {@code text} as one harmless line: control characters become spaces, {@code {{} and {@code }}} are broken up. */
    static String oneLine(String text) {
        StringBuilder sb = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            sb.append(Character.isISOControl(c) || c == ' ' || c == ' ' ? ' ' : c);
        }
        String one = sb.toString();
        while (one.contains("{{") || one.contains("}}")) {
            one = one.replace("{{", "{ {").replace("}}", "} }");
        }
        return one.strip();
    }
}
