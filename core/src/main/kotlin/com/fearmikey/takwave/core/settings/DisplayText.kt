// SPDX-License-Identifier: GPL-3.0-or-later
package com.fearmikey.takwave.core.settings

/**
 * Names for Android audio device types (the numbers of `android.media.AudioDeviceInfo.TYPE_*`),
 * for the audio device pickers. Types that can never be wired to a radio (the system's internal
 * capture of its own output, broadcast tuners, telephony) are hidden: picking one gives silence.
 */
object AudioDeviceNames {
    private val names = mapOf(
        1 to "Earpiece",
        2 to "Built-in speaker",
        3 to "Wired headset",
        4 to "Wired headphones",
        5 to "Analog line",
        6 to "Digital line",
        7 to "Bluetooth (voice)",
        8 to "Bluetooth (media)",
        9 to "HDMI",
        10 to "HDMI ARC",
        11 to "USB audio",
        12 to "USB accessory",
        13 to "Dock",
        15 to "Built-in microphone",
        19 to "Aux line",
        20 to "Network audio",
        21 to "Car audio",
        22 to "USB headset",
        23 to "Hearing aid",
        26 to "Bluetooth LE headset",
        27 to "Bluetooth LE speaker",
        29 to "HDMI eARC",
        30 to "Bluetooth LE broadcast",
        31 to "Analog dock",
    )

    /** FM transmitter, FM and TV tuners, telephony, the safe-volume speaker alias, remote submix, echo reference. */
    private val hidden = setOf(14, 16, 17, 18, 24, 25, 28)

    /** True when a device of [type] is offered at all. */
    fun shown(type: Int): Boolean = type !in hidden

    /** A readable name for [type]; unknown types get a generic one instead of a number. */
    fun name(type: Int): String = names[type] ?: "Other audio device"

    /**
     * Picker label for a stored device key (`type:productName`, as the app stores it), or null
     * when the device is hidden. A key that does not parse is shown as it is.
     */
    fun label(key: String): String? {
        val type = key.substringBefore(':').toIntOrNull() ?: return key
        if (!shown(type)) return null
        val product = key.substringAfter(':', "").trim()
        return if (product.isEmpty()) name(type) else "${name(type)}: $product"
    }
}

/** Texts about the station that the Status screen and the setup guide show. */
object StationText {
    /** Callsigns that example configurations ship with; not a real station. */
    private val placeholders = setOf("N0CALL", "NOCALL", "MYCALL")

    /** True for a callsign that is only a placeholder. Such a callsign may be set, but must not go on the air for real. */
    fun isPlaceholder(callsign: String): Boolean = callsign.trim().uppercase().substringBefore('-') in placeholders

    /**
     * Where ATAK and other TAK clients reach the gateway. With [allowLan] the server listens on
     * every interface, so it lists this phone's own address and its [lanAddresses] instead of
     * "0.0.0.0", which no client can connect to.
     */
    fun serverText(allowLan: Boolean, lanAddresses: List<String>, port: Int): String = when {
        !allowLan -> "Server 127.0.0.1:$port (TCP, plain CoT XML)"
        lanAddresses.isEmpty() ->
            "Server 127.0.0.1:$port on this phone (TCP, plain CoT XML). No network address yet: connect to Wi-Fi " +
                "or turn on the hotspot for LAN clients."
        else -> "Server 127.0.0.1:$port on this phone, " +
            lanAddresses.distinct().joinToString(" or ") { "$it:$port" } + " from the network (TCP, plain CoT XML)"
    }
}
