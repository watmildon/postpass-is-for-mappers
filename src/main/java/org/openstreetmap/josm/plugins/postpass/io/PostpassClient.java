// SPDX-License-Identifier: MIT
package org.openstreetmap.josm.plugins.postpass.io;

import static org.openstreetmap.josm.tools.I18n.tr;

import java.io.BufferedReader;
import java.io.IOException;
import java.net.MalformedURLException;
import java.net.URI;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

import org.openstreetmap.josm.data.Version;
import org.openstreetmap.josm.plugins.postpass.PostpassPlugin;
import org.openstreetmap.josm.plugins.postpass.gui.PostpassPreferences;
import org.openstreetmap.josm.tools.HttpClient;
import org.openstreetmap.josm.tools.Logging;
import org.openstreetmap.josm.tools.Utils;

/**
 * Sends one query to a Postpass server's {@code interpreter} and returns the JSON answer.
 *
 * The SQL goes in a form-encoded POST body ({@code data=...&options[geojson]=false}), with a
 * User-Agent naming JOSM and this plugin, as the Postpass terms ask. Non-200 answers become a
 * {@link PostpassException} carrying the server's reason; network failures become an
 * {@link IOException} in words a mapper can act on. {@link #cancel()} closes the connection,
 * which also stops the query on the server. Modeled on BAC's {@code EsriFeatureClient}.
 *
 * <b>One instance per query.</b> After {@link #cancel()} an instance refuses every further
 * request with {@link CancelledException}, so a task creates a new client for each query.
 * The plugin runs every query on {@code MainApplication.worker}, so requests are never parallel.
 */
public final class PostpassClient {
    static final int CONNECT_TIMEOUT_MS = 15_000;
    /** Safety cap on a JSON answer; the id query's LIMIT keeps real answers far below it. */
    static final long MAX_ANSWER_CHARS = 16L * 1024 * 1024;
    /** How much of an error answer is read. */
    static final long MAX_ERROR_CHARS = 64L * 1024;

    private final String baseUrl;
    private final int readTimeoutMs;
    private final String userAgent;
    private volatile HttpClient current;
    private volatile boolean cancelled;

    /** The thrown exception when {@link #cancel()} stopped the request; not an error to report. */
    public static final class CancelledException extends IOException {
        private static final long serialVersionUID = 1L;

        CancelledException(Throwable cause) {
            super(tr("Cancelled"), cause);
        }
    }

    /**
     * @param baseUrl the server's API base, such as {@value PostpassPreferences#DEFAULT_SERVER_URL}; a trailing
     *        {@code interpreter} is tolerated
     * @param readTimeoutSeconds how long to wait for the answer
     */
    public PostpassClient(String baseUrl, int readTimeoutSeconds) {
        this(baseUrl, readTimeoutSeconds, userAgent());
    }

    PostpassClient(String baseUrl, int readTimeoutSeconds, String userAgent) {
        this.baseUrl = baseUrl;
        this.readTimeoutMs = (int) Math.min(Integer.MAX_VALUE, Math.max(1, readTimeoutSeconds) * 1000L);
        this.userAgent = userAgent;
    }

    /** A client for the server and timeout in the preferences. */
    public static PostpassClient fromPreferences() {
        return new PostpassClient(PostpassPreferences.serverUrl(), PostpassPreferences.timeoutSeconds());
    }

    /**
     * A client for the parent-relation lookup: the configured server with the parent lookup's own,
     * shorter timeout ({@value PostpassPreferences#PREF_PARENT_TIMEOUT_SECONDS}), so that this optional
     * step cannot hold up the object download for minutes.
     */
    public static PostpassClient forParentLookup() {
        return new PostpassClient(PostpassPreferences.serverUrl(), PostpassPreferences.parentTimeoutSeconds());
    }

    /** The read timeout in milliseconds (tests). */
    int getReadTimeoutMs() {
        return readTimeoutMs;
    }

