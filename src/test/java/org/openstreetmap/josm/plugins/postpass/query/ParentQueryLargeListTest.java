// SPDX-License-Identifier: MIT
package org.openstreetmap.josm.plugins.postpass.query;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;
import org.openstreetmap.josm.data.osm.OsmPrimitiveType;
import org.openstreetmap.josm.data.osm.PrimitiveId;
import org.openstreetmap.josm.data.osm.SimplePrimitiveId;

/**
 * The parent query's shape for any id list (PLAN.md S3): always the sub-select form, always two
 * branches (nodes and ways, a single type's list in two halves, or a single id twice), so that
 * Postgres keeps the member index and a relation comes back at most twice.
 */
class ParentQueryLargeListTest {
    private static final String HEAD = "SELECT 'R' AS osm_type, id AS osm_id FROM planet_osm_rels"
            + " WHERE planet_osm_member_ids(members, '";
    private static final Pattern BRANCH = Pattern.compile(
            "^SELECT 'R' AS osm_type, id AS osm_id FROM planet_osm_rels WHERE planet_osm_member_ids\\(members, '([NW])'::character\\(1\\)\\)"
                    + " && (\\(SELECT ARRAY\\[([0-9,]+)\\]::bigint\\[\\]\\)|ARRAY\\[([0-9,]+)\\]::bigint\\[\\])$");

    /** One parsed branch: member type, sub-select or literal, ids. */
    private record Branch(String type, boolean subSelect, List<Long> ids) {
    }

