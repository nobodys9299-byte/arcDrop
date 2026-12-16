package com.arcdrop.core.service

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
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.arcdrop.core.data.ArcDropRuntime
import com.arcdrop.core.model.TransferProgress
import com.arcdrop.core.net.NetUtils

/**
 * Keeps CPU, HTTP server, UDP discovery, and Wi-Fi radio awake with a low-priority
 * ongoing notification during active transfers AND for at least 5+ minutes after
 * the app moves to the background, goes inactive, or the screen locks (Mobile & TV).
 */
class ArcDropTransferService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var channelCreated = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureChannel()
        when (intent?.action) {
            ACTION_CANCEL_ALL -> {
                ArcDropRuntime.peek()?.cancelAllTransfers()
                return START_STICKY
            }
            ACTION_STOP -> {
                serviceRunning = false
                lastUpdateMs = 0L
                releaseLocks()
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            else -> {
                val title = intent?.getStringExtra(EXTRA_TITLE) ?: "ArcDrop Ready"
                val text = intent?.getStringExtra(EXTRA_TEXT) ?: "Listening for files & text on Wi-Fi"
                val progress = intent?.getIntExtra(EXTRA_PROGRESS, -1) ?: -1
                val isSending = intent?.getBooleanExtra(EXTRA_IS_SENDING, true) ?: true
                val isTransferring = intent?.getBooleanExtra(EXTRA_TRANSFERRING, false) ?: false
                acquireLocks()
                val notification = buildNotification(title, text, progress, isSending, isTransferring)
                runCatching {
                    val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                    } else {
                        0
                    }
                    ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fgsType)
                }.onFailure {
                    runCatching {
                        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                        nm.notify(NOTIFICATION_ID, notification)
                    }
                }
                return START_STICKY
            }
        }
    }

    override fun onDestroy() {
        serviceRunning = false
        releaseLocks()
        super.onDestroy()
    }

    private fun ensureChannel() {
        if (channelCreated) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val ch = NotificationChannel(
                CHANNEL_ID,
                "ArcDrop Transfers & Background",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps Wi-Fi active during transfers and for 5+ minutes in background"
                setShowBadge(false)
            }
            nm.createNotificationChannel(ch)
        }
        channelCreated = true
    }

    private fun buildNotification(
        title: String,
        text: String,
        progress: Int,
        isSending: Boolean,
        isTransferring: Boolean
    ): Notification {
        val launchIntent = packageManager.getLaunchIntentForPackage(packageName)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or
            (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
        val openPi = launchIntent?.let { PendingIntent.getActivity(this, 10, it, piFlags) }

        val actionIntent = Intent(this, ArcDropTransferService::class.java).apply {
            action = if (isTransferring) ACTION_CANCEL_ALL else ACTION_STOP
        }
        val actionPi = PendingIntent.getService(this, if (isTransferring) 11 else 12, actionIntent, piFlags)

        val smallIcon = if (isTransferring) {
            if (isSending) android.R.drawable.stat_sys_upload else android.R.drawable.stat_sys_download
        } else {
            android.R.drawable.stat_notify_sync_noanim
        }
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(smallIcon)
            .setContentTitle(title)
            .setContentText(text)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(if (isTransferring) NotificationCompat.CATEGORY_PROGRESS else NotificationCompat.CATEGORY_SERVICE)
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                if (isTransferring) "Cancel All" else "Stop",
                actionPi
            )
        if (openPi != null) builder.setContentIntent(openPi)
        if (isTransferring) {
            if (progress in 0..100) {
                builder.setProgress(100, progress, false)
            } else {
                builder.setProgress(100, 0, true)
            }
        }
        return builder.build()
    }

    private fun acquireLocks() {
        runCatching {
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "arcdrop:transfer_wake").apply {
                    setReferenceCounted(false)
                }
            }
            // Hold CPU wake lock for up to 12 minutes per refresh (extended while active/queued)
            wakeLock?.acquire(12 * 60 * 1000L)
        }
        runCatching {
            if (wifiLock == null) {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    @Suppress("DEPRECATION")
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm.createWifiLock(mode, "arcdrop:transfer_wifi").apply {
                    setReferenceCounted(false)
                }
            }
            if (wifiLock?.isHeld == false) {
                wifiLock?.acquire()
            }
        }
    }

    private fun releaseLocks() {
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        runCatching {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        }
    }

    companion object {
        const val KEEP_ALIVE_MS = 6 * 60 * 1000L // 6 minutes (guarantees minimum 5+ min)
        private const val CHANNEL_ID = "arcdrop_transfers"
        private const val NOTIFICATION_ID = 4582
        private const val ACTION_UPDATE = "com.arcdrop.action.TRANSFER_UPDATE"
        private const val ACTION_STOP = "com.arcdrop.action.TRANSFER_STOP"
        private const val ACTION_CANCEL_ALL = "com.arcdrop.action.TRANSFER_CANCEL_ALL"
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_TEXT = "text"
        private const val EXTRA_PROGRESS = "progress"
        private const val EXTRA_IS_SENDING = "is_sending"
        private const val EXTRA_TRANSFERRING = "is_transferring"

        @Volatile
        private var serviceRunning = false

        @Volatile
        private var lastUpdateMs = 0L

        @Volatile
        private var lastWasTransferring = false

        fun sync(
            context: Context,
            active: TransferProgress?,
            queuedCount: Int,
            activeCount: Int,
            keepAliveActive: Boolean,
            remainingBgSec: Int,
            force: Boolean = false
        ) {
            val isTransferring = (activeCount + queuedCount) > 0
            if (!isTransferring && !keepAliveActive) {
                if (serviceRunning) {
                    serviceRunning = false
                    lastUpdateMs = 0L
                    lastWasTransferring = false
                    runCatching {
                        val stopIntent = Intent(context, ArcDropTransferService::class.java).apply {
                            action = ACTION_STOP
                        }
                        context.startService(stopIntent)
                    }
                }
                return
            }

            val now = System.currentTimeMillis()
            val modeChanged = isTransferring != lastWasTransferring
            val minGap = if (isTransferring) 550L else 20_000L
            if (!force && serviceRunning && !modeChanged && now - lastUpdateMs < minGap) return
            lastUpdateMs = now
            lastWasTransferring = isTransferring
            val wasRunning = serviceRunning
            serviceRunning = true

            val isSending = (active?.direction ?: "send") == "send"
            val pct = active?.let { (it.progress * 100).toInt().coerceIn(0, 100) } ?: -1
            val speed = active?.speedBps?.takeIf { it > 0L }?.let { NetUtils.formatSpeed(it) } ?: "Starting…"

            val title: String
            val text: String
            if (isTransferring) {
                title = when {
                    active != null && queuedCount > 0 ->
                        "${if (isSending) "Sending" else "Receiving"} ${active.fileName} (+$queuedCount queued)"
                    active != null ->
                        "${if (isSending) "Sending" else "Receiving"} ${active.fileName}"
                    else -> "ArcDrop • $queuedCount queued"
                }
                text = if (active != null) {
                    "${if (pct >= 0) "$pct% • " else ""}$speed • ${active.peerName}"
                } else {
                    "Waiting to transfer over Wi-Fi…"
                }
            } else {
                title = "ArcDrop active in background"
                text = if (remainingBgSec > 0) {
                    val mins = (remainingBgSec + 59) / 60
                    "Ready to send & receive for ~$mins min"
                } else {
                    "Listening for files & text on Wi-Fi"
                }
            }

            val intent = Intent(context, ArcDropTransferService::class.java).apply {
                action = ACTION_UPDATE
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_TEXT, text)
                putExtra(EXTRA_PROGRESS, pct)
                putExtra(EXTRA_IS_SENDING, isSending)
                putExtra(EXTRA_TRANSFERRING, isTransferring)
            }
            runCatching {
                if (!wasRunning) {
                    ContextCompat.startForegroundService(context, intent)
                } else {
                    context.startService(intent)
                }
            }.onFailure {
                if (!wasRunning) serviceRunning = false
            }
        }
    }
}
