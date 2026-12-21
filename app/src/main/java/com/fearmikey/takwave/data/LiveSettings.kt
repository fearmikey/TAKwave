// SPDX-License-Identifier: GPL-3.0-or-later
package com.fearmikey.takwave.data

import com.fearmikey.takwave.core.settings.LiveTuning
import com.fearmikey.takwave.core.settings.RestartCheck
import com.fearmikey.takwave.core.settings.RestartGroup

/*
 * Which settings a running gateway applies at once and which wait for a restart (DECISIONS 176).
 *
 * Applied at once, on their next use (LiveTuning): PLI interval, minimum interval, distance and
 * turn; store and forward (re-send, relay, hold time, repeats, gap, budget); TXDELAY, TXTAIL, TX
 * audio level, TX timeout, slot time, persistence, busy threshold, FX.25, time slots, GNSS time,
 * and the alert and chat receipt switches.
 *
 * At the next start: callsign and SSID, TAK port and LAN access, the radio interface and
 * everything about it (KISS host, Bluetooth and USB devices, P25/DMR/D-STAR/NXDN settings,
 * pacing, raw data log), audio devices, PTT, and encryption (mode, cipher, passphrase, keys,
 * hidden callsign).
 *
 * Not read by the gateway at all: the setup guide's progress, the dismissed battery card, the
 * last "What's new" seen and the radio guide's answers.
 */

/** The values of these settings that a running gateway applies without a restart. */
val Settings.liveTuning: LiveTuning
    get() = LiveTuning(
        pliBaseS = pliBaseS,
        pliMinS = pliMinS,
        pliDistanceM = pliDistanceM,
        pliHeadingDeg = pliHeadingDeg,
        resendOwn = resendOwn,
        relay = relay,
        repeatHoldMin = repeatHoldMin,
        repeatMax = repeatMax,
        repeatGapS = repeatGapS,
        repeatBudget = repeatBudget,
        txDelayMs = txDelayMs,
        txTailMs = txTailMs,
        txLevel = txLevel,
        txTimeoutS = txTimeoutS,
        slotTimeMs = slotTimeMs,
        persistence = persistence,
        energyThreshold = energyThreshold,
        fx25CheckBytes = fx25.checkBytes,
        slotted = slotted,
        slotLengthMs = slotLengthMs,
        slotCount = slotCount,
        slotIndex = slotIndex,
        gnssTime = timeSource == TimeSource.GNSS,
        alertReceipts = alertReceipts,
        chatReceipts = chatReceipts,
    )

/** These settings with the live values taken from [t]; everything else stays as it is. */
fun Settings.withLiveTuning(t: LiveTuning): Settings = copy(
    pliBaseS = t.pliBaseS,
    pliMinS = t.pliMinS,
    pliDistanceM = t.pliDistanceM,
    pliHeadingDeg = t.pliHeadingDeg,
    resendOwn = t.resendOwn,
    relay = t.relay,
    repeatHoldMin = t.repeatHoldMin,
    repeatMax = t.repeatMax,
    repeatGapS = t.repeatGapS,
    repeatBudget = t.repeatBudget,
    txDelayMs = t.txDelayMs,
    txTailMs = t.txTailMs,
    txLevel = t.txLevel,
    txTimeoutS = t.txTimeoutS,
    slotTimeMs = t.slotTimeMs,
    persistence = t.persistence,
    energyThreshold = t.energyThreshold,
    fx25 = Fx25Mode.of(t.fx25CheckBytes) ?: fx25,
    slotted = t.slotted,
    slotLengthMs = t.slotLengthMs,
    slotCount = t.slotCount,
    slotIndex = t.slotIndex,
    timeSource = if (t.gnssTime) TimeSource.GNSS else TimeSource.SYSTEM,
    alertReceipts = t.alertReceipts,
    chatReceipts = t.chatReceipts,
)

/** These settings with the ones the gateway never reads taken from [o]. */
private fun Settings.withUiOnlyFrom(o: Settings): Settings = copy(
    onboardingDone = o.onboardingDone,
    batteryPromptDismissed = o.batteryPromptDismissed,
    lastSeenVersionCode = o.lastSeenVersionCode,
    radioService = o.radioService,
    radioBand = o.radioBand,
    channelWidth = o.channelWidth,
    terrain = o.terrain,
)

/** Start-only settings by the name the restart prompt shows. */
private val RESTART_GROUPS: List<RestartGroup<Settings>> = listOf(
    RestartGroup("Callsign and SSID") { listOf(it.callsign, it.ssid) },
    RestartGroup("TAK server port and LAN access") { listOf(it.takPort, it.allowLan) },
    RestartGroup("Radio interface") { it.backend },
    RestartGroup("Audio devices") { listOf(it.inputDevice, it.outputDevice) },
    RestartGroup("PTT") {
        listOf(it.pttMethod, it.pttLine, it.pttInverted, it.pttDevice, it.btPttDevice, it.btPttPreset, it.btKeyCommand, it.btUnkeyCommand)
    },
    RestartGroup("KISS TNC") { listOf(it.kissHost, it.kissPort, it.kissBtDevice, it.kissBtLink) },
    RestartGroup("P25 radio") {
        listOf(it.p25Device, it.p25Link, it.p25BtDevice, it.p25Baud, it.p25Framing, it.p25LocalIp, it.p25RadioIp, it.p25Destinations, it.p25Port, it.p25AutoDetect)
    },
    RestartGroup("DMR radio") {
        listOf(
            it.dmrDevice, it.dmrLocalIp, it.dmrRadioIp, it.dmrAutoAddresses, it.dmrTalkgroup, it.dmrRadioIds, it.dmrCaiNetwork,
            it.dmrCaiGroupNetwork, it.dmrPort, it.dmrVendor, it.dmrGroupDelivery, it.dmrCustomDestinations,
        )
    },
    RestartGroup("D-STAR or NXDN radio") {
        listOf(it.serialRadioType, it.serialRadioLink, it.serialRadioUsbDevice, it.serialRadioUsbPort, it.serialRadioBaud, it.serialRadioBtDevice, it.serialEncoding)
    },
    RestartGroup("Radio pacing and raw data log") { listOf(it.radioDataBps, it.radioKeyUpMs, it.radioDataLog) },
    RestartGroup("Encryption") { listOf(it.encryption, it.cipher, it.passphrase, it.hideCallsign) },
)

/**
 * What changed since the gateway started with [running] that only takes effect after a restart,
 * by name; empty when every change so far is already in use.
 */
fun Settings.restartChangesFrom(running: Settings): List<String> {
    val equal = withLiveTuning(running.liveTuning).withUiOnlyFrom(running) == running
    return RestartCheck.changes(RESTART_GROUPS, running, this, equal)
}
