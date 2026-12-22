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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Backup
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import org.museswitcher.android.data.AccountRecord
import org.museswitcher.android.data.AppSettings
import org.museswitcher.android.data.MemoryBackupPendingJob
import org.museswitcher.android.data.MemoryBackupRecord
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 记忆备份 page: per-account backup switches + last status, schedule,
 * version history (delete / export / desensitized preview / restore),
 * and suspended confirmation cards. Style mirrors SettingsScreen.
 *
 * The passphrase is the incremental-sync passphrase (same on both
 * devices, >= 12 chars), held in memory only by MainActivity.
 */
@Composable
fun MemoryBackupScreen(
    snackbarHostState: SnackbarHostState,
    accounts: List<AccountRecord>,
    settings: AppSettings,
    backups: List<MemoryBackupRecord>,
    pendingJobs: List<MemoryBackupPendingJob>,
    runningAccountIds: Set<String>,
    passphraseArmed: Boolean,
    restoreLastResult: String,
    preview: Pair<String, List<Pair<String, Int>>>?,
    isEn: Boolean,
    onBack: () -> Unit,
    onArmPassphrase: (String) -> Unit,
    onClearPassphrase: () -> Unit,
    onUpdateSettings: (AppSettings) -> Unit,
    onToggleAccount: (String, Boolean) -> Unit,
    onBackupNow: (String) -> Unit,
    onDeleteBackup: (String) -> Unit,
    onExportBackup: (MemoryBackupRecord) -> Unit,
    onPreviewBackup: (String) -> Unit,
    onDismissPreview: () -> Unit,
    onRestore: (backupId: String, targetAccountId: String, mode: String) -> Unit,
    onDecideApproval: (jobId: String, decision: String) -> Unit,
) {
    var passphraseInput by remember { mutableStateOf("") }
    var deleteTarget by remember { mutableStateOf<MemoryBackupRecord?>(null) }
    var restoreTarget by remember { mutableStateOf<MemoryBackupRecord?>(null) }

    BackHandler { onBack() }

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
                        IconButton(onClick = onBack) {
                            Icon(
                                Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = AppLang.bi(isEn, "返回", "Back"),
                            )
                        }
                        Text(
                            text = AppLang.bi(isEn, "记忆备份", "Memory Backup"),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                    if (runningAccountIds.isNotEmpty()) {
                        LinearProgressIndicator(
                            modifier = Modifier.fillMaxWidth().height(2.dp),
                        )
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
            // 说明 + 口令
            MbSectionCard(
                icon = Icons.Default.Shield,
                title = AppLang.bi(isEn, "加密记忆快照", "Encrypted Memory Snapshots"),
                subtitle = AppLang.bi(
                    isEn,
                    "让账号读出自己的记忆文件，加密保存并随增量同步到另一端；双端同一口令互恢复。备份/恢复都会消耗该账号额度。本地只存密文，口令仅存内存。",
                    "Each account reads out its memory files; snapshots are encrypted and sync to the other device. Backup/restore consumes account quota. Only ciphertext is stored; the passphrase stays in memory.",
                ),
            ) {
                if (passphraseArmed) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            AppLang.bi(
                                isEn,
                                "同步/备份口令已设置（本次运行内存中）",
                                "Sync/backup passphrase armed (in memory)",
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedButton(onClick = onClearPassphrase) {
                            Text(AppLang.bi(isEn, "清除", "Clear"))
                        }
                    }
                } else {
                    OutlinedTextField(
                        value = passphraseInput,
                        onValueChange = { passphraseInput = it },
                        label = {
                            Text(
                                AppLang.bi(
                                    isEn,
                                    "同步/备份口令（至少 12 位，与增量同步同一口令）",
                                    "Sync/backup passphrase (min 12, same as sync)",
                                ),
                            )
                        },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(8.dp))
                    Button(
                        onClick = {
                            onArmPassphrase(passphraseInput.trim())
                            passphraseInput = ""
                        },
                        enabled = passphraseInput.trim().length >= 12,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(AppLang.bi(isEn, "设置口令（仅存内存）", "Arm Passphrase (memory only)"))
                    }
                    Text(
                        AppLang.bi(
                            isEn,
                            "未设置口令不能备份/恢复/导出。定时备份也需要本次运行先设置口令，且 App 在前台时才会执行（启动会补跑逾期的）。",
                            "No passphrase, no backup/restore/export. Scheduled backups need the passphrase armed this session and the app in foreground (overdue ones catch up on launch).",
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                }
            }

            // 待确认卡
            if (pendingJobs.isNotEmpty()) {
                MbSectionCard(
                    icon = Icons.Default.Backup,
                    title = AppLang.bi(isEn, "等待确认", "Waiting for Confirmation"),
                    subtitle = AppLang.bi(
                        isEn,
                        "账号弹出了确认卡，任务已挂起（不会自动批准）。处理后自动继续。",
                        "A confirmation card suspended the job (never auto-approved). It resumes after your decision.",
                    ),
                ) {
                    pendingJobs.forEach { job ->
                        Column(modifier = Modifier.padding(vertical = 6.dp)) {
                            Text(
                                AppLang.bi(
                                    isEn,
                                    (if (job.kind == "backup") "备份" else "恢复") +
                                        " · ${job.accountAlias}",
                                    (if (job.kind == "backup") "Backup" else "Restore") +
                                        " · ${job.accountAlias}",
                                ),
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                            if (job.approval.summary.isNotBlank()) {
                                Text(
                                    job.approval.summary,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier.padding(top = 6.dp),
                            ) {
                                job.approval.options.forEach { opt ->
                                    OutlinedButton(
                                        onClick = { onDecideApproval(job.jobId, opt.decision) },
                                    ) {
                                        Text(opt.label.ifBlank { opt.decision })
                                    }
                                }
                            }
                        }
                        HorizontalDivider(thickness = 0.5.dp)
                    }
                }
            }

            // 定时设置
            MbSectionCard(
                icon = Icons.Default.Schedule,
                title = AppLang.bi(isEn, "定时备份", "Schedule"),
                subtitle = AppLang.bi(
                    isEn,
                    "App 前台运行时按间隔备份已开启的账号（同账号串行，最多同时 2 个）；启动补跑逾期。",
                    "While in foreground, enabled accounts back up on the interval (serial per account, max 2 at once); overdue catch up on launch.",
                ),
            ) {
                MbPillRow(
                    options = listOf(
                        "off" to AppLang.bi(isEn, "关", "Off"),
                        "6h" to AppLang.bi(isEn, "6 小时", "6h"),
                        "daily" to AppLang.bi(isEn, "每天", "Daily"),
                        "weekly" to AppLang.bi(isEn, "每周", "Weekly"),
                    ),
                    selectedKey = settings.memoryBackupInterval,
                    onSelect = { onUpdateSettings(settings.copy(memoryBackupInterval = it)) },
                )
                Spacer(Modifier.height(10.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        AppLang.bi(
                            isEn,
                            "每账号保留份数：${settings.memoryBackupKeep}",
                            "Keep per account: ${settings.memoryBackupKeep}",
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedButton(
                        onClick = {
                            onUpdateSettings(
                                settings.copy(
                                    memoryBackupKeep =
                                        (settings.memoryBackupKeep - 1).coerceAtLeast(1),
                                ),
                            )
                        },
                    ) { Text("−") }
                    Spacer(Modifier.width(6.dp))
                    OutlinedButton(
                        onClick = {
                            onUpdateSettings(
                                settings.copy(
                                    memoryBackupKeep =
                                        (settings.memoryBackupKeep + 1).coerceAtMost(50),
                                ),
                            )
                        },
                    ) { Text("+") }
                }
                Text(
                    AppLang.bi(
                        isEn,
                        "超出保留份数的最旧备份会被修剪，删除会同步到另一端。",
                        "Older backups beyond the keep count are pruned; deletions sync.",
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            // 账号列表
            MbSectionCard(
                icon = Icons.Default.Backup,
                title = AppLang.bi(isEn, "账号", "Accounts"),
                subtitle = AppLang.bi(
                    isEn,
                    "立即备份会向该账号发送固定备份指令（专用会话「Switcher记忆备份·账号名」），消耗额度。",
                    "Back up now sends the fixed backup instruction (dedicated session) and consumes quota.",
                ),
            ) {
                if (accounts.isEmpty()) {
                    Text(
                        AppLang.bi(isEn, "暂无账号", "No accounts"),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                accounts.forEach { acc ->
                    val running = acc.id in runningAccountIds
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(vertical = 6.dp),
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                acc.alias,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                statusLine(acc, running, isEn),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = acc.memoryBackupEnabled,
                            onCheckedChange = { onToggleAccount(acc.id, it) },
                        )
                        Spacer(Modifier.width(8.dp))
                        Button(
                            onClick = { onBackupNow(acc.id) },
                            enabled = passphraseArmed && !running,
                            shape = RoundedCornerShape(10.dp),
                        ) {
                            Text(
                                AppLang.bi(
                                    isEn,
                                    if (running) "备份中…" else "立即备份",
                                    if (running) "Running…" else "Back Up",
                                ),
                            )
                        }
                    }
                    HorizontalDivider(thickness = 0.5.dp)
                }
                if (restoreLastResult.isNotBlank()) {
                    Text(
                        AppLang.bi(isEn, "上次恢复：", "Last restore: ") + restoreLastResult,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
            }

            // 版本历史
            MbSectionCard(
                icon = Icons.Default.History,
                title = AppLang.bi(isEn, "版本历史", "Version History"),
                subtitle = AppLang.bi(
                    isEn,
                    "导出会解密写出明文快照文件，请妥善保管；预览只显示段名与字数。",
                    "Export decrypts to a plaintext file — keep it safe. Preview shows section names and sizes only.",
                ),
            ) {
                if (backups.isEmpty()) {
                    Text(
                        AppLang.bi(isEn, "暂无备份", "No backups yet"),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                backups.sortedByDescending { it.createdAtMs }.forEach { b ->
                    Column(modifier = Modifier.padding(vertical = 6.dp)) {
                        Text(
                            "${b.accountAlias} · ${formatTime(b.createdAtMs)}",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            AppLang.bi(
                                isEn,
                                "${b.sectionCount} 段 · ${formatSize(b.sizeBytes)} · 哈希 ${b.sha256.take(8)} · ${b.deviceId}",
                                "${b.sectionCount} sections · ${formatSize(b.sizeBytes)} · sha ${b.sha256.take(8)} · ${b.deviceId}",
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.padding(top = 6.dp),
                        ) {
                            OutlinedButton(
                                onClick = { onPreviewBackup(b.id) },
                                enabled = passphraseArmed,
                            ) { Text(AppLang.bi(isEn, "预览", "Preview")) }
                            OutlinedButton(
                                onClick = { onExportBackup(b) },
                                enabled = passphraseArmed,
                            ) { Text(AppLang.bi(isEn, "导出", "Export")) }
                            OutlinedButton(
                                onClick = { restoreTarget = b },
                                enabled = passphraseArmed,
                            ) { Text(AppLang.bi(isEn, "恢复", "Restore")) }
                            OutlinedButton(onClick = { deleteTarget = b }) {
                                Text(AppLang.bi(isEn, "删除", "Delete"))
                            }
                        }
                    }
                    HorizontalDivider(thickness = 0.5.dp)
                }
            }

            Spacer(Modifier.height(16.dp))
        }
    }

    deleteTarget?.let { b ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text(AppLang.bi(isEn, "删除这份记忆备份？", "Delete this backup?")) },
            text = {
                Text(
                    AppLang.bi(
                        isEn,
                        "「${b.accountAlias}」${formatTime(b.createdAtMs)} 的备份将被删除，并同步到另一端。此操作不可撤销。",
                        "The ${formatTime(b.createdAtMs)} backup of \"${b.accountAlias}\" will be deleted and the deletion synced. This cannot be undone.",
                    ),
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    deleteTarget = null
                    onDeleteBackup(b.id)
                }) { Text(AppLang.bi(isEn, "删除", "Delete")) }
            },
            dismissButton = {
                TextButton(onClick = { deleteTarget = null }) {
                    Text(AppLang.bi(isEn, "取消", "Cancel"))
                }
            },
        )
    }

    restoreTarget?.let { b ->
        var targetId by remember(b.id) {
            mutableStateOf(
                accounts.firstOrNull { it.id == b.accountId }?.id
                    ?: accounts.firstOrNull()?.id ?: "",
            )
        }
        var mode by remember(b.id) { mutableStateOf("merge") }
        AlertDialog(
            onDismissRequest = { restoreTarget = null },
            title = { Text(AppLang.bi(isEn, "恢复记忆备份", "Restore Memory Backup")) },
            text = {
                Column {
                    Text(
                        AppLang.bi(
                            isEn,
                            "把「${b.accountAlias}」${formatTime(b.createdAtMs)} 的快照写入目标账号的记忆文件，会消耗目标账号额度。覆盖模式会以快照为准整体覆盖对应文件，请谨慎。",
                            "Writes the ${formatTime(b.createdAtMs)} snapshot of \"${b.accountAlias}\" into the target account's memory files (consumes its quota). Overwrite replaces files wholesale — be careful.",
                        ),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Spacer(Modifier.height(10.dp))
                    Text(
                        AppLang.bi(isEn, "目标账号", "Target account"),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                    )
                    accounts.forEach { acc ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { targetId = acc.id },
                        ) {
                            RadioButton(
                                selected = targetId == acc.id,
                                onClick = { targetId = acc.id },
                            )
                            Text(acc.alias, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth().clickable { mode = "merge" },
                    ) {
                        RadioButton(selected = mode == "merge", onClick = { mode = "merge" })
                        Text(
                            AppLang.bi(isEn, "合并（默认，去重保留较新）", "Merge (default)"),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth().clickable { mode = "overwrite" },
                    ) {
                        RadioButton(
                            selected = mode == "overwrite",
                            onClick = { mode = "overwrite" },
                        )
                        Text(
                            AppLang.bi(isEn, "覆盖（以快照为准）", "Overwrite"),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        restoreTarget = null
                        if (targetId.isNotBlank()) onRestore(b.id, targetId, mode)
                    },
                    enabled = targetId.isNotBlank(),
                ) { Text(AppLang.bi(isEn, "开始恢复", "Restore")) }
            },
            dismissButton = {
                TextButton(onClick = { restoreTarget = null }) {
                    Text(AppLang.bi(isEn, "取消", "Cancel"))
                }
            },
        )
    }

    preview?.let { (_, sections) ->
        AlertDialog(
            onDismissRequest = onDismissPreview,
            title = { Text(AppLang.bi(isEn, "脱敏预览", "Desensitized Preview")) },
            text = {
                Column {
                    sections.forEach { (name, chars) ->
                        Row(modifier = Modifier.fillMaxWidth()) {
                            Text(
                                name,
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                AppLang.bi(isEn, "$chars 字", "$chars chars"),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = onDismissPreview) {
                    Text(AppLang.bi(isEn, "关闭", "Close"))
                }
            },
        )
    }
}

private fun statusLine(acc: AccountRecord, running: Boolean, isEn: Boolean): String {
    val whenText = if (acc.lastMemoryBackupAtMs > 0) {
        formatTime(acc.lastMemoryBackupAtMs)
    } else {
        AppLang.bi(isEn, "从未备份", "Never backed up")
    }
    val status = when {
        running || acc.lastMemoryBackupStatus == "running" ->
            AppLang.bi(isEn, "备份中…", "Running…")
        acc.lastMemoryBackupStatus == "ok" -> AppLang.bi(isEn, "上次成功", "Last OK")
        acc.lastMemoryBackupStatus == "waiting_approval" ->
            AppLang.bi(isEn, "等待确认卡", "Waiting for confirmation")
        acc.lastMemoryBackupStatus == "needs_auth" ->
            AppLang.bi(isEn, "登录已过期", "Login expired")
        acc.lastMemoryBackupStatus.startsWith("error:") ->
            AppLang.bi(isEn, "失败：", "Failed: ") +
                acc.lastMemoryBackupStatus.removePrefix("error:")
        else -> ""
    }
    return listOf(whenText, status).filter { it.isNotBlank() }.joinToString(" · ")
}

private fun formatTime(ms: Long): String =
    if (ms <= 0) "—"
    else SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(ms))

private fun formatSize(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "${bytes / 1024} KB"
    else -> String.format(Locale.US, "%.1f MB", bytes / 1024.0 / 1024.0)
}

@Composable
private fun MbSectionCard(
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
                    Text(
                        title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                    )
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
private fun MbPillRow(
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
                    .background(
                        if (selected) MaterialTheme.colorScheme.surface
                        else Color.Transparent,
                    )
                    .then(
                        if (selected) Modifier.border(
                            0.5.dp,
                            MaterialTheme.colorScheme.outline,
                            RoundedCornerShape(9.dp),
                        ) else Modifier,
                    )
                    .clickable { onSelect(key) }
                    .padding(vertical = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                    color = if (selected) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
