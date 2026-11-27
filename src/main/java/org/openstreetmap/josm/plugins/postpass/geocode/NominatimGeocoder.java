// SPDX-License-Identifier: MIT
package org.openstreetmap.josm.plugins.postpass.geocode;

import static org.openstreetmap.josm.tools.I18n.tr;

import java.io.IOException;
import java.io.Reader;
import java.io.UncheckedIOException;
import java.net.URL;
import java.util.List;

import javax.xml.parsers.ParserConfigurationException;

import org.openstreetmap.josm.data.osm.OsmPrimitiveType;
import org.openstreetmap.josm.io.NameFinder;
import org.openstreetmap.josm.io.NameFinder.SearchResult;
import org.openstreetmap.josm.plugins.postpass.io.PostpassClient;
import org.openstreetmap.josm.tools.HttpClient;
import org.xml.sax.SAXException;

/**
 * {@code {{geocodeArea:name}}} as JOSM's own Overpass download resolves it
 * ({@code OverpassDownloadReader.geocodeArea} at JOSM 19439 and r19703): a Nominatim search
 * with JOSM's {@link NameFinder} (the URL from {@link NameFinder#buildNominatimURL(String)}, so
 * the server set in JOSM's {@code nominatim-url} preference and the same request; the answer
 * read by {@link NameFinder#parseSearchResults}), and the first result that is not a node (of
 * the results with a known type: the first way or relation).
 *
 * <p>JOSM's {@code NameFinder.queryNominatim} would do the request too, but it reports an HTTP
 * error only by its message and cannot be cancelled, so the request is made here with JOSM's
 * {@link HttpClient} (JOSM's User-Agent, JOSM's timeouts), exactly as {@code NameFinder.query}
 * makes it. {@code OverpassDownloadReader.searchName}, the choice of the result, is
 * package-private, so its one rule is repeated in {@link #choose}.
 *
 * <p>Nominatim's usage policy allows one request per second: requests from this class are made
 * one at a time and start at least {@link #MIN_INTERVAL_MS} after the previous one ended,
 * plugin-wide. A request takes its turn before it is sent, so two threads never send together.
 */
public final class NominatimGeocoder implements Geocoder {
    /** Least time between two Nominatim requests from the plugin. */
    public static final long MIN_INTERVAL_MS = 1000;

    private static final Object THROTTLE = new Object();
    /** When the last request ended ({@link System#nanoTime()}); valid when {@link #anyRequest}. */
    private static long lastRequestNanos;
    /** True once a request has ended. */
    private static boolean anyRequest;
    /** True while a request has its turn (from admission to its end). */
    private static boolean inFlight;

    private final long minIntervalMs;
    private volatile HttpClient current;
    private volatile boolean cancelled;

    /** A geocoder with the usage policy's interval. */
    public NominatimGeocoder() {
        this(MIN_INTERVAL_MS);
    }

    /** A geocoder with another interval between requests (tests). */
    NominatimGeocoder(long minIntervalMs) {
        this.minIntervalMs = minIntervalMs;
    }

    @Override
    public Hit geocode(String name) throws IOException {
        URL url = url(name);
        waitForTurn(name);
        try {
            return request(name, url);
        } finally {
            synchronized (THROTTLE) {
                lastRequestNanos = System.nanoTime();
                anyRequest = true;
                inFlight = false;
                THROTTLE.notifyAll();
            }
        }
    }

    /**
     * JOSM's search URL for {@code name}; a {@code nominatim-url} preference that does not make a
     * URL is a lookup failure with a message, not an unexpected error.
     */
    static URL url(String name) throws AreaLookupException {
        try {
            return NameFinder.buildNominatimURL(name);
        } catch (UncheckedIOException e) {
            throw new AreaLookupException(tr("The Nominatim server set in the advanced preferences ({0}) is not a valid URL: {1}",
                    NameFinder.NOMINATIM_URL_PROP.getKey(), NameFinder.NOMINATIM_URL_PROP.get()), 0, e);
        }
    }

