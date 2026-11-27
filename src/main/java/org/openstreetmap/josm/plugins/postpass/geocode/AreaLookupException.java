// SPDX-License-Identifier: MIT
package org.openstreetmap.josm.plugins.postpass.geocode;

import java.io.IOException;

/**
 * An area of a {@code {{geocodeArea:...}}} could not be looked up: Nominatim found nothing or
 * only nodes, could not be reached or failed, or Postpass has no polygon for what it found. The
 * message is for the user (already translated).
 */
public class AreaLookupException extends IOException {
    private static final long serialVersionUID = 1L;

    /** The HTTP status Nominatim answered with, or 0. */
    private final int status;

    /**
     * @param message for the user
     */
    public AreaLookupException(String message) {
        this(message, 0, null);
    }

    /**
     * @param message for the user
     * @param status the HTTP status, or 0
     * @param cause the underlying failure, or null
     */
    public AreaLookupException(String message, int status, Throwable cause) {
        super(message, cause);
        this.status = status;
    }

    /** The HTTP status Nominatim answered with, or 0 when there was none. */
    public int getStatus() {
        return status;
    }
}