    /** True when the failure (or one of its causes) is a read or connect timeout. */
    public static boolean isTimeout(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof java.net.SocketTimeoutException) {
                return true;
            }
        }
        return false;
    }

    /**
     * True when the failure (or one of its causes) is a connect timeout: the JDK's socket says
     * "Connect timed out" (or "connect timed out"), where a read timeout says "Read timed out".
     */
    static boolean isConnectTimeout(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof java.net.SocketTimeoutException && t.getMessage() != null
                    && t.getMessage().toLowerCase(Locale.ROOT).contains("connect timed out")) {
                return true;
            }
        }
        return false;
    }

    /**
     * Postpass did not answer within the client's read timeout (a connect timeout is an ordinary
     * {@link IOException}). Carries the read timeout that was used, so a message can name it.
     */
    public static final class ReadTimeoutException extends IOException {
        private static final long serialVersionUID = 1L;
        private final int timeoutSeconds;

        ReadTimeoutException(String message, Throwable cause, int timeoutSeconds) {
            super(message, cause);
            this.timeoutSeconds = timeoutSeconds;
        }

        /** The read timeout the request had, in seconds. */
        public int getTimeoutSeconds() {
            return timeoutSeconds;
        }
    }

    /** JOSM's own agent string plus {@code postpass-is-for-mappers/<version>}. */
    public static String userAgent() {
        return Version.getInstance().getFullAgentString() + " postpass-is-for-mappers/" + PostpassPlugin.getVersion();
    }

    /**
     * The interpreter URL for a server base: blank means the default, a last path segment
     * {@code interpreter} (pasted from another client) is dropped, and a trailing {@code /} is ensured.
     */
    public static String interpreterUrl(String base) {
        String b = base == null || base.isBlank() ? PostpassPreferences.DEFAULT_SERVER_URL : base.strip();
        // Only a last path segment that is exactly "interpreter"; ".../myinterpreter" stays.
        b = b.replaceFirst("/interpreter/*$", "/");
        if (!b.endsWith("/")) {
            b += "/";
        }
        return b + "interpreter";
    }

    /** The form body: the SQL as {@code data}, and plain JSON rows rather than GeoJSON. */
    static String requestBody(String sql) {
        return "data=" + URLEncoder.encode(sql, StandardCharsets.UTF_8) + "&options%5Bgeojson%5D=false";
    }

    /**
     * Run the query and return the JSON answer.
     *
     * @param sql the complete SQL to send (already wrapped)
     * @return the body of a 200 answer that starts like JSON
     * @throws CancelledException when {@link #cancel()} was called, whatever else went wrong
     * @throws PostpassException when Postpass answered with an error or with something not JSON
     * @throws IOException on network failure, with a {@link #describe} message
     */
    public String interpreter(String sql) throws IOException {
        URL url = toUrl(interpreterUrl(baseUrl));
        HttpClient client = HttpClient.create(url, "POST")
                .setAccept("application/json")
                .setHeader("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
                .setHeader("User-Agent", userAgent)
                .setConnectTimeout(CONNECT_TIMEOUT_MS)
                .setReadTimeout(readTimeoutMs)
                .setRequestBody(requestBody(sql).getBytes(StandardCharsets.UTF_8));
        current = client;
        try {
            // A cancel that lands between this check and connect() opening the connection is
            // not seen until the answer arrives (then it is discarded). Core's OsmConnection has
            // the same window; it is accepted, not engineered around.
            checkCancelled(null);
            HttpClient.Response resp = client.connect();
            try {
                int code = resp.getResponseCode();
                if (code != 200) {
                    String body = errorAnswer(resp);
                    checkCancelled(null);
                    Logging.warn("Postpass query failed with HTTP " + code);
                    throw PostpassException.fromResponse(code, resp.getContentType(), body);
                }
                String body = answer(resp, MAX_ANSWER_CHARS);
                checkCancelled(null);
                if (!body.stripLeading().startsWith("{")) {
                    throw PostpassException.notJson(body);
                }
                return body;
            } finally {
                resp.disconnect();
            }
        } catch (PostpassException | CancelledException e) {
            throw e;
        } catch (IOException e) {
            checkCancelled(e);
            if (isTimeout(e) && !isConnectTimeout(e)) {
                throw new ReadTimeoutException(describe(e), e, readTimeoutMs / 1000);
            }
            throw new IOException(describe(e), e);
        } finally {
            current = null;
        }
    }

    /**
     * Stop the request in flight, if any: closes the connection, which makes Postpass cancel
     * the query. Safe to call from any thread (the EDT, from a progress dialog's Cancel).
     */
    public void cancel() {
        cancelled = true;
        HttpClient c = current;
        if (c != null) {
            c.disconnect();
        }
    }

    /** True once {@link #cancel()} was called. */
    public boolean isCancelled() {
        return cancelled;
    }

    private void checkCancelled(Throwable cause) throws CancelledException {
        if (cancelled) {
            throw new CancelledException(cause);
        }
    }

    /**
     * The interpreter URL as a {@link URL}; only http and https with a host are accepted.
     * {@link URI} parses a host with an underscore (docker-compose service names such as
     * {@code postpass_api}) as a registry authority without a host, so the host is then taken
     * from {@link URL}'s more lenient parser.
     */
    static URL toUrl(String url) throws IOException {
        try {
            URI uri = new URI(url);
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            if (!("http".equals(scheme) || "https".equals(scheme))) {
                throw new IOException(tr("The Postpass server address {0} is not a valid web address.", url));
            }
            URL u = uri.toURL();
            if (u.getHost() == null || u.getHost().isEmpty()) {
                throw new IOException(tr("The Postpass server address {0} is not a valid web address.", url));
            }
            return u;
        } catch (java.net.URISyntaxException | IllegalArgumentException | MalformedURLException e) {
            throw new IOException(tr("The Postpass server address {0} is not a valid web address.", url), e);
        }
    }

    /**
     * A 200 answer as text. One longer than {@code maxChars} is refused once it passes the limit.
     */
    private static String answer(HttpClient.Response resp, long maxChars) throws IOException {
        StringBuilder sb = new StringBuilder();
        char[] buf = new char[8192];
        try (BufferedReader r = resp.getContentReader()) {
            int n;
            while ((n = r.read(buf)) > 0) {
                sb.append(buf, 0, n);
                if (sb.length() > maxChars) {
                    throw new IOException(tr("Postpass sent more than {0}. Add a LIMIT or narrow the area.",
                            Utils.getSizeString(maxChars, Locale.getDefault())));
                }
            }
        }
        return sb.toString();
    }

    /**
     * An error answer as text, cut to {@link #MAX_ERROR_CHARS}. JOSM's {@code Http1Response}
     * has already read a text or HTML error body for its debug log (and closed the stream),
     * so this goes through {@code fetchContent()}, which returns that cached copy.
     */
    private static String errorAnswer(HttpClient.Response resp) throws IOException {
        String body = resp.fetchContent();
        return body.length() > MAX_ERROR_CHARS ? body.substring(0, (int) MAX_ERROR_CHARS) : body;
    }

    /** A network failure in words a mapper can act on. Same wording as BAC's {@code EsriFeatureClient}. */
    public static String describe(IOException e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof javax.net.ssl.SSLException || t instanceof java.security.cert.CertificateException) {
                return tr("the server''s security certificate could not be verified");
            }
            if (t instanceof java.net.UnknownHostException) {
                return tr("server {0} not found", t.getMessage());
            }
            if (t instanceof java.net.SocketTimeoutException) {
                return tr("the server did not answer in time");
            }
            if (t instanceof java.net.ConnectException || t instanceof java.net.NoRouteToHostException) {
                return tr("could not connect to the server");
            }
        }
        String m = e.getMessage();
        return m == null || m.isEmpty() ? e.getClass().getSimpleName() : m;
    }
}
