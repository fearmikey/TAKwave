// SPDX-License-Identifier: GPL-3.0-or-later
package com.fearmikey.takwave.core.qr

import com.fearmikey.takwave.core.qr.CameraAsk.Next
import org.junit.Assert.assertEquals
import org.junit.Test

class CameraAskTest {
    @Test
    fun grantedScans() {
        assertEquals(Next.SCAN, CameraAsk.next(granted = true, refusedBefore = true, androidWouldExplain = false))
        assertEquals(Next.SCAN, CameraAsk.next(granted = true, refusedBefore = false, androidWouldExplain = false))
    }

    @Test
    fun firstAskAndAfterOneRefusalExplainFirst() {
        assertEquals(Next.EXPLAIN, CameraAsk.next(granted = false, refusedBefore = false, androidWouldExplain = false))
        assertEquals(Next.EXPLAIN, CameraAsk.next(granted = false, refusedBefore = true, androidWouldExplain = true))
    }

    @Test
    fun deniedForGoodSkipsTheExplanation() {
        // QA R14-3: "Android asks you next" was shown although Android no longer asks.
        assertEquals(Next.ASK_ANDROID, CameraAsk.next(granted = false, refusedBefore = true, androidWouldExplain = false))
    }
}
