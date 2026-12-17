// SPDX-License-Identifier: GPL-3.0-or-later
package com.fearmikey.takwave.core.qr

/**
 * What Scan QR code does about the camera permission. Android gives no direct "permanently
 * denied" check: after an earlier refusal, `shouldShowRequestPermissionRationale` turns false
 * again once the operator picked "Don't allow" for good. Asking Android then returns "denied"
 * at once without a dialog, so the app skips its own "Android asks you next" explanation and goes
 * straight to the note on turning the camera on in Android settings.
 */
object CameraAsk {
    enum class Next {
        /** Permission granted: open the scanner. */
        SCAN,

        /** Explain why the camera is needed, then ask Android. */
        EXPLAIN,

        /** Ask Android straight away: it answers "denied" without a dialog when denied for good. */
        ASK_ANDROID,
    }

    /**
     * @param granted the camera permission is granted
     * @param refusedBefore Android answered "denied" to an earlier request from this install
     * @param androidWouldExplain `shouldShowRequestPermissionRationale(CAMERA)`
     */
    fun next(granted: Boolean, refusedBefore: Boolean, androidWouldExplain: Boolean): Next = when {
        granted -> Next.SCAN
        refusedBefore && !androidWouldExplain -> Next.ASK_ANDROID
        else -> Next.EXPLAIN
    }
}
