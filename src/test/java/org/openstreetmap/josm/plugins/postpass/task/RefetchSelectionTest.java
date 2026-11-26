// SPDX-License-Identifier: MIT
package org.openstreetmap.josm.plugins.postpass.task;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.openstreetmap.josm.data.coor.LatLon;
import org.openstreetmap.josm.data.osm.DataSet;
import org.openstreetmap.josm.data.osm.Node;
import org.openstreetmap.josm.data.osm.OsmPrimitiveType;
import org.openstreetmap.josm.data.osm.PrimitiveId;
import org.openstreetmap.josm.data.osm.SimplePrimitiveId;
import org.openstreetmap.josm.plugins.postpass.JosmTestSetup;
import org.openstreetmap.josm.tools.Logging;

/**
 * The follow-up after the object download selects only objects that really are in the dataset:
 * {@code getDownloadedId()} returns every requested id, and {@code DataSet.setSelected} logs an
 * error for each id it does not know.
 */
class RefetchSelectionTest {
    @RegisterExtension
    static JosmTestSetup josm = new JosmTestSetup();

    private static Node node(long id) {
        Node n = new Node(id, 1);
        n.setCoor(new LatLon(49.0, 8.4));
        return n;
    }

    @Test
    void selectsOnlyPresentNotDeletedObjects() {
        DataSet ds = new DataSet();
        Node present = node(1);
        Node deleted = node(2);
        ds.addPrimitive(present);
        ds.addPrimitive(deleted);
        deleted.setDeleted(true);
        List<PrimitiveId> ids = List.of(new SimplePrimitiveId(1, OsmPrimitiveType.NODE), new SimplePrimitiveId(2, OsmPrimitiveType.NODE),
                new SimplePrimitiveId(3, OsmPrimitiveType.NODE), new SimplePrimitiveId(9, OsmPrimitiveType.WAY));

        assertEquals(List.of(present), RefetchLauncher.present(ds, ids));

        List<LogRecord> severe = new CopyOnWriteArrayList<>();
        Handler h = new Handler() {
            @Override
            public void publish(LogRecord r) {
                if (r.getLevel().intValue() >= Level.SEVERE.intValue()) {
                    severe.add(r);
                }
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        Logging.getLogger().addHandler(h);
        try {
            RefetchLauncher.selectAndZoom(ds, ids, false);
        } finally {
            Logging.getLogger().removeHandler(h);
        }
        assertEquals(0, severe.size(), "unknown ids must not reach DataSet.setSelected");
        assertEquals(List.of(present), List.copyOf(ds.getSelected()));
    }

    @Test
    void laterFetchesGoToTheLayerHoldingTheResults() {
        DataSet edit = new DataSet();
        DataSet other = new DataSet();
        DataSet locked = new DataSet();
        Node inOther = node(10);
        other.addPrimitive(inOther);
        Node inLocked = node(11);
        locked.addPrimitive(inLocked);
        Node deleted = node(12);
        edit.addPrimitive(deleted);
        deleted.setDeleted(true);
        List<PrimitiveId> results = List.of(new SimplePrimitiveId(10, OsmPrimitiveType.NODE),
                new SimplePrimitiveId(11, OsmPrimitiveType.NODE), new SimplePrimitiveId(12, OsmPrimitiveType.NODE));
        java.util.function.Predicate<DataSet> downloadable = ds -> ds != locked;

        // The edit layer comes first but holds only a deleted result: the next layer with a result wins.
        assertEquals(other, RefetchLauncher.layerHoldingResults(List.of(edit, locked, other), ds -> ds, downloadable, results));
        // A layer that does not accept downloads is never chosen.
        assertEquals(null, RefetchLauncher.layerHoldingResults(List.of(locked), ds -> ds, downloadable, results));
        // The edit layer wins when it holds a result.
        Node inEdit = node(10);
        DataSet edit2 = new DataSet();
        edit2.addPrimitive(inEdit);
        assertEquals(edit2, RefetchLauncher.layerHoldingResults(List.of(edit2, other), ds -> ds, downloadable, results));
    }

    @Test
    void failedOrEmptyFirstFetchMeansNoLayer() {
        DataSet empty = new DataSet();
        List<PrimitiveId> results = List.of(new SimplePrimitiveId(10, OsmPrimitiveType.NODE));
        assertEquals(null, RefetchLauncher.layerHoldingResults(List.of(empty), ds -> ds, ds -> true, results));
        assertEquals(null, RefetchLauncher.layerHoldingResults(List.<DataSet>of(), ds -> ds, ds -> true, results), "no layers at all");
        assertEquals(null, RefetchLauncher.layerHoldingResults(java.util.Collections.singletonList((DataSet) null), ds -> ds, ds -> true, results));
    }

    @Test
    void incompleteCopyOfAResultDoesNotCountAsHoldingIt() {
        List<PrimitiveId> results = List.of(new SimplePrimitiveId(10, OsmPrimitiveType.NODE));
        DataSet withIncomplete = new DataSet();
        withIncomplete.addPrimitive(new Node(10)); // id only: incomplete, as an unloaded relation member is
        DataSet withReal = new DataSet();
        withReal.addPrimitive(node(10));
        assertEquals(withReal, RefetchLauncher.layerHoldingResults(List.of(withIncomplete, withReal), ds -> ds, ds -> true, results));
        assertEquals(null, RefetchLauncher.layerHoldingResults(List.of(withIncomplete), ds -> ds, ds -> true, results));
    }

    @Test
    void nothingPresentChangesNothing() {
        DataSet ds = new DataSet();
        Node other = node(5);
        ds.addPrimitive(other);
        ds.setSelected(other);
        RefetchLauncher.selectAndZoom(ds, List.of(new SimplePrimitiveId(7, OsmPrimitiveType.NODE)), true);
        assertEquals(List.of(other), List.copyOf(ds.getSelected()), "an empty list neither selects nor zooms");
        // No edit dataset: nothing to do, and no exception.
        RefetchLauncher.selectAndZoom(null, List.of(new SimplePrimitiveId(5, OsmPrimitiveType.NODE)), true);
    }
}
