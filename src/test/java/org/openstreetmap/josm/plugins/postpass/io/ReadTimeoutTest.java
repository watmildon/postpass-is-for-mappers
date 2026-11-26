// SPDX-License-Identifier: MIT
package org.openstreetmap.josm.plugins.postpass.io;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.openstreetmap.josm.plugins.postpass.JosmTestSetup;

/** A read timeout carries the timeout used; a connect timeout is told apart and stays a plain IOException. */
class ReadTimeoutTest {
    @RegisterExtension
    static JosmTestSetup josm = new JosmTestSetup();

    @Test
    void connectTimeoutIsToldApartFromReadTimeout() {
        assertTrue(PostpassClient.isConnectTimeout(new SocketTimeoutException("Connect timed out")), "NioSocketImpl");
        assertTrue(PostpassClient.isConnectTimeout(new SocketTimeoutException("connect timed out")), "older socket implementation");
        assertTrue(PostpassClient.isConnectTimeout(new IOException("the server did not answer in time",
                new SocketTimeoutException("Connect timed out"))), "through a wrapper");
        assertFalse(PostpassClient.isConnectTimeout(new SocketTimeoutException("Read timed out")));
        assertFalse(PostpassClient.isConnectTimeout(new SocketTimeoutException()));
        assertFalse(PostpassClient.isConnectTimeout(new IOException("connect timed out")), "only a socket timeout");
    }

    @Test
    void readTimeoutCarriesTheTimeoutUsed() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        try (FakeServer server = new FakeServer(r -> {
            release.await(30, TimeUnit.SECONDS);
            return FakeServer.json("{\"result\":[]}");
        })) {
            PostpassClient client = new PostpassClient(server.url("/api/"), 1, "test");
            PostpassClient.ReadTimeoutException e = assertThrows(PostpassClient.ReadTimeoutException.class,
                    () -> client.interpreter("SELECT 1"));
            assertEquals(1, e.getTimeoutSeconds());
            assertEquals("the server did not answer in time", e.getMessage());
        } finally {
            release.countDown();
        }
    }
}
