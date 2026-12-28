package org.museswitcher.android.data

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.RingtoneManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import org.museswitcher.android.MainActivity
import org.museswitcher.android.R

/**
 * Posts lightweight Android notifications when a background or non-active Muse account
 * finishes generating a reply or needs tool permission approval.
 */
object MuseNotificationHelper {
    const val CHANNEL_ID = "muse_status_alerts"
    const val EXTRA_ACCOUNT_ID = "extra_account_id"

    fun ensureChannel(context: Context, isEn: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        // Task-completion channel only; approvals live on their own
        // high-importance channel below so the two can be tuned apart.
        val name = if (isEn) "Task Completion" else "任务完成提醒"
        val desc = if (isEn) {
            "Notifies when a Muse account finishes responding."
        } else {
            "后台 Muse 账号回答完成时发送提醒（审批提醒在「审批通知」渠道）"
        }
        val ch = NotificationChannel(CHANNEL_ID, name, NotificationManager.IMPORTANCE_DEFAULT).apply {
            description = desc
            lockscreenVisibility = android.app.Notification.VISIBILITY_PRIVATE
        }
        nm.createNotificationChannel(ch)
    }

    fun hasNotificationPermission(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun notifyAccountEvent(
        context: Context,
        accountId: String,
        alias: String,
        isApproval: Boolean,
        isEn: Boolean,
    ) {
        if (!hasNotificationPermission(context)) return
        // Approvals must not ride the default-importance task channel:
        // route them to the dedicated high-importance approval channel.
        if (isApproval) ensureApprovalChannel(context, isEn) else ensureChannel(context, isEn)
        val title = if (isApproval) {
            if (isEn) "$alias needs permission approval" else "「$alias」等待批准工具权限"
        } else {
            if (isEn) "$alias finished replying" else "「$alias」已回复完成"
        }
        val body = if (isApproval) {
            if (isEn) "Tap to open MuseMux and review the request." else "点击直达该账号查看并确认授权"
        } else {
            if (isEn) "Tap to return to this account's conversation." else "点击直接切回该账号查看最新回复"
        }
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_ACCOUNT_ID, accountId)
        }
        val reqCode = (accountId.hashCode() and 0x7FFFFFFF)
        val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val pendingIntent = PendingIntent.getActivity(context, reqCode, intent, piFlags)

        val notif = NotificationCompat.Builder(
            context, if (isApproval) APPROVAL_CHANNEL_ID else CHANNEL_ID,
        )
            .setSmallIcon(R.drawable.ic_stat_muse)
            .setContentTitle(title)
            .setContentText(body)
            .setAutoCancel(true)
            .setPriority(
                if (isApproval) NotificationCompat.PRIORITY_HIGH
                else NotificationCompat.PRIORITY_DEFAULT,
            )
            .setCategory(
                if (isApproval) NotificationCompat.CATEGORY_CALL
                else NotificationCompat.CATEGORY_STATUS,
            )
            .setVisibility(
                if (isApproval) NotificationCompat.VISIBILITY_PUBLIC
                else NotificationCompat.VISIBILITY_PRIVATE,
            )
            .setContentIntent(pendingIntent)
            .build()

