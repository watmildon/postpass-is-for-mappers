// SPDX-License-Identifier: MIT
package org.openstreetmap.josm.plugins.postpass.task;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.openstreetmap.josm.data.osm.OsmPrimitiveType;
import org.openstreetmap.josm.data.osm.PrimitiveId;

/**
 * Which OSM API fetches a download makes, in which order and with which flags (PLAN.md D16).
 * JOSM's {@code DownloadPrimitivesWithReferrersTask} applies its referrer and full-relation flags
 * to every id it is given, but the tab's "Download referrers" and "Download relation members" are
 * meant for the query's result only. The cases:
 * <ol>
 * <li>"Download parent relations" off, or "Download referrers" on: one {@link Kind#OBJECTS}
 * fetch of the results with the tab's flags. (Referrers already bring every direct parent
 * relation, without members, so the Postpass parent lookup is skipped.)</li>
 * <li>Otherwise, parents found through Postpass (minus any that are results):
 * <ul>
 * <li>"Download relation members" off: they join the {@link Kind#OBJECTS} fetch (no members);</li>
 * <li>on: a separate {@link Kind#PARENTS} fetch without members after it.</li>
 * </ul>
 * Postpass cannot look up parents of relations, so result relations get a
 * {@link Kind#RELATION_PARENTS} step (JOSM's referrer download, which for a relation only asks
 * {@code /relation/{id}/relations}), up to {@link #MAX_RELATION_REFERRERS}; above that it is
 * skipped and the user told.</li>
 * </ol>
 * Every step after the first goes into the layer that holds the results, decided after the first
 * fetch ({@link RefetchLauncher#layerHoldingResults}).
 */
public final class FetchPlan {
    /** Most result relations whose parents are fetched one OSM API request each. */
    public static final int MAX_RELATION_REFERRERS = 50;

    /** What a step does. */
    public enum Kind {
        /** The first fetch: {@code DownloadPrimitivesWithReferrersTask} with the given flags. */
        OBJECTS,
        /** Parent relations without members: {@code DownloadPrimitivesTask} into the results' layer. */
        PARENTS,
        /** Parent relations of result relations: {@code DownloadReferrersTask} into the results' layer. */
        RELATION_PARENTS
    }

    /** One step: these ids, these flags. */
    public static final class Step {
        private final Kind kind;
        private final List<PrimitiveId> ids;
        private final boolean referrers;
        private final boolean full;

        Step(Kind kind, List<PrimitiveId> ids, boolean referrers, boolean full) {
            this.kind = kind;
            this.ids = Collections.unmodifiableList(new ArrayList<>(ids));
            this.referrers = referrers;
            this.full = full;
        }

        public Kind getKind() {
            return kind;
        }

        public List<PrimitiveId> getIds() {
            return ids;
        }

        /** Only for {@link Kind#OBJECTS}. */
        public boolean isReferrers() {
            return referrers;
        }

        /** Relations fetched with all their members. */
        public boolean isFull() {
            return full;
        }

        @Override
        public String toString() {
            return kind + "" + ids + (referrers ? " referrers" : "") + (full ? " full" : "");
        }
    }

    private final List<Step> steps;
    private final int skippedRelationParents;

    private FetchPlan(List<Step> steps, int skippedRelationParents) {
        this.steps = Collections.unmodifiableList(steps);
        this.skippedRelationParents = skippedRelationParents;
    }

    /** The steps in order; the first is always {@link Kind#OBJECTS} with every result. */
    public List<Step> getSteps() {
        return steps;
    }

    /** The step of a kind, or null. */
    public Step step(Kind kind) {
        return steps.stream().filter(s -> s.kind == kind).findFirst().orElse(null);
    }

    /**
     * How many result relations did not get their parents fetched because there were more than
     * {@link #MAX_RELATION_REFERRERS}; 0 when nothing was skipped.
     */
    public int getSkippedRelationParents() {
        return skippedRelationParents;
    }

    /** True when the Postpass parent lookup is worth running for these choices. */
    public static boolean wantsParentLookup(boolean parentRelations, boolean referrers) {
        return parentRelations && !referrers;
    }

    /**
     * @param results the query's objects
     * @param parents parent relations found through Postpass (empty when not looked up)
     * @param parentRelations the "Download parent relations" choice
     * @param referrers the "Download referrers" choice
     * @param full the "Download relation members" choice
     * @return the plan
     */
    public static FetchPlan plan(List<PrimitiveId> results, List<PrimitiveId> parents, boolean parentRelations,
            boolean referrers, boolean full) {
        Set<PrimitiveId> resultSet = new LinkedHashSet<>(results);
        List<Step> steps = new ArrayList<>();
        if (!wantsParentLookup(parentRelations, referrers)) {
            steps.add(new Step(Kind.OBJECTS, new ArrayList<>(resultSet), referrers, full));
            return new FetchPlan(steps, 0);
        }
        List<PrimitiveId> extra = new ArrayList<>();
        for (PrimitiveId p : new LinkedHashSet<>(parents)) {
            if (!resultSet.contains(p)) {
                extra.add(p);
            }
        }
        if (full || extra.isEmpty()) {
            steps.add(new Step(Kind.OBJECTS, new ArrayList<>(resultSet), false, full));
            if (!extra.isEmpty()) {
                steps.add(new Step(Kind.PARENTS, extra, false, false));
            }
        } else {
            List<PrimitiveId> all = new ArrayList<>(resultSet);
            all.addAll(extra);
            steps.add(new Step(Kind.OBJECTS, all, false, false));
        }
        List<PrimitiveId> relations = new ArrayList<>();
        for (PrimitiveId id : resultSet) {
            if (id.getType() == OsmPrimitiveType.RELATION) {
                relations.add(id);
            }
        }
        int skipped = 0;
        if (relations.size() > MAX_RELATION_REFERRERS) {
            skipped = relations.size();
        } else if (!relations.isEmpty()) {
            steps.add(new Step(Kind.RELATION_PARENTS, relations, false, false));
        }
        return new FetchPlan(steps, skipped);
    }
}
