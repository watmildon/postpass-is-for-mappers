// SPDX-License-Identifier: MIT
package org.openstreetmap.josm.plugins.postpass.task;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.openstreetmap.josm.data.osm.OsmPrimitiveType;
import org.openstreetmap.josm.data.osm.PrimitiveId;
import org.openstreetmap.josm.data.osm.SimplePrimitiveId;
import org.openstreetmap.josm.plugins.postpass.JosmTestSetup;
import org.openstreetmap.josm.plugins.postpass.task.FetchPlan.Kind;

/** Which ids are fetched how: results with the tab's choices, parents without, relation parents by referrers. */
class FetchPlanTest {
    // OsmPrimitiveType's static initialiser needs JOSM's preferences; without them the class fails
    // to load and every later test in the same JVM that touches it fails too. The constants below are
    // built while this class initialises, before any extension callback runs, so set JOSM up here first.
    static {
        JosmTestSetup.init();
    }

    @RegisterExtension
    static JosmTestSetup josm = new JosmTestSetup();

    private static final PrimitiveId N1 = new SimplePrimitiveId(1, OsmPrimitiveType.NODE);
    private static final PrimitiveId W2 = new SimplePrimitiveId(2, OsmPrimitiveType.WAY);
    private static final PrimitiveId R3 = new SimplePrimitiveId(3, OsmPrimitiveType.RELATION);
    private static final PrimitiveId R4 = new SimplePrimitiveId(4, OsmPrimitiveType.RELATION);
    private static final PrimitiveId R5 = new SimplePrimitiveId(5, OsmPrimitiveType.RELATION);

    private static List<Kind> kinds(FetchPlan plan) {
        List<Kind> kinds = new ArrayList<>();
        plan.getSteps().forEach(s -> kinds.add(s.getKind()));
        return kinds;
    }

    @Test
    void noParentsIsOneFetchWithTheChoices() {
        FetchPlan plan = FetchPlan.plan(List.of(N1, W2, R3), List.of(), true, true, true);
        assertEquals(1, plan.getSteps().size());
        assertEquals(List.of(N1, W2, R3), plan.getSteps().get(0).getIds());
        assertTrue(plan.getSteps().get(0).isReferrers());
        assertTrue(plan.getSteps().get(0).isFull());
    }

    @Test
    void withoutChoicesParentsShareTheFetch() {
        FetchPlan plan = FetchPlan.plan(List.of(N1, W2), List.of(R4, R5), true, false, false);
        assertEquals(1, plan.getSteps().size());
        assertEquals(List.of(N1, W2, R4, R5), plan.getSteps().get(0).getIds());
        assertFalse(plan.getSteps().get(0).isReferrers());
        assertFalse(plan.getSteps().get(0).isFull());
    }

    @Test
    void fullRelationsAppliesToResultsOnly() {
        FetchPlan plan = FetchPlan.plan(List.of(W2, R3), List.of(R4), true, false, true);
        assertEquals(List.of(Kind.OBJECTS, Kind.PARENTS, Kind.RELATION_PARENTS), kinds(plan));
        assertEquals(List.of(W2, R3), plan.getSteps().get(0).getIds());
        assertTrue(plan.getSteps().get(0).isFull());
        assertEquals(List.of(R4), plan.step(Kind.PARENTS).getIds());
        assertFalse(plan.step(Kind.PARENTS).isFull(), "parents come without their members");
        assertFalse(plan.step(Kind.PARENTS).isReferrers());
    }

    @Test
    void referrersMakeTheParentLookupRedundant() {
        assertFalse(FetchPlan.wantsParentLookup(true, true));
        assertTrue(FetchPlan.wantsParentLookup(true, false));
        assertFalse(FetchPlan.wantsParentLookup(false, false));
        FetchPlan plan = FetchPlan.plan(List.of(N1, R3), List.of(R4), true, true, false);
        assertEquals(List.of(Kind.OBJECTS), kinds(plan), "one fetch: JOSM's referrer download brings the parents");
        assertEquals(List.of(N1, R3), plan.getSteps().get(0).getIds());
        assertTrue(plan.getSteps().get(0).isReferrers());
    }

    @Test
    void boxUntickedIsOneFetch() {
        FetchPlan plan = FetchPlan.plan(List.of(N1, R3), List.of(), false, false, true);
        assertEquals(List.of(Kind.OBJECTS), kinds(plan), "no relation referrers either");
        assertTrue(plan.getSteps().get(0).isFull());
    }

    @Test
    void resultRelationThatIsAlsoAParentIsAResult() {
        FetchPlan plan = FetchPlan.plan(List.of(W2, R3), List.of(R3, R4, R4), true, false, true);
        assertEquals(List.of(W2, R3), plan.getSteps().get(0).getIds());
        assertTrue(plan.getSteps().get(0).isFull(), "R3 is fetched full, as a result");
        assertEquals(List.of(R4), plan.step(Kind.PARENTS).getIds(), "R3 is not fetched again as a parent; duplicates dropped");
        FetchPlan onlyThat = FetchPlan.plan(List.of(W2, R3), List.of(R3), true, true, true);
        assertEquals(1, onlyThat.getSteps().size(), "no second fetch when every parent is a result");
        FetchPlan shared = FetchPlan.plan(List.of(W2, R3), List.of(R3, R4), true, false, false);
        assertEquals(List.of(W2, R3, R4), shared.getSteps().get(0).getIds());
    }

    @Test
    void resultRelationsGetTheirParentsThroughReferrers() {
        FetchPlan plan = FetchPlan.plan(List.of(N1, R3, R5), List.of(), true, false, false);
        assertEquals(List.of(Kind.OBJECTS, Kind.RELATION_PARENTS), kinds(plan));
        assertEquals(List.of(R3, R5), plan.step(Kind.RELATION_PARENTS).getIds());
        assertFalse(plan.getSteps().get(0).isReferrers(), "the result objects themselves get no referrers");
        assertEquals(0, plan.getSkippedRelationParents());
        FetchPlan noRelations = FetchPlan.plan(List.of(N1, W2), List.of(R4), true, false, false);
        assertNull(noRelations.step(Kind.RELATION_PARENTS));
    }

    @Test
    void tooManyResultRelationsSkipTheirParents() {
        List<PrimitiveId> fifty = new ArrayList<>();
        for (long i = 1; i <= FetchPlan.MAX_RELATION_REFERRERS; i++) {
            fifty.add(new SimplePrimitiveId(i, OsmPrimitiveType.RELATION));
        }
        assertEquals(50, FetchPlan.MAX_RELATION_REFERRERS);
        FetchPlan atLimit = FetchPlan.plan(fifty, List.of(), true, false, false);
        assertEquals(50, atLimit.step(Kind.RELATION_PARENTS).getIds().size());
        List<PrimitiveId> fiftyOne = new ArrayList<>(fifty);
        fiftyOne.add(new SimplePrimitiveId(51, OsmPrimitiveType.RELATION));
        FetchPlan over = FetchPlan.plan(fiftyOne, List.of(new SimplePrimitiveId(999, OsmPrimitiveType.RELATION)), true, false, false);
        assertNull(over.step(Kind.RELATION_PARENTS));
        assertEquals(51, over.getSkippedRelationParents());
        assertEquals(52, over.getSteps().get(0).getIds().size(), "the relations and Postpass's parents are still fetched");
        assertEquals("Parent relations of the 51 relations found were not downloaded: there were more than 50.",
                PostpassQueryTask.relationParentNotice(over));
        assertNull(PostpassQueryTask.relationParentNotice(atLimit));
    }
}
