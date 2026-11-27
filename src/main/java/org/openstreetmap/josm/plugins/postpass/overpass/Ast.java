// SPDX-License-Identifier: MIT
package org.openstreetmap.josm.plugins.postpass.overpass;

import java.util.List;
import java.util.Set;

/** The parsed Overpass QL subset (see {@link Parser}). Immutable records. */
final class Ast {
    private Ast() {
    }

    /** OSM object types a query statement selects. */
    enum Type {
        NODE, WAY, RELATION
    }

    /**
     * A bounding box: four coordinates, or the download area ({@code {{bbox}}}).
     *
     * @param s south
     * @param w west
     * @param n north
     * @param e east
     * @param downloadArea true for {@code {{bbox}}} (the coordinates are then unused)
     */
    record Bbox(double s, double w, double n, double e, boolean downloadArea, int line, int column) {
        static Bbox area(int line, int column) {
            return new Bbox(0, 0, 0, 0, true, line, column);
        }

        /** A key for grouping statements with the same box. */
        String key() {
            return downloadArea ? "{{bbox}}" : s + "," + w + "," + n + "," + e;
        }
    }

    /** The tag filters of the subset. */
    enum FilterKind {
        /** {@code [k]} */
        HAS,
        /** {@code [!k]} */
        NOT_HAS,
        /** {@code [k=v]} */
        EQ,
        /** {@code [k!=v]}: also matches objects without k */
        NEQ,
        /** {@code [k~re]} */
        REGEX,
        /** {@code [k!~re]}: also matches objects without k */
        NOT_REGEX,
        /** {@code [~kre~vre]}: some tag whose key matches kre has a value matching vre */
        KEY_REGEX;

        /** True when every object this filter matches has the key (or, for KEY_REGEX, some tag). */
        boolean impliesKey() {
            return this == HAS || this == EQ || this == REGEX || this == KEY_REGEX;
        }
    }

    /**
     * One {@code [...]} filter.
     *
     * @param key the key, or for {@link FilterKind#KEY_REGEX} the key regex
     * @param value the value or value regex; null for HAS and NOT_HAS
     * @param ignoreCase the {@code ,i} flag of a regex
     */
    record TagFilter(FilterKind kind, String key, String value, boolean ignoreCase, int line, int column) {
    }

    /** A statement of the subset. */
    sealed interface Statement permits Query, Union, Out, RecurseDown, Item, GeocodeArea {
        int line();

        int column();
    }

    /**
     * An area filter on a query statement: {@code (area.name)}, or {@code (area)} for the areas in
     * the default set {@code _}.
     *
     * @param set the set name, or null for {@code (area)}
     */
    record AreaFilter(String set, int line, int column) {
    }

    /**
     * A query statement such as {@code nwr["amenity"="cafe"](49.0,8.3,49.1,8.5)}.
     *
     * @param types the object types, in N, W, R order
     * @param filters the tag filters, in the order written
     * @param bbox the statement's own bbox, or null
     * @param area the statement's area filter, or null
     * @param text the statement in canonical form, for labels
     */
    record Query(Set<Type> types, List<TagFilter> filters, Bbox bbox, AreaFilter area, String text, int line, int column)
            implements Statement {
        /** A query statement without an area filter. */
        Query(Set<Type> types, List<TagFilter> filters, Bbox bbox, String text, int line, int column) {
            this(types, filters, bbox, null, text, line, column);
        }
    }

    /**
     * {@code {{geocodeArea:name}};} or {@code {{geocodeArea:name}}->.set;}: the area of the way or
     * relation a Nominatim search for {@code name} finds, as in Overpass Turbo and JOSM's own
     * Overpass download.
     *
     * @param name the search text exactly as written between {@code geocodeArea:} and {@code }}}
     *        (quotes and spaces included), which is what JOSM sends to Nominatim
     * @param set the set it is written to, or null for the default set {@code _}
     */
    record GeocodeArea(String name, String set, int line, int column) implements Statement {
    }

    /** {@code ( stmt; stmt; ... );} */
    record Union(List<Statement> members, int line, int column) implements Statement {
    }

    /** {@code out ...;} with modifiers that do not change which objects are printed. */
    record Out(int line, int column) implements Statement {
    }

    /** {@code >;} */
    record RecurseDown(int line, int column) implements Statement {
    }

    /** {@code ._;} */
    record Item(int line, int column) implements Statement {
    }

    /**
     * A whole query.
     *
     * @param globalBbox the {@code [bbox:...]} setting, or null
     * @param statements the statements in order
     */
    record Program(Bbox globalBbox, List<Statement> statements) {
    }
}
