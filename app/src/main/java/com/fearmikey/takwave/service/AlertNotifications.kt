// SPDX-License-Identifier: GPL-3.0-or-later
package com.fearmikey.takwave.service

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.fearmikey.takwave.MainActivity
import com.fearmikey.takwave.R
import com.fearmikey.takwave.core.gateway.HeardAlert
import com.fearmikey.takwave.core.sched.Geo
import java.util.Locale

/**
 * A heads-up notification for every emergency alert heard on the air, on its own high-importance
 * channel, so an alert is noticed even with no TAK client connected or the phone in a pocket.
 * ATAK still raises its own alarm when it is connected; the operator can silence this channel in
 * Android's settings without losing the gateway notification.
 *
 * Each alert (by uid) alerts once; later copies only update the text silently. A canceled or
 * expired alert's notification is removed. Called from the service's main-thread loop.
 */
class AlertNotifications(private val context: Context) {
    private val posted = HashSet<String>()
    private val manager = NotificationManagerCompat.from(context)

    fun createChannel() {
        val channel = NotificationChannel(CHANNEL_ID, context.getString(R.string.alert_channel), NotificationManager.IMPORTANCE_HIGH)
        channel.description = context.getString(R.string.alert_channel_description)
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    /** Posts new alerts, refreshes the ones still active and removes the ones that are gone. */
    fun update(alerts: List<HeardAlert>, local: Pair<Double, Double>?, nowMs: Long) {
        val current = alerts.associateBy { it.message.uid }
        for (uid in posted.toList()) {
            if (uid !in current) {
                manager.cancel(TAG, idOf(uid))
                posted.remove(uid)
            }
        }
        if (!canNotify()) return
        for ((uid, alert) in current) {
            val first = posted.add(uid)
            try {
                manager.notify(TAG, idOf(uid), build(alert, local, nowMs, silent = !first))
            } catch (e: SecurityException) {
                // Notification permission revoked meanwhile; the Status screen still shows the alert.
                posted.remove(uid)
            }
        }
    }

    private fun canNotify(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        return manager.areNotificationsEnabled()
    }

    /** Removes every alert notification (the gateway stopped, so nothing keeps them current). */
    fun clear() {
        for (uid in posted) manager.cancel(TAG, idOf(uid))
        posted.clear()
    }

    private fun build(a: HeardAlert, local: Pair<Double, Double>?, nowMs: Long, silent: Boolean) =
        NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_wave)
            .setContentTitle(title(a))
            .setContentText(detail(a, local, nowMs))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setOnlyAlertOnce(true)
            .setSilent(silent)
            .setWhen(a.originMs)
            .setShowWhen(true)
            .setContentIntent(
                PendingIntent.getActivity(
                    context, 0, Intent(context, MainActivity::class.java),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                ),
            )
            .build()

    companion object {
        const val CHANNEL_ID = "alerts"
        private const val TAG = "takwave-alert"

        private fun idOf(uid: String) = uid.hashCode()

        fun title(a: HeardAlert): String {
            val m = a.message
            return "EMERGENCY: ${m.kind.label} – ${m.text.ifEmpty { m.callsign }.ifEmpty { a.source }}"
        }

        fun detail(a: HeardAlert, local: Pair<Double, Double>?, nowMs: Long): String {
            val m = a.message
            val where = if (local != null && (m.latE7 != 0 || m.lonE7 != 0)) {
                val d = Geo.distanceM(local.first, local.second, m.lat, m.lon)
                val b = Geo.bearingDeg(local.first, local.second, m.lat, m.lon)
                val dist = if (d < 1000) String.format(Locale.US, "%.0f m", d) else String.format(Locale.US, "%.1f km", d / 1000)
                String.format(Locale.US, "%s at %03d°", dist, b.toInt())
            } else if (m.latE7 != 0 || m.lonE7 != 0) {
                String.format(Locale.US, "%.5f, %.5f", m.lat, m.lon)
            } else {
                null
            }
            val via = if (a.relayed) "relayed by ${a.source}" else "from ${a.source}"
            val ageMin = (nowMs - a.lastHeardMs) / 60_000
            val heard = if (ageMin < 1) "heard just now" else "last heard $ageMin min ago"
            return listOfNotNull(where, via, heard).joinToString(" · ")
        }
    }
}
