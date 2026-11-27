// SPDX-License-Identifier: MIT
package org.openstreetmap.josm.plugins.postpass.geocode;

import java.io.IOException;

import org.openstreetmap.josm.data.osm.PrimitiveId;
import org.openstreetmap.josm.io.NameFinder;

/**
 * Finds the way or relation a {@code {{geocodeArea:name}}} stands for (name to OSM type and id).
 * The plugin's implementation is {@link NominatimGeocoder}, which asks Nominatim the way JOSM's
 * own Overpass download does; tests use a fake. Network I/O: called on the worker thread only.
 */
public interface Geocoder {

    /**
     * What a search found.
     *
     * @param id the way or relation (never a node)
     * @param displayName Nominatim's name for it, for messages; may be null
     */
    record Hit(PrimitiveId id, String displayName) {
    }

    /**
     * The way or relation for {@code name}.
     *
     * @param name the search text exactly as written in the query
     * @return the way or relation
     * @throws AreaLookupException with a message for the user: nothing found, only nodes found, or
     *         the service failed or could not be reached
     * @throws IOException after {@link #cancel()}
     */
    Hit geocode(String name) throws IOException;

    /**
     * Which server answers {@link #geocode}, so that answers from different servers are not
     * mixed up in {@link AreaLookup}'s cache. By default the Nominatim URL set in JOSM's
     * {@code nominatim-url} preference, which {@link NominatimGeocoder} uses.
     */
    default String server() {
        return NameFinder.NOMINATIM_URL_PROP.get();
    }

    /** Stops {@link #geocode} if it is in progress; called from the EDT. */
    void cancel();
}
