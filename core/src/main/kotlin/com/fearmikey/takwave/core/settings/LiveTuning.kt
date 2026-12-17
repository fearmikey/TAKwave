// SPDX-License-Identifier: GPL-3.0-or-later
package com.fearmikey.takwave.core.settings

import com.fearmikey.takwave.core.io.ModemConfig
import com.fearmikey.takwave.core.sched.PliConfig
import com.fearmikey.takwave.core.sched.ReceiptConfig
import com.fearmikey.takwave.core.sched.RepeatConfig
import com.fearmikey.takwave.core.sched.SlotConfig

/**
 * The settings a running gateway applies without a restart (DECISIONS 176): position report
 * timing, store-and-forward switches and limits, and the soft modem's transmit timing, level and
 * channel access. Each takes effect on its next use; a transmission already on the air keeps the
 * values it started with. Everything else (the radio interface, ports, callsign, encryption)
 * takes effect when the gateway starts.
 */
data class LiveTuning(
    val pliBaseS: Int = 60,
    val pliMinS: Int = 15,
    val pliDistanceM: Int = 50,
    val pliHeadingDeg: Int = 30,
    val resendOwn: Boolean = true,
    val relay: Boolean = false,
    val repeatHoldMin: Int = 30,
    val repeatMax: Int = 3,
    val repeatGapS: Int = 120,
    val repeatBudget: Int = 6,
    val txDelayMs: Int = 300,
    val txTailMs: Int = 30,
    /** Output level in percent of full scale. */
    val txLevel: Int = 50,
    val txTimeoutS: Int = 10,
    val slotTimeMs: Int = 100,
    val persistence: Int = 63,
    /** Busy threshold in percent of full-scale RMS input; 0 disables energy detection. */
    val energyThreshold: Int = 0,
    /** FX.25 check bytes on transmit; 0 sends plain AX.25. */
    val fx25CheckBytes: Int = 0,
    val slotted: Boolean = false,
    val slotLengthMs: Int = 3000,
    val slotCount: Int = 8,
    /** This station's slot, or -1 to derive it from the callsign. */
    val slotIndex: Int = -1,
    /** Slot timing follows GNSS time instead of the phone clock. */
    val gnssTime: Boolean = false,
    /** Over-air receipts for alerts heard (on by default) and chat received (off by default). */
    val alertReceipts: Boolean = true,
    val chatReceipts: Boolean = false,
) {
    fun receiptConfig(): ReceiptConfig = ReceiptConfig(alerts = alertReceipts, chat = chatReceipts)

    fun pliConfig(): PliConfig = PliConfig(
        baseIntervalS = pliBaseS,
        minIntervalS = pliMinS,
        distanceM = pliDistanceM.toDouble(),
        headingDeg = pliHeadingDeg,
    )

    fun repeatConfig(): RepeatConfig = RepeatConfig(
        resendOwn = resendOwn,
        relay = relay,
        holdMs = repeatHoldMin * 60_000L,
        maxRepeats = repeatMax,
        minGapMs = repeatGapS * 1000L,
        budgetPer10Min = repeatBudget,
    )

    /** The soft modem's configuration; [slots] is the schedule built from the slot values, or null. */
    fun modemConfig(slots: SlotConfig?): ModemConfig = ModemConfig(
        txDelayMs = txDelayMs,
        txTailMs = txTailMs,
        amplitude = txLevel / 100.0,
        slotTimeMs = slotTimeMs,
        persistence = persistence,
        energyThreshold = energyThreshold / 100f,
        txTimeoutMs = txTimeoutS * 1000,
        slots = slots,
        fx25CheckBytes = fx25CheckBytes,
    )

    /** True when the time-slot schedule must be rebuilt to go from [before] to these values. */
    fun slotsChangedFrom(before: LiveTuning): Boolean =
        slotted != before.slotted || slotLengthMs != before.slotLengthMs || slotCount != before.slotCount ||
            slotIndex != before.slotIndex || gnssTime != before.gnssTime

    /** One line per value that differs from [before], with the old and new value, for the log. */
    fun changesFrom(before: LiveTuning): List<String> = LINES.mapNotNull { (label, show) ->
        val old = show(before)
        val new = show(this)
        if (old == new) null else "$label $old → $new"
    }

    private companion object {
        fun onOff(b: Boolean) = if (b) "on" else "off"
        fun slot(i: Int) = if (i < 0) "from callsign" else "${i + 1}"

        val LINES: List<Pair<String, (LiveTuning) -> String>> = listOf(
            "PLI interval" to { t -> "${t.pliBaseS} s" },
            "PLI minimum interval" to { t -> "${t.pliMinS} s" },
            "PLI distance" to { t -> "${t.pliDistanceM} m" },
            "PLI turn" to { t -> "${t.pliHeadingDeg}°" },
            "Re-send own messages" to { t -> onOff(t.resendOwn) },
            "Relay" to { t -> onOff(t.relay) },
            "Hold time" to { t -> "${t.repeatHoldMin} min" },
            "Most repeats" to { t -> "${t.repeatMax}" },
            "Repeat gap" to { t -> "${t.repeatGapS} s" },
            "Repeats per 10 minutes" to { t -> "${t.repeatBudget}" },
            "TXDELAY" to { t -> "${t.txDelayMs} ms" },
            "TXTAIL" to { t -> "${t.txTailMs} ms" },
            "TX audio level" to { t -> "${t.txLevel}%" },
            "TX timeout" to { t -> "${t.txTimeoutS} s" },
            "Slot time" to { t -> "${t.slotTimeMs} ms" },
            "Persistence" to { t -> "${t.persistence}" },
            "Busy threshold" to { t -> "${t.energyThreshold}%" },
            "FX.25" to { t -> if (t.fx25CheckBytes == 0) "off" else "${t.fx25CheckBytes} check bytes" },
            "Time slots" to { t -> onOff(t.slotted) },
            "Slot length" to { t -> "${t.slotLengthMs} ms" },
            "Slot count" to { t -> "${t.slotCount}" },
            "Own slot" to { t -> slot(t.slotIndex) },
            "GNSS time" to { t -> onOff(t.gnssTime) },
            "Alert receipts" to { t -> onOff(t.alertReceipts) },
            "Chat receipts" to { t -> onOff(t.chatReceipts) },
        )
    }
}

/** A named group of settings that only take effect when the gateway starts, for the restart prompt. */
class RestartGroup<T>(val label: String, val values: (T) -> Any?)

object RestartCheck {
    /** Shown when a start-only setting outside every named group changed. */
    const val OTHER = "Other settings"

    /**
     * The labels of the [groups] whose values differ between what the gateway is [running] with
     * and the settings saved [now]. [restartFieldsEqual] is the caller's full comparison of every
     * start-only value: when it finds a difference no group names, [OTHER] is returned, so a
     * setting missing from the groups still asks for a restart.
     */
    fun <T> changes(groups: List<RestartGroup<T>>, running: T, now: T, restartFieldsEqual: Boolean): List<String> {
        val named = groups.filter { it.values(running) != it.values(now) }.map { it.label }
        return if (named.isEmpty() && !restartFieldsEqual) listOf(OTHER) else named
    }
}
