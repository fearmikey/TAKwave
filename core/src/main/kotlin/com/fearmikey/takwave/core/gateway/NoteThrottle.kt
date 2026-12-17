// SPDX-License-Identifier: GPL-3.0-or-later
package com.fearmikey.takwave.core.gateway

/**
 * Lets a repeated log message through at most once per [windowMs] for each key, and counts the
 * ones it held back, so a client that keeps sending something unusable cannot flood the log.
 * Thread-safe.
 */
class NoteThrottle(private val windowMs: Long = 10_000L, private val maxKeys: Int = 64) {
    private class Slot(val shownMs: Long, var held: Int = 0)

    private val slots = LinkedHashMap<String, Slot>()

    /**
     * Returns null when a message with [key] was shown less than [windowMs] ago (it is counted
     * instead), otherwise how many were held back since the last one shown.
     */
    @Synchronized
    fun admit(key: String, nowMs: Long): Int? {
        val slot = slots[key]
        if (slot != null && nowMs - slot.shownMs < windowMs) {
            slot.held++
            return null
        }
        if (slot == null && slots.size >= maxKeys) slots.remove(slots.keys.first())
        slots.remove(key)
        slots[key] = Slot(nowMs)
        return slot?.held ?: 0
    }
}
