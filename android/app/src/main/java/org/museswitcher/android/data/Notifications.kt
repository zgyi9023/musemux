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
        val name = if (isEn) "Muse Task & Approval Alerts" else "Muse 回复完成与权限提醒"
        val desc = if (isEn) {
            "Notifies when a Muse account finishes responding or needs tool approval."
        } else {
            "后台 Muse 账号回答完成或需要批准工具权限时发送提醒"
        }
        val ch = NotificationChannel(CHANNEL_ID, name, NotificationManager.IMPORTANCE_DEFAULT).apply {
            description = desc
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
        ensureChannel(context, isEn)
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

        val notif = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_muse)
            .setContentTitle(title)
            .setContentText(body)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setContentIntent(pendingIntent)
            .build()

        try {
            NotificationManagerCompat.from(context).notify(reqCode, notif)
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
        val name = if (isEn) "Approval Requests" else "待审批确认卡"
        val desc = if (isEn) {
            "Alerts when a Mac confirmation card needs your approval."
        } else {
            "Mac 上有确认卡等待你审批时提醒"
        }
        val ch = NotificationChannel(
            APPROVAL_CHANNEL_ID, name, NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = desc
            enableVibration(true)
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
}