    /** The request itself, once it has its turn. */
    private Hit request(String name, URL url) throws IOException {
        HttpClient client = HttpClient.create(url).setAccept("application/xml, */*;q=0.8");
        current = client;
        try {
            if (cancelled) {
                throw new IOException(tr("Cancelled"));
            }
            HttpClient.Response response = client.connect();
            int code = response.getResponseCode();
            if (code >= 400) {
                throw new AreaLookupException(tr("Nominatim answered the search for \"{0}\" with HTTP {1}.", name, code), code, null);
            }
            List<SearchResult> results;
            try (Reader reader = response.getContentReader()) {
                results = NameFinder.parseSearchResults(reader);
            } catch (ParserConfigurationException | SAXException | RuntimeException e) {
                throw new AreaLookupException(tr("Nominatim sent an answer to the search for \"{0}\" that could not be read.", name),
                        code, e);
            }
            return choose(name, results);
        } catch (AreaLookupException e) {
            throw e;
        } catch (IOException e) {
            if (cancelled) {
                throw new IOException(tr("Cancelled"), e);
            }
            throw new AreaLookupException(tr("Nominatim could not be reached to look up \"{0}\": {1}", name,
                    PostpassClient.describe(e)), 0, e);
        } finally {
            current = null;
            client.disconnect();
        }
    }

    /**
     * JOSM's choice ({@code OverpassDownloadReader.searchName}): the first result that is not a
     * node. Only a way or a relation is taken: a result without an OSM id, or with a type JOSM
     * does not know (a server that is not quite Nominatim), is skipped.
     *
     * @throws AreaLookupException when there is none
     */
    static Hit choose(String name, List<SearchResult> results) throws AreaLookupException {
        boolean onlyNodes = true;
        for (SearchResult r : results) {
            OsmPrimitiveType type = r.getOsmId() == null ? null : r.getOsmId().getType();
            if (type == OsmPrimitiveType.WAY || type == OsmPrimitiveType.RELATION) {
                return new Hit(r.getOsmId(), r.getName());
            }
            onlyNodes &= type == OsmPrimitiveType.NODE;
        }
        if (results.isEmpty()) {
            throw new AreaLookupException(tr("Nominatim found nothing for \"{0}\".", name));
        }
        if (onlyNodes) {
            throw new AreaLookupException(tr("Nominatim found only nodes for \"{0}\" (such as {1}), no way or relation that could be an area.",
                    name, results.get(0).getName()));
        }
        throw new AreaLookupException(tr("Nominatim found no way or relation that could be an area for \"{0}\" (the first result: {1}).",
                name, results.get(0).getName()));
    }

    /**
     * Waits until no other Nominatim request of the plugin is in progress and {@link #minIntervalMs}
     * have passed since the last one ended, then takes the turn (released in {@link #geocode}).
     * Cancel ends the wait; an interrupt without a cancel is a lookup failure, with the
     * thread's interrupt flag set again.
     */
    private void waitForTurn(String name) throws IOException {
        synchronized (THROTTLE) {
            while (!cancelled) {
                long waitMs = inFlight ? 0 : !anyRequest ? -1 : minIntervalMs - (System.nanoTime() - lastRequestNanos) / 1_000_000;
                if (!inFlight && waitMs <= 0) {
                    inFlight = true;
                    return;
                }
                try {
                    THROTTLE.wait(waitMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    if (cancelled) {
                        throw new IOException(tr("Cancelled"), e);
                    }
                    throw new AreaLookupException(tr("The Nominatim lookup of \"{0}\" was interrupted.", name), 0, e);
                }
            }
        }
        throw new IOException(tr("Cancelled"));
    }

    @Override
    public void cancel() {
        cancelled = true;
        synchronized (THROTTLE) {
            THROTTLE.notifyAll();
        }
        HttpClient c = current;
        if (c != null) {
            c.disconnect();
        }
    }
}
