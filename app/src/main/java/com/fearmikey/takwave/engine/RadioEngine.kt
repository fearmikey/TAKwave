// SPDX-License-Identifier: GPL-3.0-or-later
package com.fearmikey.takwave.engine

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import androidx.core.content.ContextCompat
import com.fearmikey.takwave.audio.AndroidAudioSink
import com.fearmikey.takwave.audio.AndroidAudioSource
import com.fearmikey.takwave.audio.AudioDevices
import com.fearmikey.takwave.container
import com.fearmikey.takwave.core.codec.PacketCodec
import com.fearmikey.takwave.core.codec.PayloadCipher
import com.fearmikey.takwave.core.codec.PliMessage
import com.fearmikey.takwave.core.codec.ReceiptMessage
import com.fearmikey.takwave.core.codec.Role
import com.fearmikey.takwave.core.codec.Team
import com.fearmikey.takwave.core.gateway.Gateway
import com.fearmikey.takwave.core.gateway.NoteThrottle
import com.fearmikey.takwave.core.gateway.RxKind
import com.fearmikey.takwave.core.gateway.TxKind
import com.fearmikey.takwave.core.sched.ReceiptConfig
import com.fearmikey.takwave.core.gateway.summary
import com.fearmikey.takwave.core.io.FrameTransport
import com.fearmikey.takwave.core.io.KissLink
import com.fearmikey.takwave.core.io.KissStreamTransport
import com.fearmikey.takwave.core.io.KissTcpTransport
import com.fearmikey.takwave.core.io.NoPtt
import com.fearmikey.takwave.core.io.P25DataConfig
import com.fearmikey.takwave.core.io.P25DataTransport
import com.fearmikey.takwave.core.io.P25Line
import com.fearmikey.takwave.core.io.SerialDataTransport
import com.fearmikey.takwave.core.ip.Ipv4
import com.fearmikey.takwave.core.io.Ptt
import com.fearmikey.takwave.core.io.PttCommand
import com.fearmikey.takwave.core.io.SoftModemTransport
import com.fearmikey.takwave.core.modem.AfskModulator
import com.fearmikey.takwave.core.modem.Bell202
import com.fearmikey.takwave.core.sched.Clock
import com.fearmikey.takwave.core.sched.SlotConfig
import com.fearmikey.takwave.core.sched.SlotSchedule
import com.fearmikey.takwave.core.stats.ChannelEvent
import com.fearmikey.takwave.core.stats.ChannelStats
import com.fearmikey.takwave.data.Fx25Mode
import com.fearmikey.takwave.data.KeyFiles
import com.fearmikey.takwave.data.StateFile
import com.fearmikey.takwave.data.TimeSource
import com.fearmikey.takwave.data.EncryptionMode
import com.fearmikey.takwave.data.ModemBackend
import com.fearmikey.takwave.data.PttMethod
import com.fearmikey.takwave.data.SerialLinkKind
import com.fearmikey.takwave.data.label
import com.fearmikey.takwave.data.Settings
import com.fearmikey.takwave.data.liveTuning
import com.fearmikey.takwave.data.withLiveTuning
import com.fearmikey.takwave.core.settings.LiveTuning
import kotlin.math.roundToInt
import com.fearmikey.takwave.net.CotServer
import com.fearmikey.takwave.data.BluetoothKissLink
import com.fearmikey.takwave.ptt.BleKissLink
import com.fearmikey.takwave.ptt.BluetoothDevices
import com.fearmikey.takwave.ptt.BluetoothPtt
import com.fearmikey.takwave.ptt.SerialDevices
import com.fearmikey.takwave.ptt.SerialLinks
import com.fearmikey.takwave.ptt.SerialPtt
import com.fearmikey.takwave.usb.UsbNetDevices
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

enum class CalibrationTone { MARK, SPACE, ALTERNATING }

/**
 * The running gateway: TAK server + [Gateway] + frame transport, and the threads that move
 * frames between them.
 *
 * ```
 * TAK client --TCP--> CotServer --> Gateway.onClientEvent --> scheduler / queue
 *                                                                  |
 *                              tx thread: Gateway.nextFrame --> FrameTransport.send --> radio
 *                                         (Gateway.onSent, or onSendFailed puts it back)
 * radio --> FrameTransport listener --> Gateway.onRfFrame --> CotServer.sendToAll --> TAK clients
 * ```
 *
 * Built by the foreground service with a snapshot of the settings. Settings that are safe to change
 * while running reach it through [applyLiveSettings]; the rest take effect when the service is
 * restarted (DECISIONS 176). Nothing here runs on the main thread except [start], [stop] and
 * [applyLiveSettings], which only spawn or signal threads or hand values over.
 */
