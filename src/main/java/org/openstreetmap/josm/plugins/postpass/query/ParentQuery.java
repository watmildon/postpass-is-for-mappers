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
 * duplicates are removed when reading. A relation comes back at most once per branch, so at most
 * twice; the {@code LIMIT} is {@code 2 * (max + 1)} rows, and "more than {@code max} distinct
 * relations" is then exact: a cut-off answer always holds more than {@code max} of them.
 */
public final class ParentQuery {
    /** One branch per member type; {@code %s} are the member type letter and the id list. */
    private static final String BRANCH = "SELECT 'R' AS osm_type, id AS osm_id FROM planet_osm_rels"
            + " WHERE planet_osm_member_ids(members, '%s'::character(1)) && ARRAY[%s]::bigint[]";
    private static final String UNION = "\nUNION ALL\n";
    /** Member types that can be looked up with an index. */
    private static final OsmPrimitiveType[] INDEXED = {OsmPrimitiveType.NODE, OsmPrimitiveType.WAY};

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
        List<String> branches = new ArrayList<>();
        for (OsmPrimitiveType type : INDEXED) {
            Set<Long> ofType = new LinkedHashSet<>();
            for (PrimitiveId id : ids) {
                if (id.getType() == type && id.getUniqueId() > 0) {
                    ofType.add(id.getUniqueId());
                }
            }
            if (!ofType.isEmpty()) {
                StringBuilder list = new StringBuilder();
                for (Long id : ofType) {
                    if (list.length() > 0) {
                        list.append(',');
                    }
                    list.append(id);
                }
                branches.add(String.format(BRANCH, type == OsmPrimitiveType.NODE ? "N" : "W", list));
            }
        }
        if (branches.isEmpty()) {
            return null;
        }
        return String.join(UNION, branches) + "\nLIMIT " + 2 * ((long) max + 1);
    }
}
