// SPDX-License-Identifier: MIT
package org.openstreetmap.josm.plugins.postpass.io;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import com.sun.net.httpserver.HttpServer;

/**
 * A local web server for service tests: a function from the request to
 * {status, content type, body} or {status, content type, body, extra headers}.
 * A handler may block (on a latch, say) to stand in for a slow query; handlers run on
 * their own threads, so a blocked one does not stop the server from closing. Public so the
 * task tests in another package can use it.
 */
public final class FakeServer implements AutoCloseable {

    /** One request as the server saw it. Header names are case-insensitive. */
    public record Request(String method, String pathAndQuery, Map<String, List<String>> headers, String body) {
        /** The first value of a header, or null. */
        public String header(String name) {
            List<String> values = headers.get(name);
            return values == null || values.isEmpty() ? null : values.get(0);
        }
    }

    /** What the server answers to a request; null means 404. */
    @FunctionalInterface
    public interface Handler {
        Object[] answer(Request request) throws Exception;
    }

    private final HttpServer server;
    private final ExecutorService executor = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "FakeServer");
        t.setDaemon(true);
        return t;
    });
    /** Every request, in order. */
    public final List<Request> requests = new CopyOnWriteArrayList<>();

    public FakeServer(Handler handler) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(executor);
        server.createContext("/", ex -> {
            String q = ex.getRequestURI().getRawQuery();
            String path = ex.getRequestURI().getRawPath() + (q == null ? "" : "?" + q);
            Map<String, List<String>> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
            headers.putAll(ex.getRequestHeaders());
            String body;
            try (InputStream in = ex.getRequestBody()) {
                body = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
            Request request = new Request(ex.getRequestMethod(), path, headers, body);
            requests.add(request);
            Object[] r;
            try {
                r = handler.answer(request);
            } catch (Exception e) {
                r = new Object[] {500, "text/plain", "handler failed: " + e};
            }
            if (r == null) {
                r = new Object[] {404, "text/plain", "404 page not found"};
            }
            byte[] answer = ((String) r[2]).getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", (String) r[1]);
            if (r.length > 3) {
                @SuppressWarnings("unchecked")
                Map<String, String> extra = (Map<String, String>) r[3];
                extra.forEach((k, v) -> ex.getResponseHeaders().add(k, v));
            }
            try {
                ex.sendResponseHeaders((Integer) r[0], answer.length == 0 ? -1 : answer.length);
                if (answer.length > 0) {
                    try (OutputStream os = ex.getResponseBody()) {
                        os.write(answer);
                    }
                }
            } catch (IOException e) {
                // The client went away (a cancelled request); nothing to answer.
            } finally {
                ex.close();
            }
        });
        server.start();
    }

    /** The server's base URL plus a path. */
    public String url(String path) {
        return "http://127.0.0.1:" + server.getAddress().getPort() + path;
    }

    public static Object[] json(String body) {
        return new Object[] {200, "application/json", body};
    }

    /** A redirect to {@code location}, as Apache sends for /api/0.2/... */
    public static Object[] redirect(int status, String location) {
        return new Object[] {status, "text/html; charset=iso-8859-1",
            "<!DOCTYPE HTML PUBLIC \"-//IETF//DTD HTML 2.0//EN\">\n<html><head>\n<title>" + status
                + " Permanent Redirect</title>\n</head><body>\n<h1>Permanent Redirect</h1>\n</body></html>\n",
            Map.of("Location", location)};
    }

    @Override
    public void close() {
        server.stop(0);
        executor.shutdownNow();
    }
}