    private static List<PrimitiveId> of(OsmPrimitiveType type, long first, int count) {
        List<PrimitiveId> ids = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            ids.add(new SimplePrimitiveId(first + i, type));
        }
        return ids;
    }

    private static List<PrimitiveId> nodes(int count) {
        return of(OsmPrimitiveType.NODE, 1_000_000_000L, count);
    }

    private static List<PrimitiveId> ways(int count) {
        return of(OsmPrimitiveType.WAY, 4_000_000L, count);
    }

    private static List<PrimitiveId> concat(List<PrimitiveId> a, List<PrimitiveId> b) {
        List<PrimitiveId> all = new ArrayList<>(a);
        all.addAll(b);
        return all;
    }

    /** The branches of a built query, checked to be well-formed, and the LIMIT line. */
    private static List<Branch> branches(String sql, long expectedLimit) {
        assertTrue(sql.endsWith("\nLIMIT " + expectedLimit), sql.substring(sql.lastIndexOf('\n')));
        String body = sql.substring(0, sql.lastIndexOf("\nLIMIT "));
        List<Branch> result = new ArrayList<>();
        for (String part : body.split("\nUNION ALL\n", -1)) {
            Matcher m = BRANCH.matcher(part);
            assertTrue(m.matches(), part.length() > 300 ? part.substring(0, 300) : part);
            boolean sub = m.group(3) != null;
            String list = sub ? m.group(3) : m.group(4);
            result.add(new Branch(m.group(1), sub,
                    Arrays.stream(list.split(",")).map(Long::valueOf).collect(Collectors.toList())));
        }
        return result;
    }

    private static List<Long> idsOf(List<PrimitiveId> ids) {
        return ids.stream().map(PrimitiveId::getUniqueId).collect(Collectors.toList());
    }

    /** The Q06 case: 686 building ways and no nodes, which used to be one branch and a sequential scan. */
    @Test
    void wayOnlyListIsSplitIntoTwoSubSelects() {
        List<PrimitiveId> ids = ways(686);
        List<Branch> b = branches(ParentQuery.build(ids, 10_000), 20_002);
        assertEquals(2, b.size(), "two branches, so the LIMIT cannot pull one onto a sequential scan");
        assertTrue(b.stream().allMatch(x -> "W".equals(x.type()) && x.subSelect()));
        assertEquals(343, b.get(0).ids().size());
        assertEquals(343, b.get(1).ids().size());
        List<Long> joined = new ArrayList<>(b.get(0).ids());
        joined.addAll(b.get(1).ids());
        assertEquals(idsOf(ids), joined, "every id once, in answer order");
    }

    @Test
    void nodeOnlyListIsSplitToo() {
        List<Branch> b = branches(ParentQuery.build(nodes(3), 10_000), 20_002);
        assertEquals(List.of("N", "N"), b.stream().map(Branch::type).collect(Collectors.toList()));
        assertEquals(List.of(2, 1), b.stream().map(x -> x.ids().size()).collect(Collectors.toList()), "odd count: the first half is larger");
        assertTrue(b.get(0).subSelect() && b.get(1).subSelect());
    }

    /** Exact SQL for the smallest split: two ids of one type. */
    @Test
    void exactSqlForTwoWays() {
        assertEquals(HEAD + "W'::character(1)) && (SELECT ARRAY[7]::bigint[])\n"
                + "UNION ALL\n"
                + HEAD + "W'::character(1)) && (SELECT ARRAY[9]::bigint[])\n"
                + "LIMIT 20002",
                ParentQuery.build(List.of(new SimplePrimitiveId(7, OsmPrimitiveType.WAY),
                        new SimplePrimitiveId(9, OsmPrimitiveType.WAY), new SimplePrimitiveId(7, OsmPrimitiveType.WAY)), 10_000));
    }

    /** Exact SQL for a long mixed list: one sub-select branch per type, nodes first. */
    @Test
    void longMixedListUsesOneSubSelectPerType() {
        List<PrimitiveId> ids = concat(ways(1_001), nodes(2));
        String sql = ParentQuery.build(ids, 10_000);
        List<Branch> b = branches(sql, 20_002);
        assertEquals(List.of("N", "W"), b.stream().map(Branch::type).collect(Collectors.toList()));
        assertTrue(b.get(0).subSelect() && b.get(1).subSelect());
        assertEquals(List.of(1_000_000_000L, 1_000_000_001L), b.get(0).ids());
        assertEquals(1_001, b.get(1).ids().size());
        assertTrue(sql.startsWith(HEAD + "N'::character(1)) && (SELECT ARRAY[1000000000,1000000001]::bigint[])\nUNION ALL\n"), sql.substring(0, 200));
    }

    /** Exact SQL for the smallest mixed list: one node and one way, one branch each. */
    @Test
    void exactSqlForOneNodeAndOneWay() {
        assertEquals(HEAD + "N'::character(1)) && (SELECT ARRAY[5]::bigint[])\n"
                + "UNION ALL\n"
                + HEAD + "W'::character(1)) && (SELECT ARRAY[7]::bigint[])\n"
                + "LIMIT 4",
                ParentQuery.build(List.of(new SimplePrimitiveId(7, OsmPrimitiveType.WAY),
                        new SimplePrimitiveId(5, OsmPrimitiveType.NODE)), 1));
    }

    /** Short and long, mixed or not: every list goes out in the sub-select form; with both types, per type, not split. */
    @Test
    void everyListUsesTheSubSelectForm() {
        int[][] mixes = {{1, 0}, {0, 1}, {1, 1}, {2, 0}, {0, 2}, {3, 30}, {208, 700}, {1_000, 1_000}, {1_000, 1_001}};
        for (int[] mix : mixes) {
            List<Branch> b = branches(ParentQuery.build(concat(nodes(mix[0]), ways(mix[1])), 10_000), 20_002);
            assertTrue(b.stream().allMatch(Branch::subSelect), mix[0] + " nodes, " + mix[1] + " ways");
            if (mix[0] > 0 && mix[1] > 0) {
                assertEquals(List.of(mix[0], mix[1]), b.stream().map(x -> x.ids().size()).collect(Collectors.toList()),
                        "per type, not split");
            }
        }
        assertFalse(ParentQuery.build(concat(nodes(1), ways(1)), 1).contains("&& ARRAY["), "no literal array, even under LIMIT 4");
    }

    /** Duplicates are dropped: only distinct ids are sent. */
    @Test
    void duplicatesAreSentOnce() {
        List<PrimitiveId> ids = concat(concat(nodes(1), ways(1_000)), ways(1_000));
        List<Branch> b = branches(ParentQuery.build(ids, 10_000), 20_002);
        assertTrue(b.stream().allMatch(Branch::subSelect));
        assertEquals(1_000, b.get(1).ids().size());
    }

    /**
     * Near the cap (10,000 ids, half nodes, half ways): still exactly two branches, so a relation
     * comes back at most twice and "more than max distinct relations" stays exact with
     * {@code LIMIT 2 * (max + 1)}; and the form-encoded request stays small (about 130 KB
     * against Postpass's 10 MB form limit, PLAN.md S3).
     */
    @Test
    void tenThousandIdsStayTwoBranchesAndSmall() {
        String sql = ParentQuery.build(concat(nodes(5_000), ways(5_000)), 10_000);
        List<Branch> b = branches(sql, 20_002);
        assertEquals(2, b.size());
        assertEquals(5_000, b.get(0).ids().size());
        assertEquals(5_000, b.get(1).ids().size());
        int body = ("data=" + URLEncoder.encode(sql, StandardCharsets.UTF_8) + "&options%5Bgeojson%5D=false").length();
        assertTrue(body < 200_000, "request body " + body + " bytes");
    }

    /**
     * Whatever the mix, exactly two sub-select branches (the cap's exactness depends on there being
     * no more than two): every id is sent in exactly one of them, except a single id, which is sent
     * in both.
     */
    @Test
    void alwaysExactlyTwoBranches() {
        int[] sizes = {0, 1, 2, 3, 30, 60, 999, 1000, 1001, 1500, 5000};
        for (int n : sizes) {
            for (int w : sizes) {
                String sql = ParentQuery.build(concat(nodes(n), ways(w)), 50);
                if (n + w == 0) {
                    continue;
                }
                List<Branch> b = branches(sql, 102);
                String mix = n + " nodes, " + w + " ways";
                assertEquals(2, b.size(), mix);
                assertTrue(b.stream().allMatch(Branch::subSelect), mix);
                if (n + w == 1) {
                    assertEquals(b.get(0), b.get(1), mix + ": the single id in both branches");
                    assertEquals(1, b.get(0).ids().size(), mix);
                } else {
                    assertEquals(n + w, b.stream().mapToInt(x -> x.ids().size()).sum(), mix);
                    List<Long> all = new ArrayList<>(b.get(0).ids());
                    all.addAll(b.get(1).ids());
                    assertEquals(n + w, all.stream().distinct().count(), mix + ": no id in both branches");
                }
            }
        }
    }
}
