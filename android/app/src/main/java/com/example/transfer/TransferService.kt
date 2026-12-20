package com.example.transfer

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Keeps transfers alive with the screen off: a foreground service with a notification, plus a
 * Wi-Fi lock and a wake lock that are held only while something is being sent. It stops itself
 * when the queue is idle.
 */
class TransferService : Service() {
    private var scope: CoroutineScope? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_PROGRESS, "File transfers", NotificationManager.IMPORTANCE_LOW)
            )
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_DONE, "Transfer results", NotificationManager.IMPORTANCE_DEFAULT)
            )
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val app = application as TransferApp
        val type = if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0
        ServiceCompat.startForeground(this, NOTIF_PROGRESS, progressNotification("Preparing", 0, true), type)
        if (scope == null) {
            acquireLocks()
            val s = CoroutineScope(SupervisorJob() + Dispatchers.Main)
            scope = s
            s.launch { app.transfers.items.collect { update(it) } }
        }
        return START_NOT_STICKY
    }

    private fun update(items: List<TransferItem>) {
        val active = items.filter { it.status == TStatus.Queued || it.status == TStatus.Sending }
        if (active.isEmpty()) {
            postSummary(items)
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        val current = active.firstOrNull { it.status == TStatus.Sending } ?: active.first()
        val total = active.sumOf { it.size }
        val sent = active.sumOf { it.sent }
        val percent = if (total > 0) ((sent * 100) / total).toInt() else 0
        val more = if (active.size > 1) " (+${active.size - 1} more)" else ""
        val text = current.name + more
        NotificationManagerCompat.from(this).takeIf { it.areNotificationsEnabled() }
            ?.let { runCatching { it.notify(NOTIF_PROGRESS, progressNotification(text, percent, total == 0L)) } }
    }

    private fun progressNotification(text: String, percent: Int, indeterminate: Boolean): Notification =
        NotificationCompat.Builder(this, CHANNEL_PROGRESS)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("Transferring files")
            .setContentText(text)
            .setProgress(100, percent, indeterminate)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openApp())
            .build()

    private fun postSummary(items: List<TransferItem>) {
        val done = items.count { it.status == TStatus.Done }
        val failed = items.count { it.status == TStatus.Failed }
        if (done == 0 && failed == 0) return
        if (!NotificationManagerCompat.from(this).areNotificationsEnabled()) return
        val text = when {
            failed == 0 -> if (done == 1) "1 transfer finished" else "$done transfers finished"
            done == 0 -> if (failed == 1) "1 transfer failed" else "$failed transfers failed"
            else -> "$done finished, $failed failed"
        }
        val n = NotificationCompat.Builder(this, CHANNEL_DONE)
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentTitle("Transfer")
            .setContentText(text)
            .setAutoCancel(true)
            .setContentIntent(openApp())
            .build()
        runCatching { NotificationManagerCompat.from(this).notify(NOTIF_DONE, n) }
    }

    private fun openApp(): PendingIntent = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
    )

    private fun acquireLocks() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "transfer:wake").apply {
            setReferenceCounted(false)
            acquire(2 * 60 * 60 * 1000L)
        }
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val mode = if (Build.VERSION.SDK_INT >= 29) {
            WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        } else {
            WifiManager.WIFI_MODE_FULL_HIGH_PERF
        }
        wifiLock = wm.createWifiLock(mode, "transfer:wifi").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    /** Android 15 limits how long a data-sync service may run; stop cleanly when it asks. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        stopSelf()
    }

    override fun onDestroy() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
        scope?.cancel()
        scope = null
        super.onDestroy()
    }

    private companion object {
        const val CHANNEL_PROGRESS = "transfers"
        const val CHANNEL_DONE = "transfers_done"
        const val NOTIF_PROGRESS = 1
        const val NOTIF_DONE = 2
    }
}
