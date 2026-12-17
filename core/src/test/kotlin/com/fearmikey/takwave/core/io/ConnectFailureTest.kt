// SPDX-License-Identifier: GPL-3.0-or-later
package com.fearmikey.takwave.core.io

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.ConnectException
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class ConnectFailureTest {
    @Test
    fun androidMessagesBecomeShortCauses() {
        // The messages Android 14 gives for a KISS TNC that is not there (QA round).
        assertEquals(
            "connection refused",
            ConnectFailure.describe(
                ConnectException(
                    "failed to connect to /192.168.1.20 (port 8001) from /:: (port 4711) after 5000ms: " +
                        "isConnected failed: ECONNREFUSED (Connection refused)",
                ),
            ),
        )
        assertEquals(
            "timed out",
            ConnectFailure.describe(SocketTimeoutException("failed to connect to /10.9.9.9 (port 8001) from /:: (port 4712) after 5000ms")),
        )
        assertEquals("host not found", ConnectFailure.describe(UnknownHostException("tnc.invalid")))
        assertEquals(
            "host unreachable",
            ConnectFailure.describe(ConnectException("failed to connect ... isConnected failed: EHOSTUNREACH (No route to host)")),
        )
        assertEquals(
            "network unreachable",
            ConnectFailure.describe(ConnectException("failed to connect ... connect failed: ENETUNREACH (Network is unreachable)")),
        )
    }

    @Test
    fun desktopMessagesAndUnknownCases() {
        assertEquals("connection refused", ConnectFailure.describe(ConnectException("Connection refused")))
        assertEquals("timed out", ConnectFailure.describe(SocketTimeoutException("Connect timed out")))
        assertEquals("something odd", ConnectFailure.describe(IOException("something odd")))
        assertEquals("IOException", ConnectFailure.describe(IOException()))
    }

    @Test
    fun kissTcpReportsTheShortCause() {
        // A port nothing listens on: bind one, note it, close it.
        val port = ServerSocket(0).use { it.localPort }
        val statuses = CopyOnWriteArrayList<String>()
        val reported = CountDownLatch(1)
        val t = KissTcpTransport("127.0.0.1", port, reconnectDelayMs = 60_000, onStatus = { statuses.add(it); reported.countDown() })
        try {
            t.start { }
            assertTrue("no status reported", reported.await(10, TimeUnit.SECONDS))
        } finally {
            t.close()
        }
        assertEquals("KISS TNC 127.0.0.1:$port: connection refused", statuses.first())
    }
}