class RadioEngine(
    private val context: Context,
    startSettings: Settings,
    private val status: MutableStateFlow<RadioStatus>,
    private val log: PacketLog,
    private val keyFiles: KeyFiles,
    private val stateFile: StateFile,
    /** Writes a change to the stored settings (what auto-detection learned). */
    private val saveSettings: ((Settings) -> Settings) -> Unit = {},
) {
    /**
     * The settings this run uses: the snapshot it started with, with the live values
     * ([liveTuning]) as last applied and what auto-detection learned. Start-only values never
     * change here, so the radio, ports and callsign stay what the gateway was built with.
     */
    @Volatile private var settings: Settings = startSettings

    /** Orders changes to [settings] and keeps them from racing the start thread wiring the parts up. */
    private val liveLock = Any()

    /** Correction added to the phone clock to get GNSS time; 0 until a GNSS time is available. */
    @Volatile private var clockOffsetMs = 0L
    @Volatile private var timeInfo = ""
    private var slotInfo = ""
    private var lastGnssCheckMs = 0L
    private val radioClock = Clock { System.currentTimeMillis() + clockOffsetMs }

    @Volatile private var running = false
    @Volatile private var pttLost = false

    /**
     * Held while the start thread hands the radio its listener and starts the worker threads, and
     * while everything is released, so a stop that arrives in the middle of starting can never
     * leave a socket, the audio or a USB or Bluetooth link open behind it.
     */
    private val lifecycle = Any()

    /** Counted down once the start thread has finished and everything it opened has been closed again. */
    private val released = CountDownLatch(1)

    /** Set (with [lifecycle] held) when the start thread can no longer open anything. */
    private var startDone = false
    private val warnings = ArrayList<String>()

    @Volatile private var gateway: Gateway? = null
    @Volatile private var server: CotServer? = null
    @Volatile private var transport: FrameTransport? = null
    @Volatile private var softModem: SoftModemTransport? = null
    /** The KISS link (TCP or Bluetooth) when a TNC is the backend, to show whether it is up. */
    @Volatile private var kiss: KissStreamTransport? = null
    /** The digital radio's IP data link (P25 or MOTOTRBO) when that is the backend, to show whether it is up. */
    @Volatile private var ipRadio: P25DataTransport? = null
    /** A D-STAR or NXDN radio's serial data link when that is the backend, to show whether it is up. */
    @Volatile private var serialData: SerialDataTransport? = null
    private var warnedBadFrames = false
    /** Delivery failures a digital radio has reported, so each kind raises one warning. */
    private val reportedUndelivered = HashSet<String>()
    /** Written by the receive thread when it reopens a failed audio input. */
    @Volatile private var audioSource: AndroidAudioSource? = null
    /** Keeps refused client events from flooding the packet log. */
    private val rejectedNotes = NoteThrottle()
    private var audioSink: AndroidAudioSink? = null
    private var serialPtt: SerialPtt? = null
    private var bluetoothPtt: BluetoothPtt? = null
    private var txThread: Thread? = null
    private var tickThread: Thread? = null
    @Volatile private var backendInfo = ""
    private var cipherInfo = ""
    private var repeatInfo = ""

    private val stats = ChannelStats(Clock.SYSTEM)
    /** Stations and positions heard this session, for the after-action export (outlives the engine). */
    private val session = context.container.session
    private var lastSampleMs = 0L
    private var lastFecRecovered = 0L
    private var lastQueueDropped = 0

    /** Set once the previous run's store-and-forward state has been read, so an empty gateway never overwrites it. */
    @Volatile private var stateRestored = false
    private var lastSavedState: ByteArray? = null
    private var lastSaveMs = 0L

    /** Brings everything up on a worker thread (opening audio and USB can block). */
    fun start() {
        running = true
        session.reset(System.currentTimeMillis(), settings.address?.toString())
        status.value = RadioStatus(running = true, txTimeoutS = settings.txTimeoutS, settings = settings)
        Thread({ startBlocking() }, "takwave-start").start()
    }

    private fun startBlocking() {
        try {
            val address = settings.address
            if (address == null) warn("No valid callsign set. Receiving only; nothing will be transmitted.")

            var crypto: PayloadCipher? = null
            var canTransmit = address != null
            if (settings.encryption != EncryptionMode.OFF) {
                try {
                    crypto = keyFiles.buildCipher(settings)
                    info("Payload encryption ON: ${crypto?.description}. This is not permitted on amateur frequencies.")
                    if (crypto?.canDecrypt == false) warn("Send-only encryption: no private key is loaded, so encrypted traffic from others cannot be read.")
                } catch (e: Exception) {
                    // Never fall back to sending in the clear when the operator asked for encryption.
                    warn("Encryption is on but cannot be used: ${e.message}. Transmitting is disabled.")
                    canTransmit = false
                }
            }

            // Hiding needs a working cipher; when the cipher failed, transmitting is already off.
            val hideSource = settings.callsignHidden && crypto != null
            if (hideSource) {
                info(
                    "Callsign hidden: frames go out as ${Gateway.HIDDEN_SOURCE} with $address inside the encrypted payload. " +
                        "Identify your station by other means as your license requires.",
                )
            }
            cipherInfo = (crypto?.description ?: "") + if (hideSource) ", callsign hidden" else ""
            // A live change that lands while the parts are built is handed over once they are wired up.
            val builtWith = settings.liveTuning
            val gw = Gateway(
                clock = Clock.SYSTEM,
                source = if (canTransmit) address else null,
                codec = PacketCodec(crypto),
                pliConfig = builtWith.pliConfig(),
                repeatConfig = builtWith.repeatConfig(),
                hideSource = hideSource,
                receiptConfig = ReceiptConfig(alerts = settings.alertReceipts, chat = settings.chatReceipts),
            )
            gateway = gw
            restoreState(gw)
            repeatInfo = repeatInfoText()
            if (settings.relay) {
                info(
                    "Relay on: chat and markers heard from other stations are passed on, at most " +
                        "${settings.repeatBudget} repeats per 10 minutes.",
                )
            }

            val srv = CotServer(
                port = settings.takPort,
                allowLan = settings.allowLan,
                onEvent = { clientId, xml -> onClientEvent(clientId, xml) },
                onClientsChanged = { },
                onLog = { info(it) },
                catchUp = { gw.catchUpEvents() },
            )
            try {
                srv.start()
                synchronized(lifecycle) { server = srv }
            } catch (e: Exception) {
                warn("TAK server could not listen on port ${settings.takPort}: ${e.message}")
            }

            val tr = try {
                when (settings.backend) {
                    ModemBackend.SOFT -> buildSoftModem()
                    ModemBackend.KISS_TCP -> {
                        backendInfo = "KISS TNC ${settings.kissHost}:${settings.kissPort}"
                        if (settings.fx25 != Fx25Mode.OFF) info("FX.25 is set up in the TNC itself when using KISS; the FX.25 setting is not used.")
                        KissTcpTransport(settings.kissHost, settings.kissPort, onStatus = { info(it) }).also { kiss = it }
                    }
                    ModemBackend.KISS_BLUETOOTH -> buildBluetoothKiss()
                    ModemBackend.P25_DATA -> buildP25Data()
                    ModemBackend.DMR_DATA -> buildDmrData()
                    ModemBackend.SERIAL_DATA -> buildSerialData()
                }
            } catch (e: Exception) {
                warn("Radio interface failed to start: ${e.message}")
                null
            }
            synchronized(lifecycle) {
                transport = tr
                // stop() was called while we were still starting; the finally block below releases
                // what was opened, since the stop thread's release may have run before it was assigned.
                if (!running) return
                tr?.start { frame -> onRfFrame(frame) }
                if (tr != null) {
                    txThread = Thread({ transmitLoop(gw, tr) }, "takwave-tx").apply { isDaemon = true; start() }
                }
                tickThread = Thread({ tickLoop() }, "takwave-status").apply { isDaemon = true; start() }
            }
            synchronized(liveLock) { if (settings.liveTuning != builtWith) pushLiveSettings(builtWith) }
            info("Gateway started as ${address ?: "(no callsign)"}; $backendInfo")
            if (tr != null && softModem == null) {
                info(
                    "This radio or TNC keys itself and does not tell TAKwave when it transmits: TX in this log means " +
                        "a packet was handed to it, not that it went out on the air.",
                )
            }
        } catch (e: Exception) {
            Log.e(TAG, "start failed", e)
            warn("Start failed: ${e.message}")
            publish()
        } finally {
            synchronized(lifecycle) {
                startDone = true
                // A start that stop() overtook releases what it opened itself.
                if (!running) releaseAll()
            }
        }
    }

    private fun buildSoftModem(): FrameTransport {
        check(ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            "microphone permission has not been granted"
        }
        val input = AudioDevices.findInput(context, settings.inputDevice)
        val output = AudioDevices.findOutput(context, settings.outputDevice)
        if (settings.inputDevice.isNotEmpty() && input == null) warn("Selected audio input is not connected; using the default input.")
        if (settings.outputDevice.isNotEmpty() && output == null) warn("Selected audio output is not connected; using the default output.")

        val ptt: Ptt = when (settings.pttMethod) {
            PttMethod.SERIAL -> try {
                SerialPtt.open(context, settings.pttDevice, settings.pttLine, settings.pttInverted).also { serialPtt = it }
            } catch (e: Exception) {
                // Without working PTT a transmission would just be audio into an unkeyed radio.
                pttLost = true
                // A USB sound card without any serial adapter is most likely a cable that keys the radio itself.
                val hint = if (SerialDevices.list(context).isEmpty() && AudioDevices.hasUsbAudio(context)) {
                    " A USB sound card is connected but it has no serial port. If it is a cable that keys the radio " +
                        "from the audio, such as the BTECH APRS-K1 PRO, set the PTT method to VOX and leave the radio's own VOX off."
                } else {
                    ""
                }
                warn("Serial PTT unavailable: ${e.message}. Transmitting is disabled.$hint")
                NoPtt
            }
            PttMethod.BLUETOOTH -> try {
                val key = try {
                    PttCommand.parse(settings.btKeyText)
                } catch (e: IllegalArgumentException) {
                    error("the key command is not valid (${e.message})")
                }
                val unkey = try {
                    PttCommand.parse(settings.btUnkeyText)
                } catch (e: IllegalArgumentException) {
                    error("the unkey command is not valid (${e.message})")
                }
                BluetoothPtt.open(context, settings.btPttDevice, key, unkey) { onBluetoothPttLost() }.also { bluetoothPtt = it }
            } catch (e: Exception) {
                // Same rule as serial PTT: never play audio into a radio that cannot be keyed.
                pttLost = true
                warn("Bluetooth PTT unavailable: ${e.message}. Transmitting is disabled.")
                NoPtt
            }
            PttMethod.VOX, PttMethod.NONE -> NoPtt
        }
        val source = AndroidAudioSource(context, input).also { audioSource = it }
        val sink = AndroidAudioSink(output).also { audioSink = it }
        backendInfo = softModemInfo()
        val slots = if (settings.slotted) buildSlots() else null
        return SoftModemTransport(
            source, sink, ptt,
            clock = radioClock,
            config = settings.liveTuning.modemConfig(slots),
            // A failed input (USB sound card unplugged, microphone taken) is opened again, preferring the chosen device.
            reopenSource = {
                AndroidAudioSource(context, AudioDevices.findInput(context, settings.inputDevice)).also { audioSource = it }
            },
            onInputStatus = { message, problem -> log.add(if (problem) LogKind.ERROR else LogKind.INFO, message) },
        ).also { softModem = it }
    }

    /**
     * A radio with a built-in KISS TNC (for example the BTECH UV-PRO) or a Bluetooth TNC, reached
     * over a classic Bluetooth serial link or the Bluetooth LE KISS service. The TNC keys the radio
     * itself, so there is no PTT to manage here: a frame cut off by a dropped link is never sent.
     */
    private fun buildBluetoothKiss(): FrameTransport {
        val address = settings.kissBtDevice
        check(address.isNotEmpty()) { "no Bluetooth TNC has been chosen (Settings > Radio & audio)" }
        if (!BluetoothDevices.hasPermission(context)) {
            warn("The Nearby devices (Bluetooth) permission has not been granted, so the Bluetooth TNC cannot be reached.")
        }
        val label = BluetoothDevices.known(context).firstOrNull { it.address.equals(address, ignoreCase = true) }?.label ?: address
        val linkMode = settings.kissBtLink
        backendInfo = "KISS TNC over Bluetooth" + (if (linkMode == BluetoothKissLink.BLE) " LE" else "") + ": $label"
        if (settings.fx25 != Fx25Mode.OFF) info("FX.25 is up to the TNC when using KISS; the FX.25 setting is not used.")
        // With Automatic, what worked last is tried first on the next reconnect.
        val lastWorked = AtomicReference<BluetoothKissLink?>(null)
        return KissStreamTransport("Bluetooth TNC $label", onStatus = { info(it) }) {
            when (linkMode) {
                BluetoothKissLink.CLASSIC -> BluetoothDevices.openLink(context, address) { info(it) }
                BluetoothKissLink.BLE -> BleKissLink.open(context, address)
                BluetoothKissLink.AUTO -> openBluetoothKissAuto(address, lastWorked)
            }
        }.also { kiss = it }
    }

    /**
     * Automatic link choice: a Bluetooth LE-only device (or one picked in the BLE chooser) gets the
     * BLE KISS service; anything else gets classic serial first and BLE if that fails.
     */
    private fun openBluetoothKissAuto(address: String, lastWorked: AtomicReference<BluetoothKissLink?>): KissLink {
        val device = BluetoothDevices.resolve(context, address, allowFound = true)
        // Devices found with the BLE chooser are not paired, so classic serial cannot reach them.
        val leOnly = BluetoothDevices.typeOf(device) == android.bluetooth.BluetoothDevice.DEVICE_TYPE_LE ||
            BluetoothDevices.known(context).any { it.address.equals(address, ignoreCase = true) && !it.paired }
        val order = when {
            leOnly -> listOf(BluetoothKissLink.BLE)
            lastWorked.get() == BluetoothKissLink.BLE -> listOf(BluetoothKissLink.BLE, BluetoothKissLink.CLASSIC)
            else -> listOf(BluetoothKissLink.CLASSIC, BluetoothKissLink.BLE)
        }
        val failures = ArrayList<String>()
        for (mode in order) {
            try {
                val link = if (mode == BluetoothKissLink.BLE) BleKissLink.open(context, address)
                else BluetoothDevices.openLink(context, address) { info(it) }
                if (lastWorked.getAndSet(mode) != mode && order.size > 1) {
                    info("Bluetooth TNC: connected over " + if (mode == BluetoothKissLink.BLE) "Bluetooth LE." else "classic Bluetooth serial.")
                }
                return link
            } catch (e: Exception) {
                failures.add(e.message ?: e.javaClass.simpleName)
            }
        }
        error(failures.distinct().joinToString("; "))
    }

    /**
     * A P25 radio (for example a Motorola ASTRO 25 portable with the packet data option) on a
     * serial data cable. TAKwave talks PPP or SLIP to it and sends each frame as a UDP datagram;
     * the radio's own P25 modem carries it and keys the transmitter, so there is no PTT to manage
     * here. A frame cut off by a dropped link is discarded by the radio.
     *
     * With auto-detect on, every (re)connect first probes the port for the baud rate and framing
     * (the last ones found are tried first, so this is quick once known) and the result, and the
     * addresses PPP negotiates, are written back to the settings.
     */
    private fun buildP25Data(): FrameTransport {
        settings.p25Problem?.let { error(it.removeSuffix(".").replaceFirstChar { c -> c.lowercase() }) }
        val (bps, keyUp) = settings.radioPacing
        val config = P25DataConfig(
            destinations = Ipv4.parseList(settings.p25Destinations)!!,
            port = settings.p25Port,
            throughputBps = bps,
            keyUpMs = keyUp,
        )
        val targets = config.destinations.joinToString { if (it == Ipv4.BROADCAST) "broadcast" else Ipv4.format(it) }
        fun describe(s: Settings) = "P25 packet data (${s.p25Framing.name}, " +
            (if (s.p25Link == SerialLinkKind.BLUETOOTH) "Bluetooth serial" else "${s.p25Baud} baud") + ") to $targets" +
            if (s.p25AutoDetect) ", auto-detect" else ""
        if (settings.p25Link == SerialLinkKind.BLUETOOTH && !BluetoothDevices.hasPermission(context)) {
            warn("The Nearby devices (Bluetooth) permission has not been granted, so the radio's Bluetooth adapter cannot be reached.")
        }
        backendInfo = describe(settings)
        if (settings.fx25 != Fx25Mode.OFF) info("FX.25 is not used with P25 packet data; the radio does its own error correction.")
        if (config.destinations.size > 1) {
            info("P25 packet data: every frame is sent once per destination (${config.destinations.size}), which multiplies air time.")
        }
        // What this run has learned about the radio; starts from the stored settings. Read and
        // written from the transport's reader and ticker threads.
        val known = AtomicReference(settings)
        logPacing()
        return P25DataTransport(
            "P25 radio", config,
            onStatus = { info(it) },
            onIgnored = radioDataLogger(),
            onUndelivered = { message ->
                onUndelivered(
                    message,
                    "Check the destination addresses and the radio's packet data programming: the \"i\" next to " +
                        "\"P25 radio packet data\" in Settings > Radio & audio lists what the radio needs.",
                )
            },
            onLinkUp = { local, radio ->
                val localText = Ipv4.format(local)
                val radioText = Ipv4.format(radio)
                val before = known.get()
                if (settings.p25AutoDetect && (before.p25LocalIp != localText || before.p25RadioIp != radioText)) {
                    known.set(before.copy(p25LocalIp = localText, p25RadioIp = radioText))
                    info("P25 radio: saved the negotiated addresses (phone $localText, radio $radioText).")
                    saveLearned { it.copy(p25LocalIp = localText, p25RadioIp = radioText) }
                }
            },
        ) {
            var s = known.get()
            val bluetooth = s.p25Link == SerialLinkKind.BLUETOOTH
            // An APX-style radio on USB is a network adapter; that wins over a serial port.
            val net = if (bluetooth) null else UsbNetDevices.find(context, s.p25Device)
            if (net != null) {
                val opened = UsbNetDevices.open(context, net)
                backendInfo = "P25 packet data over USB network (${opened.framing.label}) to $targets" +
                    if (s.p25AutoDetect) ", addresses from the radio" else ""
                return@P25DataTransport P25Line.usbNetwork(
                    opened,
                    opened.framing,
                    opened.mac,
                    Ipv4.parse(s.p25LocalIp)!!,
                    Ipv4.parse(s.p25RadioIp)!!,
                    useDhcp = s.p25AutoDetect,
                    maxTransferSize = opened.maxTransferSize,
                )
            }
            if (s.p25AutoDetect) {
                val found = SerialLinks.probe(context, s) { Log.d(TAG, "P25 probe: $it") }
                val updated = s.withP25Detected(found)
                if (updated != s) {
                    s = updated
                    known.set(updated)
                    backendInfo = describe(updated)
                    info(
                        "P25 radio detected: ${found.framing.name}" + (if (bluetooth) " over Bluetooth" else " at ${found.baud} baud") +
                            (found.radioAddress?.let { ", radio at ${Ipv4.format(it)}" } ?: "") + ". Saved.",
                    )
                    saveLearned { it.withP25Detected(found) }
                }
                // Many Bluetooth serial adapters need a moment before they accept the next connection.
                if (bluetooth) Thread.sleep(BT_REOPEN_DELAY_MS)
            }
            P25Line.serial(
                if (bluetooth) BluetoothDevices.openLink(context, s.p25BtDevice) { info(it) }
                else SerialLinks.open(context, s.p25Device, s.p25Baud),
                s.p25Framing,
                Ipv4.parse(s.p25LocalIp)!!,
                Ipv4.parse(s.p25RadioIp)!!,
            )
        }.also { ipRadio = it }
    }

    /**
     * A MOTOTRBO or Hytera (DMR) radio on its USB cable, which makes it a small network adapter (RNDIS).
     * Each frame goes as a UDP datagram to the talkgroup's address (a group data call) and to each
     * listed radio's address (individual data calls); the radio carries it over DMR and keys
     * itself, so there is no PTT to manage here. The radio only passes data on to the phone when
     * "Forward to PC" is on in its programming.
     */
    private fun buildDmrData(): FrameTransport {
        settings.dmrProblem?.let { error(it.removeSuffix(".").replaceFirstChar { c -> c.lowercase() }) }
        val (bps, keyUp) = settings.radioPacing
        val config = P25DataConfig(settings.dmrDestinations!!, settings.dmrPort, throughputBps = bps, keyUpMs = keyUp)
        logPacing()
        val targets = settings.dmrTargetsText
        val make = settings.dmrVendor.label
        backendInfo = "$make data to $targets" + if (settings.dmrAutoAddresses) ", addresses from the radio" else ""
        if (settings.fx25 != Fx25Mode.OFF) info("FX.25 is not used with DMR data; the radio does its own error correction.")
        if (config.destinations.size > 1) {
            info("$make data: every frame is sent once per destination (${config.destinations.size}), which multiplies air time.")
        }
        val known = AtomicReference(settings)
        return P25DataTransport(
            "$make radio", config,
            onStatus = { info(it) },
            onIgnored = radioDataLogger(),
            onUndelivered = { message ->
                onUndelivered(
                    message,
                    "Check the talkgroup, the radio IDs and the radio's data programming: the \"i\" next to " +
                        "\"DMR radio data\" in Settings > Radio & audio lists what the radio needs.",
                )
            },
            onLinkUp = { local, radio ->
                val localText = Ipv4.format(local)
                val radioText = Ipv4.format(radio)
                val before = known.get()
                if (settings.dmrAutoAddresses && (before.dmrLocalIp != localText || before.dmrRadioIp != radioText)) {
                    known.set(before.copy(dmrLocalIp = localText, dmrRadioIp = radioText))
                    info("$make radio: saved the addresses it handed out (phone $localText, radio $radioText).")
                    saveLearned { it.copy(dmrLocalIp = localText, dmrRadioIp = radioText) }
                }
            },
        ) {
            val s = known.get()
            val net = UsbNetDevices.find(context, s.dmrDevice)
                ?: error(
                    if (s.dmrDevice.isEmpty()) "no radio with a USB network link is plugged in"
                    else "the chosen radio (${s.dmrDevice}) is not plugged in",
                )
            val opened = UsbNetDevices.open(context, net)
            backendInfo = "$make data over USB (${opened.framing.label}) to $targets" +
                if (s.dmrAutoAddresses) ", addresses from the radio" else ""
            P25Line.usbNetwork(
                opened,
                opened.framing,
                opened.mac,
                Ipv4.parse(s.dmrLocalIp)!!,
                Ipv4.parse(s.dmrRadioIp)!!,
                useDhcp = s.dmrAutoAddresses,
                maxTransferSize = opened.maxTransferSize,
                multicastDelivery = s.dmrGroupDelivery,
            )
        }.also { ipRadio = it }
    }

    /**
     * A digital radio whose data port carries bytes over the air unchanged: Icom D-STAR in DV data
     * mode, or a Kenwood NX / Icom IDAS NXDN radio with transparent data, on a USB serial port (the
     * radio's own, or an RS-232 adapter on its data cable) or a Bluetooth serial link (the radio's
     * own, as on an ID-52 or IC-705, or a Bluetooth serial adapter). The radio keys itself when data
     * arrives, so there is no PTT to manage here.
     */
    private fun buildSerialData(): FrameTransport {
        settings.serialRadioProblem?.let { error(it.removeSuffix(".").replaceFirstChar { c -> c.lowercase() }) }
        val type = settings.serialRadioType
        val name = type.label.substringBefore(" (").substringBefore(",") + " radio"
        backendInfo = settings.serialRadioSummary
        if (settings.fx25 != Fx25Mode.OFF) info("FX.25 is not used with a digital radio's data port; each frame carries its own check instead.")
        if (settings.serialRadioLink == SerialLinkKind.BLUETOOTH && !BluetoothDevices.hasPermission(context)) {
            warn("The Nearby devices (Bluetooth) permission has not been granted, so the radio cannot be reached.")
        }
        val (bps, keyUp) = settings.radioPacing
        logPacing()
        return SerialDataTransport(
            name, bps, keyUp, settings.serialEncoding,
            onStatus = { info(it) },
            onDiagnostic = radioDataLogger(),
        ) {
            when (settings.serialRadioLink) {
                SerialLinkKind.USB -> SerialLinks.open(context, settings.serialRadioUsbDevice, settings.serialRadioBaud, settings.serialRadioUsbPort)
                SerialLinkKind.BLUETOOTH -> BluetoothDevices.openLink(context, settings.serialRadioBtDevice) { info(it) }
            }
        }.also { serialData = it }
    }

    /**
     * A P25 or DMR radio answered one of this station's packets with an ICMP error: it, or a host
     * beyond it, could not pass the packet on. This is the only feedback such a radio gives. The
     * packet was counted as sent when the radio took it, so it is counted as failed as well. The
     * first report of each kind becomes a warning with [advice]; repeats only go to the log.
     */
    private fun onUndelivered(message: String, advice: String) {
        stats.count(ChannelEvent.TX_FAILED)
        val first = synchronized(reportedUndelivered) { reportedUndelivered.add(message) }
        if (first) warn("$message. $advice") else log.add(LogKind.ERROR, message)
    }

    /** Logs the raw-data observations of a digital radio when the operator asked for them. */
    private fun radioDataLogger(): ((String) -> Unit)? =
        if (settings.radioDataLog) { message -> info(message) } else null

    private fun logPacing() {
        val (bps, keyUp) = settings.radioPacing
        val custom = settings.radioDataBps > 0 || settings.radioKeyUpMs >= 0
        info("Pacing: $bps bit/s plus $keyUp ms per transmission" + if (custom) " (set by hand)." else " (default for this radio).")
    }

    private fun buildSlots(): SlotConfig? {
        return try {
            val count = settings.slotCount
            val index = if (settings.slotIndex in 0 until count) settings.slotIndex
            else SlotSchedule.autoSlot(settings.address?.toString() ?: "", count)
            val config = SlotConfig(slotMs = settings.slotLengthMs, slotCount = count, slotIndex = index)
            slotInfo = "Time slot ${index + 1} of $count, ${settings.slotLengthMs / 1000.0} s each" +
                if (settings.slotIndex !in 0 until count) " (slot chosen from callsign)" else ""
            // The longest packet must fit a slot, or it would always spill into a neighbor's.
            val longestMs = settings.txDelayMs + settings.txTailMs + (272 * 8 * 1000L / 1200) * 7 / 6
            if (longestMs + config.guardMs > settings.slotLengthMs) {
                warn("The slot length is shorter than the longest packet (about ${longestMs / 100 / 10.0} s). Long chat messages will overrun their slot.")
            }
            if (settings.timeSource == TimeSource.GNSS) updateGnssOffset(force = true) else timeInfo = "phone clock"
            config
        } catch (e: IllegalArgumentException) {
            warn("Time slots are misconfigured (${e.message}); using plain carrier sensing.")
            null
        }
    }

    /**
     * Reads GNSS time from the platform (available when any app, typically ATAK, has the GPS
     * running) and records how far the phone clock is from it. Falls back to the phone clock.
     */
    private fun updateGnssOffset(force: Boolean = false) {
        val nowMs = System.currentTimeMillis()
        if (!force && nowMs - lastGnssCheckMs < GNSS_CHECK_PERIOD_MS) return
        lastGnssCheckMs = nowMs
        try {
            val gnss = android.os.SystemClock.currentGnssTimeClock().millis()
            clockOffsetMs = gnss - System.currentTimeMillis()
            timeInfo = "GNSS time (phone clock is off by ${-clockOffsetMs} ms)"
        } catch (e: Exception) {
            // No GNSS time yet. Keep the last offset if there was one.
            timeInfo = if (clockOffsetMs == 0L) "GNSS time unavailable, using phone clock" else "GNSS time lost, holding last correction"
        }
    }

    // ---- Data paths ----

    private fun onClientEvent(clientId: Int, xml: String) {
        val gw = gateway ?: return
        val outcome = gw.onClientEvent(xml)
        if (outcome.relay) server?.sendToAll(xml, exceptClientId = clientId)
        outcome.reply?.let { server?.sendTo(clientId, it) }
        val note = outcome.note ?: return
        Log.d(TAG, "client $clientId: $note")
        // Something the client meant for the air was refused: tell the operator, at most once per reason per 10 s.
        if (outcome.rejected) {
            val held = rejectedNotes.admit(note, System.currentTimeMillis()) ?: return
            info("TAK client $clientId: not sent: $note" + if (held > 0) " ($held more like this since the last report)" else "")
        }
    }

    private fun onRfFrame(frame: ByteArray) {
        val gw = gateway ?: return
        val outcome = gw.onRfFrame(frame)
        session.onRfOutcome(outcome, System.currentTimeMillis())
        val hex = PacketCodec.toHex(frame)
        if (outcome.xml != null && outcome.message != null) {
            val lock = when {
                outcome.hiddenSource -> " [encrypted, callsign hidden]"
                outcome.encrypted -> " [encrypted]"
                else -> ""
            }
            val via = if (outcome.relayed) " [relayed]" else ""
            val age = when {
                outcome.ageS <= 0 -> ""
                outcome.ageS < 120 -> " [sent ${outcome.ageS} s ago]"
                else -> " [sent ${outcome.ageS / 60} min ago]"
            }
            log.add(LogKind.RX, "${outcome.source}: ${outcome.message!!.summary()}$lock$via$age", hex, frame.size)
            server?.sendToAll(outcome.xml!!)
        } else if (outcome.message is ReceiptMessage && outcome.kind != RxKind.INVALID) {
            // A receipt: for this station's own alert or chat, say who confirmed what, here and in ATAK.
            val lock = if (outcome.encrypted) " [encrypted]" else ""
            val note = outcome.note?.let { " ($it)" } ?: ""
            log.add(LogKind.RX, "${outcome.source}: ${outcome.message!!.summary()}$lock$note", hex, frame.size)
            for (n in outcome.notices) {
                info(n.text)
                n.xml?.let { server?.sendToAll(it) }
            }
        } else {
            log.add(LogKind.RX, "${outcome.source ?: "?"}: dropped (${outcome.note})", hex, frame.size)
        }
        stats.count(
            when (outcome.kind) {
                RxKind.DELIVERED -> ChannelEvent.RX_DELIVERED
                RxKind.REPEAT -> ChannelEvent.RX_REPEAT
                RxKind.OTHER -> ChannelEvent.RX_OTHER
                RxKind.INVALID -> ChannelEvent.RX_INVALID
            },
        )
    }

    private fun transmitLoop(gw: Gateway, tr: FrameTransport) {
        var waitingNoted = false
        while (running) {
            try {
                // While the TNC or radio link is down, traffic stays queued (within its age limit) instead of failing.
                if (!tr.linkUp) {
                    if (!waitingNoted && gw.queueDepth > 0) {
                        waitingNoted = true
                        info("Link is down: ${gw.queueDepth} message(s) waiting to send. They go out when it is back, if not older than 2 minutes.")
                    }
                    Thread.sleep(IDLE_POLL_MS)
                    continue
                }
                waitingNoted = false
                val item = if (pttLost) null else gw.nextFrame()
                if (item == null) {
                    Thread.sleep(IDLE_POLL_MS)
                    continue
                }
                if (tr.send(item.frame)) {
                    gw.onSent(item)
                    stats.recordTx(tr.lastAirtimeMs, repeat = item.kind != TxKind.NEW)
                    val prefix = when (item.kind) {
                        TxKind.NEW -> ""
                        TxKind.RESEND -> "[resend] "
                        TxKind.RELAY -> "[relay] "
                    }
                    log.add(LogKind.TX, prefix + item.message.summary(), PacketCodec.toHex(item.frame), item.frame.size)
                } else {
                    stats.count(ChannelEvent.TX_FAILED)
                    val retry = gw.onSendFailed(item)
                    val outcome = if (retry) "will try again" else "dropped"
                    log.add(LogKind.ERROR, "TX failed: ${tr.lastError} (${item.message.summary()}); $outcome")
                    Thread.sleep(TX_RETRY_MS)
                }
            } catch (e: InterruptedException) {
                return
            } catch (e: Exception) {
                Log.e(TAG, "transmit loop", e)
                log.add(LogKind.ERROR, "TX error: ${e.message}")
            }
        }
    }

    private fun tickLoop() {
        while (running) {
            checkDamagedFrames()
            sampleStats()
            publish()
            val now = System.currentTimeMillis()
            if (now - lastSaveMs >= SAVE_PERIOD_MS) {
                lastSaveMs = now
                saveState()
            }
            try {
                Thread.sleep(STATUS_PERIOD_MS)
            } catch (e: InterruptedException) {
                return
            }
        }
    }

    /** Feeds the channel statistics: listening time (soft modem only) and counters kept elsewhere. */
    private fun sampleStats() {
        val now = System.currentTimeMillis()
        val elapsed = if (lastSampleMs == 0L) 0L else (now - lastSampleMs).coerceAtMost(1_000L)
        lastSampleMs = now
        val modem = softModem
        if (modem != null) {
            // While transmitting the receiver is deaf, so that time is neither busy nor idle.
            when (modem.state) {
                com.fearmikey.takwave.core.io.RfState.TX -> {}
                com.fearmikey.takwave.core.io.RfState.RX -> stats.sampleChannel(elapsed, busy = true)
                com.fearmikey.takwave.core.io.RfState.IDLE -> stats.sampleChannel(elapsed, busy = false)
            }
            val fec = modem.fecRecovered
            stats.count(ChannelEvent.RX_REPAIRED, (fec - lastFecRecovered).toInt())
            lastFecRecovered = fec
        }
        val dropped = gateway?.queueDropped ?: 0
        stats.count(ChannelEvent.QUEUE_DROPPED, dropped - lastQueueDropped)
        lastQueueDropped = dropped
    }

    // ---- Store-and-forward persistence ----

    private fun restoreState(gw: Gateway) {
        val saved = stateFile.read()
        if (saved != null) {
            val result = gw.restoreState(saved)
            if (result.held > 0) info("Store and forward: ${result.held} held message(s) restored from the last session.")
            result.note?.let { info("Store and forward: $it.") }
        }
        stateRestored = true
    }

    /** Writes held messages to storage when they changed. Called from the status thread and on stop. */
    @Synchronized
    private fun saveState() {
        val gw = gateway ?: return
        if (!stateRestored) return
        try {
            val state = gw.saveState()
            if (lastSavedState?.contentEquals(state) == true) return
            stateFile.write(state)
            lastSavedState = state
        } catch (e: Exception) {
            Log.w(TAG, "saving store-and-forward state", e)
        }
    }

    /** Warns once when a serial data radio keeps delivering frames that fail their check. */
    private fun checkDamagedFrames() {
        val bad = serialData?.badFrames ?: return
        if (bad < BAD_FRAME_WARNING || warnedBadFrames) return
        warnedBadFrames = true
        warn(
            "$bad damaged packets from the radio were dropped. If none get through, the radio may be changing " +
                "bytes: set Encoding to Text on every station (Settings > Radio & audio), and check that every radio " +
                "uses the same data mode and baud rate. \"Log raw radio data\" shows what arrives.",
        )
    }

    private fun publish() {
        if (settings.slotted && settings.timeSource == TimeSource.GNSS && softModem != null) updateGnssOffset()
        val tr = transport
        val gw = gateway
        gw?.localPosition?.let { session.onOwnPosition(it.first, it.second, System.currentTimeMillis()) }
        status.value = RadioStatus(
            running = running,
            clients = server?.clientCount ?: 0,
            rf = tr?.state ?: com.fearmikey.takwave.core.io.RfState.IDLE,
            linkUp = kiss?.connected ?: ipRadio?.connected ?: serialData?.connected,
            level = tr?.inputLevel ?: 0f,
            peak = softModem?.inputPeak ?: 0f,
            queueDepth = gw?.queueDepth ?: 0,
            heldCount = gw?.heldCount ?: 0,
            repeatInfo = repeatInfo,
            heard = gw?.heardStations() ?: emptyList(),
            localPosition = gw?.localPosition,
            softModem = softModem != null,
            txTimeoutS = settings.txTimeoutS,
            backendInfo = backendInfo + when {
                kiss?.connected == false || ipRadio?.connected == false || serialData?.connected == false -> " (not connected)"
                softModem?.inputProblem != null -> " (audio input failed, not receiving)"
                else -> ""
            },
            cipherInfo = cipherInfo,
            slotInfo = if (slotInfo.isEmpty()) "" else "$slotInfo; $timeInfo",
            // A failed audio input shows as a warning card until it works again.
            warnings = synchronized(warnings) { warnings.toList() } + listOfNotNull(softModem?.inputProblem),
            ownAlerts = gw?.ownAlerts() ?: emptyList(),
            heardAlerts = gw?.heardAlerts() ?: emptyList(),
            alertHeardBy = gw?.alertHeardBy() ?: emptyMap(),
            // Own chat messages and who confirmed them, while chat receipts are on or someone confirmed one.
            chatDeliveries = gw?.chatDeliveries()
                ?.takeIf { list -> settings.chatReceipts || list.any { it.deliveredTo.isNotEmpty() } }
                ?.take(STATUS_CHATS) ?: emptyList(),
            health = stats.snapshot(),
            settings = settings,
        )
    }

    // ---- Live settings (DECISIONS 176-178) ----

    /**
     * Applies what the operator changed in [saved] (the stored settings, passed on every change)
     * that is safe to change while running ([liveTuning]): the next PLI decision, repeat,
     * transmission and calibration tone use it; one already on the air keeps its values.
     * Start-only settings are left as the gateway started; the Settings screen asks for a restart.
     */
    fun applyLiveSettings(saved: Settings) {
        synchronized(liveLock) {
            val before = settings.liveTuning
            val after = saved.liveTuning
            if (after == before) return
            settings = settings.withLiveTuning(after)
            val dropped = pushLiveSettings(before)
            info(
                "Applied without restart: " + after.changesFrom(before).joinToString("; ") +
                    if (dropped > 0) ". $dropped held message(s) no longer allowed were dropped." else ".",
            )
        }
    }

    /**
     * Hands the live values in [settings] to the parts built so far; [before] is what they had, to
     * tell whether the time slots changed. Returns how many held messages were dropped. Called
     * with [liveLock] held.
     */
    private fun pushLiveSettings(before: LiveTuning): Int {
        val now = settings.liveTuning
        val dropped = gateway?.reconfigure(now.pliConfig(), now.repeatConfig(), now.receiptConfig()) ?: 0
        repeatInfo = repeatInfoText()
        softModem?.let { modem ->
            val slots = if (!now.slotsChangedFrom(before)) modem.config.slots else {
                slotInfo = ""
                if (settings.slotted) buildSlots() else null
            }
            modem.reconfigure(now.modemConfig(slots))
            backendInfo = softModemInfo()
        }
        return dropped
    }

    /** Stores what auto-detection learned, and records it as what this run uses (not a change waiting for a restart). */
    private fun saveLearned(transform: (Settings) -> Settings) {
        synchronized(liveLock) { settings = transform(settings) }
        saveSettings(transform)
    }

    private fun repeatInfoText(): String = when {
        settings.relay -> "Store and forward: relay station"
        settings.resendOwn -> "Store and forward: own messages"
        else -> ""
    }

    private fun softModemInfo(): String = "Soft modem, PTT: ${settings.pttMethod.label}" +
        if (settings.fx25 != Fx25Mode.OFF) ", FX.25 (${settings.fx25.checkBytes} check bytes)" else ""

    // ---- Calibration ----

    /** Keys the radio and sends a steady tone. Returns immediately; the result goes to the log. */
    fun sendTone(tone: CalibrationTone, seconds: Int) {
        val modem = softModem
        if (modem == null || pttLost) {
            log.add(LogKind.ERROR, "Calibration tone needs the soft modem with working PTT")
            return
        }
        Thread({
            val ms = seconds.coerceIn(1, maxOf(1, settings.txTimeoutS - 1)) * 1000
            val amplitude = settings.txLevel / 100.0
            val modulator = AfskModulator()
            val audio = when (tone) {
                CalibrationTone.MARK -> modulator.tone(Bell202.MARK_HZ, ms, amplitude)
                CalibrationTone.SPACE -> modulator.tone(Bell202.SPACE_HZ, ms, amplitude)
                CalibrationTone.ALTERNATING -> modulator.alternatingTones(ms, amplitude)
            }
            if (modem.sendRaw(audio)) log.add(LogKind.TX, "Calibration tone ${tone.name} for ${ms / 1000} s at ${(amplitude * 100).roundToInt()}% level")
            else log.add(LogKind.ERROR, "Calibration tone failed: ${modem.lastError}")
        }, "takwave-tone").start()
    }

    /** Queues one PLI that identifies this station at the last local position. Refused while no position is known. */
    fun sendTestPli() {
        val gw = gateway
        val address = settings.address
        if (gw == null || address == null) {
            log.add(LogKind.ERROR, "Test PLI needs a running gateway and a callsign")
            return
        }
        // Without a position it would go out as 0,0: a marker off West Africa on every teammate's map.
        val pos = gw.localPosition ?: run {
            log.add(LogKind.ERROR, "Test PLI not sent: no position yet. Connect ATAK (with GPS or a set position) first.")
            // Short enough for a two-line toast: Android 12+ cuts toast text off after two lines.
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                android.widget.Toast.makeText(context, "Test PLI not sent: no position from ATAK yet", android.widget.Toast.LENGTH_LONG).show()
            }
            return
        }
        val pli = PliMessage(
            uid = "TAKWAVE-$address",
            callsign = address.toString(),
            cotType = "a-f-G-U-C",
            latE7 = (pos.first * 1e7).toLong().toInt(),
            lonE7 = (pos.second * 1e7).toLong().toInt(),
            team = Team.CYAN,
            role = Role.TEAM_MEMBER,
            intervalS = settings.pliBaseS,
        )
        if (gw.enqueue(pli)) log.add(LogKind.INFO, "Test PLI queued")
        else log.add(LogKind.ERROR, "Test PLI refused: transmitting is disabled or the queue is full")
    }

    // ---- Safety and shutdown ----

    /** Called when a USB device is unplugged. Stops transmitting if it was the PTT adapter. */
    fun onUsbDetached(deviceKey: String) {
        val ptt = serialPtt ?: return
        if (ptt.deviceKey != deviceKey) return
        pttLost = true
        try {
            ptt.unkey()
        } catch (e: Exception) {
            // The adapter is gone; its control lines dropped with it.
        }
        ptt.close()
        softModem?.let { _ -> audioSink?.abort() }
        warn("PTT adapter unplugged. Transmitting is disabled until the service is restarted.")
    }

    /**
     * Called from the Bluetooth PTT thread when the serial link drops. The unkey command can no
     * longer reach the radio, so all that can be done is to stop sending audio and stop keying.
     */
    private fun onBluetoothPttLost() {
        pttLost = true
        audioSink?.abort()
        if (running) warn("Bluetooth PTT link lost. Transmitting is disabled until the service is restarted.")
    }

    fun stop() {
        if (!running) return
        running = false
        txThread?.interrupt()
        tickThread?.interrupt()
        // Closing the transport unkeys PTT first thing; do it off the main thread.
        Thread({ synchronized(lifecycle) { releaseAll() } }, "takwave-stop").start()
        status.value = RadioStatus(running = false)
        log.add(LogKind.INFO, "Gateway stopped")
    }

    /**
     * Waits until everything this engine opened (TAK server port, audio, USB and Bluetooth links)
     * has been closed after [stop]. A new engine calls this on the old one before it opens the same
     * devices. Returns false on timeout.
     */
    fun awaitReleased(timeoutMs: Long): Boolean = released.await(timeoutMs, TimeUnit.MILLISECONDS)

    /**
     * Closes everything that has been opened so far and forgets it, so a second call closes
     * nothing twice. Called with [lifecycle] held, from the stop thread or from a start that
     * [stop] overtook.
     */
    private fun releaseAll() {
        transport?.let { tr -> try { tr.close() } catch (e: Exception) { Log.w(TAG, "transport close", e) } }
        transport = null
        // After the transmitter is released: keep what store and forward was holding for next time.
        saveState()
        serialPtt?.let { p -> try { p.close() } catch (e: Exception) { Log.w(TAG, "ptt close", e) } }
        serialPtt = null
        bluetoothPtt?.let { p -> try { p.close() } catch (e: Exception) { Log.w(TAG, "bluetooth ptt close", e) } }
        bluetoothPtt = null
        server?.let { srv -> try { srv.stop() } catch (e: Exception) { Log.w(TAG, "server stop", e) } }
        server = null
        audioSource?.let { a -> try { a.close() } catch (e: Exception) { Log.w(TAG, "audio in close", e) } }
        audioSource = null
        audioSink?.let { a -> try { a.close() } catch (e: Exception) { Log.w(TAG, "audio out close", e) } }
        audioSink = null
        if (!running && startDone) released.countDown()
    }

    private fun info(message: String) = log.add(LogKind.INFO, message)

    private fun warn(message: String) {
        synchronized(warnings) { warnings.add(message) }
        log.add(LogKind.ERROR, message)
    }

    private companion object {
        const val TAG = "TAKwave"
        const val IDLE_POLL_MS = 100L
        /** Own chat messages listed with their receipts on the Status screen. */
        const val STATUS_CHATS = 5

        /** Pause after a failed send before the next try, so a failing link is not hammered. */
        const val TX_RETRY_MS = 2_000L
        const val STATUS_PERIOD_MS = 100L
        const val GNSS_CHECK_PERIOD_MS = 30_000L
        const val SAVE_PERIOD_MS = 30_000L

        /** Damaged frames from a serial data radio before the operator is told how to fix it. */
        const val BAD_FRAME_WARNING = 5

        /** Pause between closing a Bluetooth serial link after detection and opening it again. */
        const val BT_REOPEN_DELAY_MS = 500L
    }
}
