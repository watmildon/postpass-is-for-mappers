// SPDX-License-Identifier: MIT
package org.openstreetmap.josm.plugins.postpass.io;

import static org.openstreetmap.josm.tools.I18n.tr;

import java.io.IOException;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Postpass answered, but not with ids: the query was rejected (HTTP 400 with the Postgres
 * error as plain text), the server or a proxy in front of it failed (usually an HTML page),
 * or a 200 answer was not JSON. Carries the HTTP status and the server's text with repeated
 * lines removed (Postpass prints runtime errors twice).
 */
public class PostpassException extends IOException {
    private static final long serialVersionUID = 1L;

    /** Longest HTML page title passed on to the user. */
    private static final int MAX_TITLE = 160;
    private static final Pattern TITLE = Pattern.compile("(?is)<title>\\s*(.*?)\\s*</title>");
    /** Postgres's answer when the query does not select the id columns. */
    private static final Pattern MISSING_ID = Pattern.compile("column \"?(\\w+\\.)?osm_(type|id)\"? does not exist");

    private final int status;
    private final String serverText;
    private final boolean html;

    private PostpassException(String message, int status, String serverText, boolean html) {
        super(message);
        this.status = status;
        this.serverText = serverText;
        this.html = html;
    }

    /** A non-200 answer, from its status, content type and (start of the) body. */
    public static PostpassException fromResponse(int status, String contentType, String body) {
        boolean html = isHtml(contentType, body);
        if (html) {
            String title = title(body);
            return new PostpassException(title == null
                    ? tr("Postpass is unavailable or timed out (HTTP {0}).", status)
                    : tr("Postpass is unavailable or timed out (HTTP {0}): {1}", status, title), status, title, true);
        }
        String text = dedupeLines(body);
        if (status == 400) {
            return new PostpassException(text.isEmpty() ? tr("Postpass rejected the query.")
                    : tr("Postpass rejected the query: {0}", text), status, text, false);
        }
        return new PostpassException(text.isEmpty() ? tr("Postpass error (HTTP {0}).", status)
                : tr("Postpass error (HTTP {0}): {1}", status, text), status, text, false);
    }

    /** A 200 answer that is not JSON (typically a proxy's web page). */
    public static PostpassException notJson(String body) {
        String title = title(body);
        return new PostpassException(title == null ? tr("Postpass sent an answer that is not JSON.")
                : tr("Postpass sent an answer that is not JSON: {0}", title), 200, title, isHtml(null, body));
    }

    /** A 200 JSON answer without a {@code result} list (not a {@code geojson=false} answer). */
    public static PostpassException noResult() {
        return new PostpassException(tr("Postpass sent no result list."), 200, null, false);
    }

    /** The HTTP status; 200 for an answer that is not JSON or not a result. */
    public int getStatus() {
        return status;
    }

    /**
     * What the server said: the Postgres error text with repeated lines removed, or the title
     * of an HTML page. Null or empty when there was nothing useful.
     */
    public String getServerText() {
        return serverText;
    }

    /** True when the server sent a web page rather than text. */
    public boolean isHtml() {
        return html;
    }

    /** True when Postpass refused the SQL itself (HTTP 400 with a plain-text Postgres error). */
    public boolean isQueryRejected() {
        return status == 400 && !html;
    }

    /** True when the error says the query does not return {@code osm_type} or {@code osm_id}. */
    public boolean isMissingIdColumns() {
        return !html && serverText != null && MISSING_ID.matcher(serverText).find();
    }

    /** A hint for the user to show with the server text, or null. */
    public String hint() {
        return isMissingIdColumns() ? tr("The query must return osm_type and osm_id.") : null;
    }

    static boolean isHtml(String contentType, String body) {
        if (contentType != null && contentType.toLowerCase(Locale.ROOT).contains("html")) {
            return true;
        }
        String b = body == null ? "" : body.stripLeading().toLowerCase(Locale.ROOT);
        return b.startsWith("<!doctype html") || b.startsWith("<html") || TITLE.matcher(b).find();
    }

    /** The page title with whitespace collapsed, or null. */
    static String title(String body) {
        if (body == null) {
            return null;
        }
        Matcher m = TITLE.matcher(body);
        if (!m.find()) {
            return null;
        }
        String t = m.group(1).replaceFirst("^(?i)error:\\s*", "").replaceAll("\\s+", " ").trim();
        if (t.isEmpty()) {
            return null;
        }
        return t.length() > MAX_TITLE ? t.substring(0, MAX_TITLE) + "..." : t;
    }

    /** The text trimmed, without blank lines and without lines seen before. */
    static String dedupeLines(String text) {
        if (text == null) {
            return "";
        }
        Set<String> lines = new LinkedHashSet<>();
        for (String line : text.split("\\R")) {
            String l = line.strip();
            if (!l.isEmpty()) {
                lines.add(l);
            }
        }
        return String.join("\n", lines);
    }
}
