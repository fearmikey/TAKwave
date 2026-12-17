// SPDX-License-Identifier: GPL-3.0-or-later
package com.fearmikey.takwave.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import com.fearmikey.takwave.MainActivity
import com.fearmikey.takwave.R
import com.fearmikey.takwave.container
import com.fearmikey.takwave.core.io.RfState
import com.fearmikey.takwave.data.ModemBackend
import com.fearmikey.takwave.data.Settings
import com.fearmikey.takwave.engine.LogKind
import com.fearmikey.takwave.engine.RadioEngine
import com.fearmikey.takwave.engine.RadioStatus
import com.fearmikey.takwave.ptt.SerialDevices
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Foreground service that keeps the gateway alive when the UI is closed. It holds a partial wake
 * lock, shows a persistent notification, and makes sure the transmitter is released when it is
 * destroyed or the PTT adapter is unplugged.
 */
class TakwaveService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var wakeLock: PowerManager.WakeLock? = null
    private var engine: RadioEngine? = null
    private var receiverRegistered = false
    /** Set from the first start request until the engine exists, so a second request cannot build a second engine. */
    private var starting = false
    private var lastNotificationText = ""
    private val alertNotifications by lazy { AlertNotifications(this) }

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != UsbManager.ACTION_USB_DEVICE_DETACHED) return
            val device = IntentCompat.getParcelableExtra(intent, UsbManager.EXTRA_DEVICE, UsbDevice::class.java) ?: return
            engine?.onUsbDetached(SerialDevices.keyOf(device))
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        // The Start button, a restart and a USB attach can all ask at nearly the same time.
        if (engine != null || starting) return START_NOT_STICKY
        starting = true

        createChannel()
        scope.launch {
            val settings = container.settingsStore.settings.first()
            if (!enterForeground(settings)) {
                starting = false
                stopSelf()
                return@launch
            }
            // Only once in the foreground (Android allows a few seconds for that): let the previous
            // engine finish closing the TAK port, audio and USB or Bluetooth links before reopening them.
            container.stoppingEngine?.let { old ->
                val done = withContext(Dispatchers.IO) { old.awaitReleased(RELEASE_WAIT_MS) }
                if (!done) container.log.add(LogKind.ERROR, "The previous gateway is still closing its devices; starting anyway.")
                if (container.stoppingEngine === old) container.stoppingEngine = null
            }
            acquireWakeLock()
            ContextCompat.registerReceiver(
                this@TakwaveService, usbReceiver, IntentFilter(UsbManager.ACTION_USB_DEVICE_DETACHED),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            receiverRegistered = true
            val e = RadioEngine(
                applicationContext, settings, container.status, container.log, container.keyFiles, container.stateFile,
                saveSettings = { transform -> scope.launch { container.settingsStore.update(transform) } },
            )
            engine = e
            container.engine = e
            starting = false
            e.start()
            // Settings that are safe to change while running reach the gateway at once (DECISIONS 176).
            launch(Dispatchers.Default) { container.settingsStore.settings.collect { e.applyLiveSettings(it) } }
            while (true) {
                val status = container.status.value
                updateNotification(status)
                alertNotifications.update(status.heardAlerts, status.localPosition, System.currentTimeMillis())
                delay(NOTIFICATION_PERIOD_MS)
            }
        }
        // Not sticky: a microphone foreground service may not be restarted from the background.
        return START_NOT_STICKY
    }

    /** Returns false when the system refuses the foreground start. */
    private fun enterForeground(settings: Settings): Boolean {
        val micGranted = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        if (settings.backend == ModemBackend.SOFT && micGranted && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        }
        val notification = buildNotification("Starting")
        return try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type)
            true
        } catch (e: Exception) {
            Log.e(TAG, "startForeground refused", e)
            container.log.add(LogKind.ERROR, "Android refused to start the foreground service: ${e.message}")
            false
        }
    }

    private fun acquireWakeLock() {
        val pm = getSystemService(PowerManager::class.java)
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TAKwave:gateway").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun createChannel() {
        val channel = NotificationChannel(CHANNEL_ID, getString(R.string.notification_channel), NotificationManager.IMPORTANCE_LOW)
        channel.description = getString(R.string.notification_channel_description)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        alertNotifications.createChannel()
    }

    private fun buildNotification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, TakwaveService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_wave)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .addAction(0, getString(R.string.notification_stop), stop)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun updateNotification(status: RadioStatus) {
        // A radio or TNC that keys itself never reports TX or RX; show whether its link is up instead.
        val state = status.linkUp?.let { if (it) "Radio link up" else "No radio link" } ?: when (status.rf) {
            RfState.IDLE -> "Idle"
            RfState.RX -> "Receiving"
            RfState.TX -> "Transmitting"
        }
        val clients = if (status.clients == 1) "1 TAK client" else "${status.clients} TAK clients"
        val last = status.heard.firstOrNull()?.let { h ->
            val ageS = (System.currentTimeMillis() - h.lastHeardMs) / 1000
            // Minute resolution keeps the notification from being rewritten every few seconds.
            "last heard ${h.source} " + if (ageS < 60) "just now" else "${ageS / 60} min ago"
        } ?: "nothing heard yet"
        // ATAK raises the alarm itself; the notification just makes sure the alert is not missed here.
        val alert = (status.ownAlerts.firstOrNull()?.let { "Sending ${it.kind.label}" }
            ?: status.heardAlerts.firstOrNull()?.let { "EMERGENCY: ${it.message.kind.label} from ${it.message.text.ifEmpty { it.source }}" })
        val text = listOfNotNull(alert, state, clients, last).joinToString(" · ")
        if (text == lastNotificationText) return
        lastNotificationText = text
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification(text))
    }

    override fun onDestroy() {
        // Releases PTT, audio and sockets (on a worker thread; the next engine waits for it).
        engine?.let { e ->
            container.stoppingEngine = e
            e.stop()
        }
        engine = null
        container.engine = null
        // Nothing keeps an alert notification current once the gateway stops listening.
        alertNotifications.clear()
        if (receiverRegistered) unregisterReceiver(usbReceiver)
        wakeLock?.let { if (it.isHeld) it.release() }
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "TAKwave"
        private const val CHANNEL_ID = "gateway"
        private const val NOTIFICATION_ID = 1
        private const val NOTIFICATION_PERIOD_MS = 2_000L
        /** Longest wait for the previous engine to close its devices before a new one starts. */
        private const val RELEASE_WAIT_MS = 5_000L
        /** Longest wait for the stopped service to be destroyed during a restart. */
        private const val STOP_WAIT_MS = 3_000L
        const val ACTION_STOP = "com.fearmikey.takwave.STOP"

        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, TakwaveService::class.java))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, TakwaveService::class.java))
        }

        /**
         * Stops the gateway and starts it again with the current settings. Runs on the app scope, so
         * it completes even if the screen that asked goes away. The new service waits for the old
         * engine to release its devices, so no fixed delay is needed. [then] runs after the start request.
         */
        fun restart(context: Context, then: () -> Unit = {}) {
            val app = context.applicationContext
            val container = app.container
            container.appScope.launch {
                stop(app)
                // Wait for onDestroy, so the start below creates a new instance instead of reaching the old one.
                withTimeoutOrNull(STOP_WAIT_MS) { while (container.engine != null) delay(50) }
                start(app)
                then()
            }
        }
    }
}