        try {
            NotificationManagerCompat.from(context).notify(reqCode, notif)
        } catch (_: SecurityException) {
            // Permission revoked at runtime
        }
    }

    const val UPDATE_CHANNEL_ID = "musemux_updates"
    const val EXTRA_OPEN_UPDATE = "extra_open_update"
    private const val UPDATE_NOTIFICATION_ID = 0x4D555044 // "MUPD"

    /** Dedicated low-importance channel for version-update notices
     *  (1.13.2) — deliberately separate from the high-importance
     *  approval channel so update pushes never look like approvals. */
    fun ensureUpdateChannel(context: Context, isEn: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE)
            as? NotificationManager ?: return
        val name = if (isEn) "Version Updates" else "版本更新"
        val desc = if (isEn) {
            "Low-key notice when a new MuseMux release is available. " +
                "Nothing installs automatically."
        } else {
            "有新版本时低打扰提醒一次；不会自动下载或安装，点开后由你确认。"
        }
        val ch = NotificationChannel(
            UPDATE_CHANNEL_ID, name, NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = desc
            lockscreenVisibility = android.app.Notification.VISIBILITY_PRIVATE
        }
        nm.createNotificationChannel(ch)
    }

    /** One notice per new version (caller dedupes via the daily
     *  cache). Tap opens MuseMux on the update card; downloading
     *  still needs the user's tap + system install confirmation. */
    fun notifyUpdateAvailable(
        context: Context,
        versionTag: String,
        summary: String,
        isEn: Boolean,
    ) {
        if (!hasNotificationPermission(context)) return
        ensureUpdateChannel(context, isEn)
        val title = if (isEn) "MuseMux $versionTag available"
            else "MuseMux 有新版本 $versionTag"
        val body = summary.ifBlank {
            if (isEn) "Tap to view release notes. Nothing installs automatically."
            else "点开查看更新要点；不会自动安装，下载后走系统安装确认。"
        }
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_OPEN_UPDATE, true)
        }
        val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val pendingIntent = PendingIntent.getActivity(
            context, UPDATE_NOTIFICATION_ID, intent, piFlags,
        )
        val notif = NotificationCompat.Builder(context, UPDATE_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_muse)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setContentIntent(pendingIntent)
            .build()
        try {
            NotificationManagerCompat.from(context)
                .notify(UPDATE_NOTIFICATION_ID, notif)
        } catch (_: SecurityException) {
            // Permission revoked at runtime
        }
    }

    const val APPROVAL_CHANNEL_ID = "musemux_approvals"

    /** Dedicated approval channel: high importance so the system shows
     *  a heads-up with its default sound/vibration (user-adjustable in
     *  system settings). No third-party push is involved. */
    fun ensureApprovalChannel(context: Context, isEn: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val name = if (isEn) "Approval Notifications" else "审批通知"
        val desc = if (isEn) {
            "High-importance alerts when a confirmation card needs your approval. " +
                "Sound, vibration, heads-up and lock-screen visibility are tunable here, " +
                "independently of task-completion and keep-alive notifications."
        } else {
            "有确认卡等待你审批时高重要性提醒；铃声、振动、悬浮与锁屏可见可在此单独调整，" +
                "与任务完成、保活常驻通知互不影响"
        }
        val ch = NotificationChannel(
            APPROVAL_CHANNEL_ID, name, NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = desc
            enableVibration(true)
            vibrationPattern = longArrayOf(0, 250, 120, 250)
            enableLights(true)
            setShowBadge(true)
            lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
            setSound(
                RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION),
                null,
            )
        }
        nm.createNotificationChannel(ch)
    }

    fun approvalNotificationId(cardId: String): Int =
        7200 + ((cardId.hashCode() and 0x7FFFFFFF) % 500)

    fun cancelRemoteConfirmation(context: Context, cardId: String) {
        NotificationManagerCompat.from(context).cancel(approvalNotificationId(cardId))
    }

    /**
     * A confirmation card on the Mac needs a decision. Tapping opens
     * the remote approval list. Posted only for newly-seen cards
     * (dedupe lives in RemoteController); if the app was killed and
     * keep-alive is off, no notification can arrive — opening the app
     * re-pulls the pending list instead.
     */
    fun notifyRemoteConfirmation(
        context: Context,
        card: org.museswitcher.android.data.remote.RemoteConfirmation,
        isEn: Boolean,
    ) {
        if (!hasNotificationPermission(context)) return
        ensureApprovalChannel(context, isEn)
        val title = if (isEn) {
            "Approval needed · ${card.member}"
        } else {
            "待审批 · ${card.member}"
        }
        val body = listOf(card.group, card.summary)
            .filter { it.isNotBlank() }.joinToString("：")
            .ifBlank {
                if (isEn) "Tap to review and decide." else "点击查看详情并决定"
            }
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(
                org.museswitcher.android.data.remote.RemoteKeepAliveService.EXTRA_OPEN_REMOTE,
                true,
            )
            putExtra(
                org.museswitcher.android.data.remote.RemoteKeepAliveService.EXTRA_OPEN_APPROVALS,
                true,
            )
            putExtra(
                org.museswitcher.android.data.remote.RemoteKeepAliveService.EXTRA_APPROVAL_CARD_ID,
                card.cardId,
            )
        }
        val pendingIntent = PendingIntent.getActivity(
            context, approvalNotificationId(card.cardId), intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notif = NotificationCompat.Builder(context, APPROVAL_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_muse)
            .setContentTitle(title)
            .setContentText(body.take(120))
            .setStyle(NotificationCompat.BigTextStyle().bigText(body.take(500)))
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setDefaults(NotificationCompat.DEFAULT_SOUND or NotificationCompat.DEFAULT_VIBRATE)
            .setContentIntent(pendingIntent)
            .build()
        try {
            NotificationManagerCompat.from(context)
                .notify(approvalNotificationId(card.cardId), notif)
        } catch (_: SecurityException) {
            // Permission revoked at runtime
        }
    }

    /** Current system importance of the approval channel, or null when
     *  the channel does not exist yet / pre-O. IMPORTANCE_NONE means the
     *  user muted the channel in system settings. */
    fun approvalChannelImportance(context: Context): Int? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return null
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE)
            as? NotificationManager ?: return null
        return nm.getNotificationChannel(APPROVAL_CHANNEL_ID)?.importance
    }

    /** Post a clearly-labelled test alert on the approval channel so the
     *  user can verify heads-up/sound/vibration/lock-screen behaviour.
     *  Returns false when notification permission is missing. */
    fun notifyTestApproval(context: Context, isEn: Boolean): Boolean {
        if (!hasNotificationPermission(context)) return false
        ensureApprovalChannel(context, isEn)
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(
                org.museswitcher.android.data.remote.RemoteKeepAliveService.EXTRA_OPEN_REMOTE,
                true,
            )
            putExtra(
                org.museswitcher.android.data.remote.RemoteKeepAliveService.EXTRA_OPEN_APPROVALS,
                true,
            )
        }
        val pendingIntent = PendingIntent.getActivity(
            context, 7199, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notif = NotificationCompat.Builder(context, APPROVAL_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_muse)
            .setContentTitle(
                if (isEn) "Approval notification test" else "审批通知测试",
            )
            .setContentText(
                if (isEn) {
                    "This is how approval alerts appear (heads-up, sound, vibration)."
                } else {
                    "这就是审批提醒的样子（悬浮、声音、振动）；真实确认卡会显示成员与摘要。"
                },
            )
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setDefaults(
                NotificationCompat.DEFAULT_SOUND or NotificationCompat.DEFAULT_VIBRATE,
            )
            .setContentIntent(pendingIntent)
            .build()
        return try {
            NotificationManagerCompat.from(context).notify(7199, notif)
            true
        } catch (_: SecurityException) {
            false
        }
    }
}
