package org.museswitcher.android.ui

import android.Manifest
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import org.museswitcher.android.data.remote.RemoteKeepAliveService

/**
 * Keep-alive / approval-notification readiness checks and system-settings
 * jumps. Honest limits:
 * - Notification permission and battery-optimization exemption have
 *   standard Android APIs and are detectable.
 * - Foreground-service running state has no public query API; we use
 *   the service's same-process flag plus the persisted user switch.
 * - Autostart （自启动） has NO standard Android API and cannot be
 *   detected. Vendor settings pages exist on some ROMs with
 *   undocumented component names that change between versions; we try
 *   the known ones and fall back to the app-details page. Status is
 *   therefore always reported as "无法检测", never guessed.
 */
object KeepAliveGuide {
    data class Status(
        val notificationGranted: Boolean,
        val batteryIgnored: Boolean,
        val keepAliveSwitchOn: Boolean,
        val keepAliveServiceRunning: Boolean,
        val autostartPageAvailable: Boolean,
        val manufacturer: String,
        /** System importance of the 审批通知 channel; null pre-O or when
         *  the channel has not been created yet. IMPORTANCE_NONE (0)
         *  means the user muted approvals in system settings. */
        val approvalChannelImportance: Int? = null,
    ) {
        val approvalChannelMuted: Boolean
            get() = approvalChannelImportance ==
                NotificationManager.IMPORTANCE_NONE
        /** Items that block approval notifications while backgrounded. */
        fun incomplete(paired: Boolean): List<String> = buildList {
            if (!notificationGranted) add("notification")
            if (approvalChannelMuted) add("approval_channel")
            if (!batteryIgnored) add("battery")
            if (paired && !keepAliveSwitchOn) add("keepalive")
        }
    }

    fun check(context: Context, keepAliveSwitchOn: Boolean): Status {
        val notificationGranted =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ContextCompat.checkSelfPermission(
                    context, Manifest.permission.POST_NOTIFICATIONS,
                ) == PackageManager.PERMISSION_GRANTED
            } else {
                val nm = context.getSystemService(NotificationManager::class.java)
                nm?.areNotificationsEnabled() ?: true
            }
        val pm = context.getSystemService(PowerManager::class.java)
        val batteryIgnored =
            pm?.isIgnoringBatteryOptimizations(context.packageName) ?: false
        return Status(
            notificationGranted = notificationGranted,
            batteryIgnored = batteryIgnored,
            keepAliveSwitchOn = keepAliveSwitchOn,
            keepAliveServiceRunning = RemoteKeepAliveService.isRunning,
            autostartPageAvailable = autostartIntent(context) != null,
            manufacturer = Build.MANUFACTURER?.trim().orEmpty(),
            approvalChannelImportance =
                org.museswitcher.android.data.MuseNotificationHelper
                    .approvalChannelImportance(context),
        )
    }

    fun openNotificationSettings(context: Context) {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        } else {
            appDetailsIntent(context)
        }
        startSafely(context, intent)
    }

    /** Jump straight to the system page for the 审批通知 channel
     *  (importance / sound / vibration / heads-up / lock screen). The
     *  channel is created first so the page always exists. */
    fun openApprovalChannelSettings(context: Context, isEn: Boolean) {
        org.museswitcher.android.data.MuseNotificationHelper
            .ensureApprovalChannel(context, isEn)
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                .putExtra(
                    Settings.EXTRA_CHANNEL_ID,
                    org.museswitcher.android.data.MuseNotificationHelper
                        .APPROVAL_CHANNEL_ID,
                )
        } else {
            appDetailsIntent(context)
        }
        if (!startSafely(context, intent)) openNotificationSettings(context)
    }

    /** Direct exemption request dialog; falls back to the system list. */
    fun requestIgnoreBatteryOptimizations(context: Context) {
        val direct = Intent(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            Uri.parse("package:${context.packageName}"),
        )
        if (!startSafely(context, direct)) {
            startSafely(
                context,
                Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
            )
        }
    }

    fun openAutostartSettings(context: Context) {
        val vendor = autostartIntent(context)
        if (vendor == null || !startSafely(context, vendor)) {
            startSafely(context, appDetailsIntent(context))
        }
    }

    fun appDetailsIntent(context: Context): Intent =
        Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.parse("package:${context.packageName}"),
        )

    private fun startSafely(context: Context, intent: Intent): Boolean = try {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        true
    } catch (_: Exception) {
        false
    }

    /**
     * Known vendor autostart pages. These component names are
     * undocumented and ROM-version dependent; resolvability only means
     * the page exists, not that autostart is on or off.
     */
    private fun autostartIntent(context: Context): Intent? {
        val candidates = listOf(
            // Xiaomi / Redmi (MIUI, HyperOS)
            ComponentName(
                "com.miui.securitycenter",
                "com.miui.permcenter.autostart.AutoStartManagementActivity",
            ),
            // Huawei / Honor (EMUI, MagicOS)
            ComponentName(
                "com.huawei.systemmanager",
                "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
            ),
            ComponentName(
                "com.hihonor.systemmanager",
                "com.hihonor.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
            ),
            // OPPO / realme (ColorOS)
            ComponentName(
                "com.coloros.safecenter",
                "com.coloros.safecenter.permission.startup.StartupAppListActivity",
            ),
            ComponentName(
                "com.oppo.safe",
                "com.oppo.safe.permission.startup.StartupAppListActivity",
            ),
            // vivo (OriginOS / Funtouch)
            ComponentName(
                "com.vivo.permissionmanager",
                "com.vivo.permissionmanager.activity.BgStartUpManagerActivity",
            ),
            ComponentName(
                "com.iqoo.secure",
                "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager",
            ),
            // Samsung (One UI)
            ComponentName(
                "com.samsung.android.lool",
                "com.samsung.android.sm.ui.battery.BatteryActivity",
            ),
            // Meizu (Flyme)
            ComponentName(
                "com.meizu.safe",
                "com.meizu.safe.permission.SmartBGActivity",
            ),
            // OnePlus (OxygenOS / ColorOS-based)
            ComponentName(
                "com.oneplus.security",
                "com.oneplus.security.chainlaunch.view.ChainLaunchAppListActivity",
            ),
            // ASUS
            ComponentName(
                "com.asus.mobilemanager",
                "com.asus.mobilemanager.autostart.AutoStartActivity",
            ),
            // Letv
            ComponentName(
                "com.letv.android.letvsafe",
                "com.letv.android.letvsafe.AutobootManageActivity",
            ),
        )
        val pm = context.packageManager
        for (component in candidates) {
            val intent = Intent().setComponent(component)
            val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.resolveActivity(
                    intent,
                    PackageManager.ResolveInfoFlags.of(
                        PackageManager.MATCH_DEFAULT_ONLY.toLong(),
                    ),
                )
            } else {
                @Suppress("DEPRECATION")
                pm.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
            }
            if (resolved != null) return intent
        }
        return null
    }
}
