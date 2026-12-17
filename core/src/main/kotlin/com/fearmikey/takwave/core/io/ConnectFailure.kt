// SPDX-License-Identifier: GPL-3.0-or-later
package com.fearmikey.takwave.core.io

import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * A short, readable cause for a failed TCP connect. Android's own messages repeat the address
 * and add errno names ("failed to connect to /10.0.0.5 (port 8001) from /:: (port 4711) after
 * 5000ms: isConnected failed: ECONNREFUSED (Connection refused)"); the log already names the TNC.
 */
object ConnectFailure {
    fun describe(e: Throwable): String {
        val message = e.message.orEmpty()
        return when {
            e is UnknownHostException -> "host not found"
            message.contains("ECONNREFUSED") || message.contains("Connection refused", ignoreCase = true) -> "connection refused"
            message.contains("EHOSTUNREACH") || message.contains("No route to host", ignoreCase = true) -> "host unreachable"
            message.contains("ENETUNREACH") || message.contains("Network is unreachable", ignoreCase = true) -> "network unreachable"
            e is SocketTimeoutException || message.contains("ETIMEDOUT") || message.contains("timed out", ignoreCase = true) -> "timed out"
            message.isNotBlank() -> message
            else -> e.javaClass.simpleName
        }
    }
}
