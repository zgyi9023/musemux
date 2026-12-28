package org.museswitcher.android.data.remote

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import org.museswitcher.android.MainActivity
import org.museswitcher.android.R

/**
 * Foreground service keeping the bound-device remote session alive while
 * the user waits for dispatch results (docs/remote-relay.md §2 #7, §10⑥).
 * Only runs when the user enabled 「后台保持连接」; the notification makes
 * the background connection explicit. No FCM: if the process is killed,
 * the next foreground entry reconnects and reconciles dispatch status.
 */
class RemoteKeepAliveService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        isRunning = false
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        isRunning = true
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(
                NOTIFICATION_ID, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        return START_STICKY
    }

    private fun buildNotification(): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            // Silent low-importance channel, deliberately separate from
            // the high-importance approval channel: the resident
            // keep-alive notice must never buzz or peek.
            val channel = NotificationChannel(
                CHANNEL_ID, "保活连接（静默）", NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "保持与 Mac 的远程派活与审批连接；静默常驻，不响铃不振动"
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
                enableLights(false)
                lockscreenVisibility = Notification.VISIBILITY_SECRET
            }
            manager?.createNotificationChannel(channel)
        }
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_OPEN_REMOTE, true)
        }
        val pendingIntent = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_muse)
            .setContentTitle("MuseMux 远程控制已连接")
            .setContentText("保持与 Mac 的派活与审批连接，点击查看状态")
            .setOngoing(true)
            .setSilent(true)
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(pendingIntent)
            .build()
    }

    companion object {
        const val CHANNEL_ID = "musemux_remote_keepalive"
        const val NOTIFICATION_ID = 7101
        const val EXTRA_OPEN_REMOTE = "extra_open_remote"
        const val EXTRA_OPEN_APPROVALS = "extra_open_approvals"
        const val EXTRA_APPROVAL_CARD_ID = "extra_approval_card_id"

        /** Process-local running flag for the keep-alive guide check.
         *  There is no reliable public API to query another component's
         *  foreground-service state; same-process flag + the persisted
         *  user switch is the honest signal. */
        @Volatile var isRunning: Boolean = false
    }
}
