// SPDX-License-Identifier: MIT
package org.openstreetmap.josm.plugins.postpass.query;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.openstreetmap.josm.data.osm.OsmPrimitiveType;
import org.openstreetmap.josm.data.osm.PrimitiveId;

/**
 * The query for the relations that contain any of the found objects (their direct parents).
 * The only schema-specific SQL in the plugin: it uses the osm2pgsql middle table
 * {@code planet_osm_rels} and its GIN indexes on {@code planet_osm_member_ids(members, 'N')} and
 * {@code (members, 'W')}, as on the public Postpass (checked in spike S2, PLAN.md section 8).
 * Another schema means changing this class only.
 *
 * Relations are not looked up as members: the public server has no index for relation members of
 * relations, and that lookup is a scan of every relation (slow queue). So this finds parents of
 * the nodes and ways among the results; parents of result relations come from the OSM API
 * instead (see {@code FetchPlan}).
 *
 * The answer rows have the same shape as the id query's ({@code osm_type}, {@code osm_id}), so
 * {@code IdResultReader} reads them. There is no {@code DISTINCT}: it would make the server read
 * every match before the {@code LIMIT}, and Postpass would put the query in its slow queue;
 * duplicates are removed when reading. The query has exactly two {@code UNION ALL} branches, and
 * each branch reads {@code planet_osm_rels} once with a filter (no join), so a relation comes back
 * at most once per branch, so at most twice; the {@code LIMIT} is {@code 2 * (max + 1)} rows, and
 * "more than {@code max} distinct relations" is then exact: a cut-off answer always holds more
 * than {@code max} of them.
 *
 * <p><b>Keeping Postgres on the index</b> (PLAN.md, S3 findings).
 * Postgres has no statistics for the ids in the list, so with a literal {@code ARRAY[...]} it
 * gives every element a default share of the relations and estimates that a long list matches
 * nearly all of them (686 way ids: 14.15 million of 14.15 million rows). Directly under the
 * {@code LIMIT}, a sequential scan that "finds" 20,002 matches after a tiny part of the table then
 * looks cheapest, but the real matches are few, so it reads every relation (more than five
 * minutes); at a low {@code LIMIT} that happens even with one id.
 *
 * So every list, whatever its length, is sent as a <b>sub-select</b>,
 * {@code && (SELECT ARRAY[...]::bigint[])}: the array is then a parameter at planning time, so the
 * estimate no longer depends on the list (about 155,000 rows, one index search), and the plan is
 * the index for any length. And there are always <b>two branches</b>, each planned for full
 * retrieval under the {@code UNION ALL}, so the {@code LIMIT} cannot pull a branch onto a
 * sequential scan (one sub-select branch was seen to do so at {@code LIMIT 4}):
 * <ul>
 * <li>nodes and ways both present: one branch per member type;</li>
 * <li>one member type with two or more ids: its list in two halves, each id in one of them;</li>
 * <li>a single id: the same id in both branches. A relation containing it then comes back twice,
 * which the {@code LIMIT} already allows for.</li>
 * </ul>
 */
public final class ParentQuery {
    /** One branch; {@code %s} are the member type letter and the comma-separated id list. */
    private static final String BRANCH = "SELECT 'R' AS osm_type, id AS osm_id FROM planet_osm_rels"
            + " WHERE planet_osm_member_ids(members, '%s'::character(1)) && (SELECT ARRAY[%s]::bigint[])";
    private static final String UNION = "\nUNION ALL\n";

    private ParentQuery() {
    }

    /**
     * The parent query for the found objects.
     *
     * @param ids the found objects, in answer order (kept per type, duplicates dropped)
     * @param max the refetch maximum; the query asks for at most {@code 2 * (max + 1)} rows
     * @return the SQL, or null when there is no node or way to look up
     */
    public static String build(Collection<? extends PrimitiveId> ids, int max) {
        List<Long> nodes = idsOf(ids, OsmPrimitiveType.NODE);
        List<Long> ways = idsOf(ids, OsmPrimitiveType.WAY);
        if (nodes.isEmpty() && ways.isEmpty()) {
            return null;
        }
        String first;
        String second;
        if (!nodes.isEmpty() && !ways.isEmpty()) {
            first = branch("N", nodes);
            second = branch("W", ways);
        } else {
            String letter = nodes.isEmpty() ? "W" : "N";
            List<Long> list = nodes.isEmpty() ? ways : nodes;
            if (list.size() == 1) {
                // Cannot be split: the same id in both branches keeps the two-branch plan.
                first = branch(letter, list);
                second = first;
            } else {
                int half = (list.size() + 1) / 2;
                first = branch(letter, list.subList(0, half));
                second = branch(letter, list.subList(half, list.size()));
            }
        }
        return first + UNION + second + "\nLIMIT " + 2 * ((long) max + 1);
    }

    private static List<Long> idsOf(Collection<? extends PrimitiveId> ids, OsmPrimitiveType type) {
        Set<Long> ofType = new LinkedHashSet<>();
        for (PrimitiveId id : ids) {
            if (id.getType() == type && id.getUniqueId() > 0) {
                ofType.add(id.getUniqueId());
            }
        }
        return new ArrayList<>(ofType);
    }

    private static String branch(String letter, List<Long> ids) {
        StringBuilder list = new StringBuilder();
        for (Long id : ids) {
            if (list.length() > 0) {
                list.append(',');
            }
            list.append(id);
        }
        return String.format(BRANCH, letter, list);
    }
}
