// SPDX-License-Identifier: GPL-3.0-or-later
package com.fearmikey.takwave.core.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DisplayTextTest {
    @Test
    fun remoteSubmixAndFmTunerAreHidden() {
        // The two entries QA saw as "Audio device (type 25)" and "(type 16)" on the emulator.
        assertNull(AudioDeviceNames.label("25:sdk_gphone64_x86_64"))
        assertNull(AudioDeviceNames.label("16:sdk_gphone64_x86_64"))
        assertFalse(AudioDeviceNames.shown(18))
    }

    @Test
    fun knownTypesGetNames() {
        assertEquals("Built-in microphone: Pixel 8", AudioDeviceNames.label("15:Pixel 8"))
        assertEquals("USB audio: Digirig", AudioDeviceNames.label("11:Digirig"))
        assertEquals("Bluetooth LE headset: Buds", AudioDeviceNames.label("26:Buds"))
    }

    @Test
    fun unknownTypesGetAGenericNameNotANumber() {
        assertEquals("Other audio device: X", AudioDeviceNames.label("99:X"))
        assertEquals("USB audio", AudioDeviceNames.label("11:"))
        assertEquals("not-a-key", AudioDeviceNames.label("not-a-key"))
    }

    @Test
    fun placeholderCallsigns() {
        assertTrue(StationText.isPlaceholder("N0CALL"))
        assertTrue(StationText.isPlaceholder("n0call-9"))
        assertTrue(StationText.isPlaceholder("NOCALL"))
        assertFalse(StationText.isPlaceholder("N0CALX"))
        assertFalse(StationText.isPlaceholder("W1AW"))
    }

    @Test
    fun serverTextListsReachableAddresses() {
        assertEquals("Server 127.0.0.1:8099 (TCP, plain CoT XML)", StationText.serverText(false, listOf("192.168.1.5"), 8099))
        val lan = StationText.serverText(true, listOf("192.168.1.5", "10.0.0.2", "192.168.1.5"), 8099)
        assertTrue(lan, lan.contains("192.168.1.5:8099 or 10.0.0.2:8099"))
        assertFalse(lan.contains("0.0.0.0"))
        assertTrue(StationText.serverText(true, emptyList(), 8099).contains("No network address yet"))
    }
}
