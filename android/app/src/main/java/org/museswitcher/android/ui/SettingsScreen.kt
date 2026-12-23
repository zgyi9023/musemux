package org.museswitcher.android.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.filled.Upload
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import org.museswitcher.android.BuildConfig
import org.museswitcher.android.data.AppSettings
import org.museswitcher.android.data.ReleaseUpdateInfo
import org.museswitcher.android.data.SyncEngine
import org.museswitcher.android.data.SyncState
import org.museswitcher.android.data.WebDavConfig
import org.museswitcher.android.ui.theme.AtelierOnline
import org.museswitcher.android.ui.theme.AtelierWarn

@Composable
fun SettingsScreen(
    snackbarHostState: SnackbarHostState,
    settings: AppSettings,
    isEn: Boolean,
    notificationsActive: Boolean,
    multiProfileSupported: Boolean,
    systemWebViewVersion: String,
    busyText: String?,
    updateInfo: ReleaseUpdateInfo?,
    updateDownloadProgress: Float?,
    onBack: () -> Unit,
    onUpdateSettings: (AppSettings) -> Unit,
    onToggleNotifications: (Boolean) -> Unit,
    onTestWebDav: (WebDavConfig) -> Unit,
    onPullWebDav: (WebDavConfig, String) -> Unit,
    onPushWebDav: (WebDavConfig, String) -> Unit,
    syncState: SyncState,
    onSyncNow: (WebDavConfig, String, Boolean) -> Unit,
    onDismissSyncConflict: (Int) -> Unit = {},
    onExportSyncPackage: (String) -> Unit,
    onImportSyncPackage: (String) -> Unit,
    onPickImportBackup: () -> Unit,
    onPickExportBackup: () -> Unit,
    onCheckUpdate: () -> Unit,
    onInstallUpdate: (ReleaseUpdateInfo) -> Unit,
    onOpenUrl: (String) -> Unit,
    onOpenKeepAliveGuide: () -> Unit = {},
) {
    var davUrl by remember(settings.webDav.url) { mutableStateOf(settings.webDav.url) }
    var davUser by remember(settings.webDav.username) { mutableStateOf(settings.webDav.username) }
    var davPass by remember(settings.webDav.password) { mutableStateOf(settings.webDav.password) }
    var davFile by remember(settings.webDav.filename) { mutableStateOf(settings.webDav.filename) }
    var syncPassphrase by remember { mutableStateOf("") }

    fun currentDav() = WebDavConfig(
        url = davUrl.trim(),
        username = davUser.trim(),
        password = davPass,
        filename = davFile.trim().ifEmpty { "muse-switcher-sync.musebackup" },
    )

    BackHandler {
        onUpdateSettings(settings.copy(webDav = currentDav()))
        onBack()
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            Surface(color = MaterialTheme.colorScheme.background) {
                Column(modifier = Modifier.statusBarsPadding()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(54.dp)
                            .padding(horizontal = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        IconButton(onClick = {
                            onUpdateSettings(settings.copy(webDav = currentDav()))
                            onBack()
                        }) {
                            Icon(
                                Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = AppLang.bi(isEn, "返回", "Back"),
                            )
                        }
                        Text(
                            text = AppLang.bi(isEn, "设置与跨端同步", "Settings & Sync"),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                    if (busyText != null || updateDownloadProgress != null) {
                        if (updateDownloadProgress != null) {
                            LinearProgressIndicator(
                                progress = { updateDownloadProgress.coerceIn(0f, 1f) },
                                modifier = Modifier.fillMaxWidth().height(2.dp),
                            )
                        } else {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth().height(2.dp))
                        }
                    } else {
                        HorizontalDivider(thickness = 0.5.dp)
                    }
                }
            }
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            if (busyText != null) {
                Surface(
                    color = MaterialTheme.colorScheme.primaryContainer,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = busyText,
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                    )
                }
            }

            // 1. Auto-approve Card
            SettingsSectionCard(
                icon = Icons.Default.Shield,
                title = AppLang.bi(isEn, "工具权限自动审批", "Tool Auto-Approval"),
                subtitle = AppLang.bi(
                    isEn,
                    "减少频繁手动点「允许」，始终保护退出登录与支付等账号底线",
                    "Auto-approve safe tool prompts while always protecting logout & billing.",
                ),
            ) {
                SettingsToggleRow(
                    title = AppLang.bi(isEn, "自动批准 Muse 工具权限卡片", "Auto-approve Muse tool requests"),
                    subtitle = AppLang.bi(isEn, "检测到权限请求卡片时自动放行", "Clicks Allow automatically when safe prompts appear"),
                    checked = settings.autoApproveEnabled,
                    onCheckedChange = { onUpdateSettings(settings.copy(autoApproveEnabled = it)) },
                )
                if (settings.autoApproveEnabled) {
                    HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp), thickness = 0.5.dp)
                    SettingsToggleRow(
                        title = AppLang.bi(isEn, "优先点击「总是允许 / 始终允许」", "Prefer \"Always Allow\""),
                        subtitle = AppLang.bi(isEn, "关闭则优先点击「允许一次」", "Turn off to prefer \"Allow Once\""),
                        checked = settings.autoApprovePreferAlways,
                        onCheckedChange = { onUpdateSettings(settings.copy(autoApprovePreferAlways = it)) },
                    )
                    HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp), thickness = 0.5.dp)
                    SettingsToggleRow(
                        title = AppLang.bi(isEn, "放行全部工具与联网权限", "Allow all tool & network requests"),
                        subtitle = AppLang.bi(isEn, "覆盖「允许 Muse 打开直接连接」等联网授权", "Includes direct connection & external network prompts"),
                        checked = settings.autoApproveAllTools,
                        onCheckedChange = { onUpdateSettings(settings.copy(autoApproveAllTools = it)) },
                    )
                }
            }

            // 1b. Group protocol channel Card (milestone B)
            SettingsSectionCard(
                icon = Icons.Default.Groups,
                title = AppLang.bi(isEn, "群聊协议通道", "Group Protocol Channel"),
                subtitle = AppLang.bi(
                    isEn,
                    "群聊派活优先走协议 sidecar（带名会话），发送前失败自动回退 DOM；确认卡永不自动批准",
                    "Group dispatch prefers the protocol sidecar; pre-submit failures fall back to DOM. Approvals are never auto-approved.",
                ),
            ) {
                SettingsToggleRow(
                    title = AppLang.bi(isEn, "全局：群聊协议优先", "Global: protocol first"),
                    subtitle = AppLang.bi(
                        isEn,
                        "关闭后所有群成员走 DOM 通道；单账号开关在群设置里",
                        "Off = all members use DOM; per-account switches live in group settings",
                    ),
                    checked = settings.protocolGroupEnabled,
                    onCheckedChange = { onUpdateSettings(settings.copy(protocolGroupEnabled = it)) },
                )
            }

            // 2. Notifications & Updates Card
            SettingsSectionCard(
                icon = Icons.Default.Notifications,
                title = AppLang.bi(isEn, "提醒与自动更新", "Alerts & Auto-Update"),
                subtitle = AppLang.bi(
                    isEn,
                    "后台回复完毕及时提醒，应用内一键校验 SHA-256 升级",
                    "Get notified when background replies finish; verify SHA-256 on in-app updates.",
                ),
            ) {
                SettingsToggleRow(
                    title = AppLang.bi(isEn, "后台回复完成与权限提醒", "Background reply & approval alerts"),
                    subtitle = AppLang.bi(
                        isEn,
                        "切去其他应用时，Muse 回答完或待审批发送系统通知",
                        "Notify when a background account finishes replying or needs approval",
                    ),
                    checked = notificationsActive,
                    onCheckedChange = onToggleNotifications,
                )
                HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp), thickness = 0.5.dp)
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            AppLang.bi(isEn, "保活与审批通知设置", "Keep-alive & approval alerts"),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            AppLang.bi(
                                isEn,
                                "通知权限、后台保活、电池优化与自启动引导（远程审批用）",
                                "Notification, keep-alive, battery and autostart guide for remote approval",
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    OutlinedButton(onClick = onOpenKeepAliveGuide) {
                        Text(AppLang.bi(isEn, "打开", "Open"))
                    }
                }
                HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp), thickness = 0.5.dp)
                SettingsToggleRow(
                    title = AppLang.bi(isEn, "启动时自动检查更新", "Check for updates on launch"),
                    subtitle = AppLang.bi(
                        isEn,
                        "发现新版后弹窗提示，支持应用内校验并覆盖安装",
                        "Prompt when a new GitHub Release is available for in-app install",
                    ),
                    checked = settings.autoCheckUpdates,
                    onCheckedChange = { onUpdateSettings(settings.copy(autoCheckUpdates = it)) },
                )
            }

            // 3. Local .musebackup & WebDAV Sync Card
            SettingsSectionCard(
                icon = Icons.Default.Sync,
                title = AppLang.bi(isEn, "跨端加密同步（Mac / Win 互通）", "Encrypted Sync (Mac / Win)"),
                subtitle = AppLang.bi(
                    isEn,
                    "AES-256-GCM 端到端加密，5 秒迁移桌面端全部账号、登录态与快捷指令",
                    "AES-256-GCM E2EE backup compatible with macOS & Windows clients.",
                ),
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    ActionTileButton(
                        icon = Icons.Default.Download,
                        title = AppLang.bi(isEn, "导入 .musebackup", "Import .musebackup"),
                        subtitle = AppLang.bi(isEn, "从文件恢复账号", "Restore from file"),
                        primary = true,
                        onClick = onPickImportBackup,
                        modifier = Modifier.weight(1f),
                    )
                    ActionTileButton(
                        icon = Icons.Default.Upload,
                        title = AppLang.bi(isEn, "导出 .musebackup", "Export .musebackup"),
                        subtitle = AppLang.bi(isEn, "备份到本机文件", "Save encrypted file"),
                        primary = false,
                        onClick = onPickExportBackup,
                        modifier = Modifier.weight(1f),
                    )
                }

                HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp), thickness = 0.5.dp)

                Text(
                    text = AppLang.bi(isEn, "WebDAV 云同步（坚果云 / Nextcloud / NAS）", "WebDAV Cloud Sync"),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = davUrl,
                    onValueChange = { davUrl = it },
                    label = { Text(AppLang.bi(isEn, "服务器地址", "Server URL")) },
                    placeholder = { Text("https://dav.example.com/dav/muse/") },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = davUser,
                        onValueChange = { davUser = it },
                        label = { Text(AppLang.bi(isEn, "用户名", "Username")) },
                        singleLine = true,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = davPass,
                        onValueChange = { davPass = it },
                        label = { Text(AppLang.bi(isEn, "应用密码", "App Password")) },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.weight(1f),
                    )
                }
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = syncPassphrase,
                    onValueChange = { syncPassphrase = it },
                    label = {
                        Text(
                            AppLang.bi(
                                isEn,
                                "口令：整包备份至少 4 位；增量同步至少 12 位（与另一端一致）",
                                "Passphrase: backup min 4, incremental sync min 12 (same on both devices)",
                            )
                        )
                    },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedButton(
                        enabled = busyText == null && davUrl.isNotBlank(),
                        onClick = {
                            val d = currentDav()
                            onUpdateSettings(settings.copy(webDav = d))
                            onTestWebDav(d)
                        },
                        shape = RoundedCornerShape(10.dp),
                    ) { Text(AppLang.bi(isEn, "测速", "Test")) }
                    Button(
                        enabled = busyText == null && syncPassphrase.trim().length >= 4 && davUrl.isNotBlank(),
                        onClick = {
                            val d = currentDav()
                            onUpdateSettings(settings.copy(webDav = d))
                            onPullWebDav(d, syncPassphrase.trim())
                        },
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(Icons.Default.CloudDownload, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(5.dp))
                        Text(AppLang.bi(isEn, "拉取同步", "Pull"))
                    }
                    OutlinedButton(
                        enabled = busyText == null && syncPassphrase.trim().length >= 4 && davUrl.isNotBlank(),
                        onClick = {
                            val d = currentDav()
                            onUpdateSettings(settings.copy(webDav = d))
                            onPushWebDav(d, syncPassphrase.trim())
                        },
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(Icons.Default.CloudUpload, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(5.dp))
                        Text(AppLang.bi(isEn, "加密上传", "Push"))
                    }
                }
            }

            // 3b. Milestone C incremental sync card
            SettingsSectionCard(
                icon = Icons.Default.Sync,
                title = AppLang.bi(isEn, "Mac ↔ Android 增量同步", "Mac ↔ Android Incremental Sync"),
                subtitle = AppLang.bi(
                    isEn,
                    "账号元数据 / 群成员与会话绑定 / 群消息 / 设置按记录分片加密同步（PBKDF2 600k，口令至少 12 位）。Cookie 与登录态不同步：每个设备需各自登录；凭据同步不做，避免登录态扩散。首次配对请在两端填同一 WebDAV 目录与同一口令，先在一端同步再到另一端。",
                    "Per-record encrypted shards (PBKDF2 600k, passphrase >= 12). Cookies/login state never sync; log in on each device.",
                ),
            ) {
                val strength = SyncEngine.passphraseStrength(syncPassphrase.trim())
                Text(
                    text = when {
                        syncPassphrase.trim().length < 12 ->
                            AppLang.bi(isEn, "口令强度：不足 12 位，不能用于增量同步", "Passphrase too short for incremental sync (min 12)")
                        strength <= 1 -> AppLang.bi(isEn, "口令强度：弱，建议加长并混合大小写/数字/符号", "Passphrase strength: weak")
                        strength == 2 -> AppLang.bi(isEn, "口令强度：中", "Passphrase strength: medium")
                        strength == 3 -> AppLang.bi(isEn, "口令强度：强", "Passphrase strength: strong")
                        else -> AppLang.bi(isEn, "口令强度：很强", "Passphrase strength: very strong")
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(8.dp))
                SettingsToggleRow(
                    title = AppLang.bi(isEn, "自动增量同步", "Auto incremental sync"),
                    subtitle = AppLang.bi(
                        isEn,
                        "默认关，手动开启；开启后先手动同步一次，本次运行内每 5 分钟自动双向同步。口令只存内存不落盘，重启后需再手动同步一次",
                        "Off by default. After enabling, sync once manually; then auto-syncs every 5 min this session. Passphrase is memory-only.",
                    ),
                    checked = settings.autoSyncEnabled,
                    onCheckedChange = { onUpdateSettings(settings.copy(autoSyncEnabled = it)) },
                )
                Spacer(Modifier.height(8.dp))
                SettingsToggleRow(
                    title = AppLang.bi(isEn, "同步附件文件本体", "Sync artifact file bodies"),
                    subtitle = AppLang.bi(
                        isEn,
                        "默认只同步附件元数据；开启后图片/视频/文件按 sha256 加密分片增量传",
                        "Off: metadata only. On: encrypted chunked bodies by sha256.",
                    ),
                    checked = settings.artifactSyncEnabled,
                    onCheckedChange = { onUpdateSettings(settings.copy(artifactSyncEnabled = it)) },
                )
                Spacer(Modifier.height(8.dp))
                P1NumberField(
                    label = AppLang.bi(isEn, "产物同步单文件上限 MB", "Artifact sync max file MB"),
                    initial = (settings.artifactSyncMaxFileBytes / (1024 * 1024)).toString(),
                ) { mb ->
                    onUpdateSettings(settings.copy(artifactSyncMaxFileBytes = mb * 1024 * 1024))
                }
                P1NumberField(
                    label = AppLang.bi(isEn, "产物同步总量上限 MB", "Artifact sync max total MB"),
                    initial = (settings.artifactSyncMaxTotalBytes / (1024 * 1024)).toString(),
                ) { mb ->
                    onUpdateSettings(settings.copy(artifactSyncMaxTotalBytes = mb * 1024 * 1024))
                }
                P1NumberField(
                    label = AppLang.bi(
                        isEn,
                        "额度避开阈值 %（已用达到则群聊派活避开）",
                        "Quota avoid threshold % used",
                    ),
                    initial = settings.quotaAvoidThresholdPercent.toString(),
                ) { pct ->
                    onUpdateSettings(
                        settings.copy(quotaAvoidThresholdPercent = pct.toInt().coerceIn(1, 100)),
                    )
                }
                P1NumberField(
                    label = AppLang.bi(isEn, "群聊归档保留天数", "Group archive keep days"),
                    initial = settings.groupArchiveKeepDays.toString(),
                ) { days ->
                    onUpdateSettings(settings.copy(groupArchiveKeepDays = days.toInt()))
                }
                P1NumberField(
                    label = AppLang.bi(
                        isEn,
                        "群聊归档每群保留消息数",
                        "Group archive keep messages per group",
                    ),
                    initial = settings.groupArchiveKeepMessagesPerGroup.toString(),
                ) { count ->
                    onUpdateSettings(
                        settings.copy(groupArchiveKeepMessagesPerGroup = count.toInt()),
                    )
                }
                Text(
                    AppLang.bi(
                        isEn,
                        "数值改完即保存；产物上限只影响同步，不影响本机保存。",
                        "Numbers save as typed; artifact caps affect sync only.",
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    text = when {
                        syncState.lastSyncAtMs > 0L && syncState.lastStatus == "ok" ->
                            AppLang.bi(isEn, "上次同步：", "Last sync: ") +
                                java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault())
                                    .format(java.util.Date(syncState.lastSyncAtMs)) +
                                " · " + syncState.lastSummary
                        syncState.lastStatus == "error" ->
                            AppLang.bi(isEn, "上次同步失败：", "Last sync failed: ") + syncState.lastError
                        else -> AppLang.bi(isEn, "尚未同步", "Not synced yet")
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (syncState.conflicts.isNotEmpty()) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = AppLang.bi(
                            isEn,
                            "冲突副本已保留 ${syncState.conflicts.size} 条（记录级 LWW，落败版本未丢弃；确认无用后可清除）",
                            "${syncState.conflicts.size} conflict copies kept (record-level LWW; dismiss when no longer needed)",
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = AtelierWarn,
                    )
                    // Milestone D: conflict-copy list (latest 20), payload
                    // preview truncated; dismiss one or clear all.
                    syncState.conflicts.withIndex().reversed().take(20).forEach { (idx, c) ->
                        Spacer(Modifier.height(6.dp))
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .border(0.5.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(10.dp))
                                .padding(10.dp),
                        ) {
                            Text(
                                text = c.recordId + if (c.discardedDeleted) {
                                    AppLang.bi(isEn, " · 落败版本为删除", " · discarded was a deletion")
                                } else "",
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.Medium,
                            )
                            Text(
                                text = (if (c.atMs > 0) {
                                    java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault())
                                        .format(java.util.Date(c.atMs)) + " · "
                                } else "") +
                                    AppLang.bi(isEn, "保留设备 ", "kept ") + c.keptDeviceId.take(12) +
                                    AppLang.bi(isEn, " · 副本设备 ", " · discarded ") + c.discardedDeviceId.take(12),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (c.discardedPayloadJson.isNotBlank()) {
                                Text(
                                    text = c.discardedPayloadJson.take(500) +
                                        if (c.discardedPayloadJson.length > 500) "…" else "",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Spacer(Modifier.height(4.dp))
                            OutlinedButton(
                                onClick = { onDismissSyncConflict(idx) },
                                shape = RoundedCornerShape(8.dp),
                            ) { Text(AppLang.bi(isEn, "清除此副本", "Dismiss copy")) }
                        }
                    }
                    if (syncState.conflicts.size > 20) {
                        Text(
                            text = AppLang.bi(
                                isEn,
                                "仅显示最近 20 条，共 ${syncState.conflicts.size} 条",
                                "Showing latest 20 of ${syncState.conflicts.size}",
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.height(6.dp))
                    OutlinedButton(
                        onClick = { onDismissSyncConflict(-1) },
                        shape = RoundedCornerShape(8.dp),
                    ) { Text(AppLang.bi(isEn, "清空全部冲突副本", "Clear all conflict copies")) }
                }
                Spacer(Modifier.height(10.dp))
                Button(
                    enabled = busyText == null && syncPassphrase.trim().length >= 12 && davUrl.isNotBlank(),
                    onClick = {
                        val d = currentDav()
                        onUpdateSettings(settings.copy(webDav = d))
                        onSyncNow(d, syncPassphrase.trim(), false)
                    },
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.Default.Sync, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(5.dp))
                    Text(AppLang.bi(isEn, "立即增量同步（双向）", "Sync Now (bidirectional)"))
                }
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedButton(
                        enabled = busyText == null && syncPassphrase.trim().length >= 12,
                        onClick = { onExportSyncPackage(syncPassphrase.trim()) },
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.weight(1f),
                    ) { Text(AppLang.bi(isEn, "导出同步包", "Export Package")) }
                    OutlinedButton(
                        enabled = busyText == null && syncPassphrase.trim().length >= 12,
                        onClick = { onImportSyncPackage(syncPassphrase.trim()) },
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.weight(1f),
                    ) { Text(AppLang.bi(isEn, "导入同步包", "Import Package")) }
                }
                Spacer(Modifier.height(4.dp))
                OutlinedButton(
                    enabled = busyText == null && syncPassphrase.trim().length >= 12 && davUrl.isNotBlank(),
                    onClick = {
                        val d = currentDav()
                        onUpdateSettings(settings.copy(webDav = d))
                        onSyncNow(d, syncPassphrase.trim(), true)
                    },
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(AppLang.bi(
                        isEn,
                        "重置远端同步（换口令/口令遗失时覆盖远端分片）",
                        "Reset Remote Sync (overwrite after passphrase change/loss)",
                    ))
                }
            }

            // 4. Appearance, Language & WebView Engine Card
            SettingsSectionCard(
                icon = Icons.Default.Palette,
                title = AppLang.bi(isEn, "外观、语言与浏览器内核", "Appearance, Language & Engine"),
                subtitle = AppLang.bi(isEn, "定制语言、主题、保活数量与页面模式", "Language, theme, warm pool & WebView mode"),
            ) {
                Text(AppLang.bi(isEn, "界面语言 / Language", "Language / 界面语言"), style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Medium)
                Spacer(Modifier.height(8.dp))
                PillSelectorRow(
                    options = listOf(
                        "system" to AppLang.bi(isEn, "跟随系统", "System"),
                        "zh-CN" to "简体中文",
                        "en-US" to "English",
                    ),
                    selectedKey = settings.language,
                    onSelect = { onUpdateSettings(settings.copy(language = it)) },
                )

                Spacer(Modifier.height(12.dp))
                Text(AppLang.bi(isEn, "主题模式", "Theme"), style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Medium)
                Spacer(Modifier.height(8.dp))
                PillSelectorRow(
                    options = listOf(
                        "system" to AppLang.bi(isEn, "跟随系统", "System"),
                        "light" to AppLang.bi(isEn, "浅色纸白", "Light"),
                        "dark" to AppLang.bi(isEn, "深色护眼", "Dark"),
                    ),
                    selectedKey = settings.darkMode,
                    onSelect = { onUpdateSettings(settings.copy(darkMode = it)) },
                )

                Spacer(Modifier.height(12.dp))
                Text(AppLang.bi(isEn, "后台秒切保活窗口数", "Warm WebView Pool Size"), style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Medium)
                Spacer(Modifier.height(8.dp))
                PillSelectorRow(
                    options = listOf(
                        "2" to AppLang.bi(isEn, "2 个（省内存）", "2 (Light)"),
                        "4" to AppLang.bi(isEn, "4 个（均衡）", "4 (Balanced)"),
                        "6" to AppLang.bi(isEn, "6 个（极速）", "6 (Fast)"),
                    ),
                    selectedKey = settings.maxWarmWebViews.toString(),
                    onSelect = { onUpdateSettings(settings.copy(maxWarmWebViews = it.toIntOrNull() ?: 4)) },
                )

                HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp), thickness = 0.5.dp)

                SettingsToggleRow(
                    title = AppLang.bi(isEn, "桌面版网页 UA 模式", "Desktop Browser User-Agent"),
                    subtitle = AppLang.bi(isEn, "适合平板或大屏手机查看完整桌面排版", "Useful on tablets or large screens"),
                    checked = settings.desktopUserAgent,
                    onCheckedChange = { onUpdateSettings(settings.copy(desktopUserAgent = it)) },
                )

                HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp), thickness = 0.5.dp)

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            AppLang.bi(isEn, "系统 WebView 内核版本", "System WebView Version"),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            text = if (multiProfileSupported) {
                                AppLang.bi(
                                    isEn,
                                    "v$systemWebViewVersion · 已启用原生多 Profile 隔离",
                                    "v$systemWebViewVersion · Native Multi-Profile Active",
                                )
                            } else {
                                AppLang.bi(
                                    isEn,
                                    "v$systemWebViewVersion · 建议升级 Android System WebView 119+",
                                    "v$systemWebViewVersion · Update Android System WebView to 119+",
                                )
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = if (multiProfileSupported) AtelierOnline else AtelierWarn,
                        )
                    }
                    Box(
                        modifier = Modifier
                            .size(10.dp)
                            .clip(CircleShape)
                            .background(if (multiProfileSupported) AtelierOnline else AtelierWarn)
                    )
                }
            }

            // 5. About & In-App Update Card
            SettingsSectionCard(
                icon = Icons.Default.Info,
                title = "MuseMux for Android",
                subtitle = AppLang.bi(
                    isEn,
                    "当前版本 v${BuildConfig.VERSION_NAME} · MIT 免费开源",
                    "Version v${BuildConfig.VERSION_NAME} · Open Source (MIT)",
                ),
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Button(
                        enabled = busyText == null && updateDownloadProgress == null,
                        onClick = onCheckUpdate,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.weight(1f),
                    ) { Text(AppLang.bi(isEn, "检查更新", "Check Updates")) }
                    OutlinedButton(
                        onClick = { onOpenUrl("https://github.com/zgyi9023/musemux") },
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.weight(1f),
                    ) { Text("GitHub") }
                }
                if (updateInfo != null) {
                    Spacer(Modifier.height(10.dp))
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            Text(
                                text = if (updateInfo.hasUpdate) {
                                    AppLang.bi(isEn, "发现新版本 ${updateInfo.tagName}", "New version ${updateInfo.tagName} available")
                                } else {
                                    AppLang.bi(isEn, "当前已是最新版本（${updateInfo.tagName}）", "Up to date (${updateInfo.tagName})")
                                },
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                            )
                            val notes = updateInfo.notesFor(isEn)
                            if (notes.isNotBlank()) {
                                Spacer(Modifier.height(4.dp))
                                Text(notes, style = MaterialTheme.typography.bodySmall)
                            }
                            if (updateDownloadProgress != null) {
                                Spacer(Modifier.height(8.dp))
                                val pct = (updateDownloadProgress * 100f).toInt().coerceIn(0, 100)
                                Text(
                                    text = AppLang.bi(isEn, "下载并校验 SHA-256（$pct%）…", "Downloading & verifying ($pct%)…"),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                                Spacer(Modifier.height(4.dp))
                                LinearProgressIndicator(
                                    progress = { updateDownloadProgress.coerceIn(0f, 1f) },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            } else if (updateInfo.hasUpdate) {
                                Spacer(Modifier.height(8.dp))
                                Button(
                                    onClick = {
                                        if (updateInfo.apkDownloadUrl != null) {
                                            onInstallUpdate(updateInfo)
                                        } else {
                                            onOpenUrl(updateInfo.htmlUrl)
                                        }
                                    },
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text(
                                        if (updateInfo.apkDownloadUrl != null) {
                                            AppLang.bi(isEn, "立即更新（应用内校验安装）", "Update Now (In-App Install)")
                                        } else {
                                            AppLang.bi(isEn, "前往 Release 页面", "Open Release Page")
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
private fun SettingsSectionCard(
    icon: ImageVector,
    title: String,
    subtitle: String,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(16.dp)),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(MaterialTheme.colorScheme.primaryContainer),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp),
                    )
                }
                Spacer(Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    Text(
                        subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Spacer(Modifier.height(14.dp))
            content()
        }
    }
}

@Composable
private fun SettingsToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.width(10.dp))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun ActionTileButton(
    icon: ImageVector,
    title: String,
    subtitle: String,
    primary: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val bg = if (primary) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant
    val borderColor = if (primary) MaterialTheme.colorScheme.primary.copy(alpha = 0.35f) else MaterialTheme.colorScheme.outline
    val fg = if (primary) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface

    Column(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(bg)
            .border(1.dp, borderColor, RoundedCornerShape(12.dp))
            .clickable { onClick() }
            .padding(12.dp),
    ) {
        Icon(icon, contentDescription = null, tint = fg, modifier = Modifier.size(20.dp))
        Spacer(Modifier.height(6.dp))
        Text(title, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, color = fg)
        Text(
            subtitle,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun PillSelectorRow(
    options: List<Pair<String, String>>,
    selectedKey: String,
    onSelect: (String) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(11.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        options.forEach { (key, label) ->
            val selected = key == selectedKey
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(9.dp))
                    .background(if (selected) MaterialTheme.colorScheme.surface else Color.Transparent)
                    .then(
                        if (selected) Modifier.border(
                            0.5.dp,
                            MaterialTheme.colorScheme.outline,
                            RoundedCornerShape(9.dp),
                        ) else Modifier
                    )
                    .clickable { onSelect(key) }
                    .padding(vertical = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                    color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}


@Composable
private fun P1NumberField(label: String, initial: String, onCommit: (Long) -> Unit) {
    var text by remember(initial) { mutableStateOf(initial) }
    OutlinedTextField(
        value = text,
        onValueChange = { value ->
            text = value.filter { it.isDigit() }
            text.toLongOrNull()?.takeIf { it > 0 }?.let(onCommit)
        },
        label = { Text(label) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
    Spacer(Modifier.height(8.dp))
}
