package org.museswitcher.android.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.museswitcher.android.data.appendVoiceText
import org.museswitcher.android.data.RemoteDispatchRecord
import org.museswitcher.android.data.RemotePairingRecord
import org.museswitcher.android.data.remote.DEFAULT_RELAY_URL
import org.museswitcher.android.data.remote.ScannedPairing
import org.museswitcher.android.data.remote.RemoteController
import org.museswitcher.android.data.remote.RemoteCrypto
import org.museswitcher.android.data.remote.RemotePairing
import org.museswitcher.android.data.remote.RemotePhase
import org.museswitcher.android.ui.theme.AtelierDanger
import org.museswitcher.android.ui.theme.AtelierOnline
import org.museswitcher.android.ui.theme.AtelierWarn

/**
 * Remote control screen: pair this phone with the Mac (bound-device mode),
 * dispatch tasks over the encrypted relay session, and approve
 * confirmation cards from this bound device when the Mac has opted in
 * (docs/remote-relay.md §7.3). Decisions are signed, need a second
 * confirmation here, and are audited on the Mac. Never auto-approved.
 */
@Composable
fun RemoteScreen(
    snackbarHostState: SnackbarHostState,
    controller: RemoteController,
    pairing: RemotePairingRecord?,
    dispatches: List<RemoteDispatchRecord>,
    queuedCount: Int,
    keepAlive: Boolean,
    guideDismissed: Boolean,
    notificationsEnabled: Boolean,
    focusApprovals: Boolean,
    isEn: Boolean,
    onOpenApprovals: () -> Unit,
    onBack: () -> Unit,
    onShowMessage: (String) -> Unit,
    onGuideDismissedChange: (Boolean) -> Unit,
    onOpenNotificationSettings: () -> Unit,
) {
    val ui by controller.state.collectAsState()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    LaunchedEffect(Unit) {
        controller.ensureConnected()
        if (focusApprovals) onOpenApprovals()
    }

    var showScanner by remember { mutableStateOf(false) }
    val cameraPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            showScanner = true
        } else {
            onShowMessage(
                AppLang.bi(
                    isEn,
                    "未授予相机权限，可改用粘贴配对串或手输短码",
                    "Camera permission denied — paste the pairing string instead",
                ),
            )
        }
    }
    fun openScanner() {
        val granted = ContextCompat.checkSelfPermission(
            context, Manifest.permission.CAMERA,
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) showScanner = true
        else cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
    }

    if (showScanner) {
        RemoteQrScannerDialog(
            isEn = isEn,
            onDismiss = { showScanner = false },
            onScanned = { text ->
                showScanner = false
                when (val result = RemotePairing.parseScannedPairing(text)) {
                    is ScannedPairing.Relay -> {
                        onShowMessage(
                            AppLang.bi(
                                isEn,
                                "已识别公网加密中继配对码，正在连接…",
                                "Relay pairing code recognized, connecting…",
                            ),
                        )
                        controller.startPairing(result.payload)
                    }
                    is ScannedPairing.Lan -> {
                        onShowMessage(
                            AppLang.bi(
                                isEn,
                                "已识别局域网配对码，正在直连 ${result.payload.hostUrl} …",
                                "LAN pairing code recognized, connecting…",
                            ),
                        )
                        controller.startLanPairing(result.payload)
                    }
                    is ScannedPairing.Error -> onShowMessage(
                        AppLang.bi(isEn, "二维码不是有效的配对码：", "Not a valid pairing code: ") +
                            result.message,
                    )
                }
            },
        )
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            Surface(color = MaterialTheme.colorScheme.background, tonalElevation = 1.dp) {
                Column(modifier = Modifier.statusBarsPadding()) {
                    Row(
                        modifier = Modifier.fillMaxWidth().height(54.dp)
                            .padding(horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        IconButton(onClick = onBack, modifier = Modifier.size(36.dp)) {
                            Icon(
                                Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = "Back",
                            )
                        }
                        Icon(
                            Icons.Default.Computer,
                            contentDescription = null,
                            modifier = Modifier.size(20.dp),
                            tint = MaterialTheme.colorScheme.primary,
                        )
                        Spacer(Modifier.width(8.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                AppLang.bi(isEn, "远程设置 · 审批与派活", "Remote settings · Approvals & dispatch"),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                            )
                            Text(
                                phaseSubtitle(ui.phase, ui.hostOnline, pairing, isEn),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (pairing != null || ui.hasLanPairing) {
                            IconButton(
                                onClick = {
                                    scope.launch {
                                        runCatching { controller.refreshAll() }
                                            .onFailure {
                                                onShowMessage(it.message ?: "刷新失败")
                                            }
                                    }
                                },
                                enabled = ui.phase == RemotePhase.CONNECTED && !ui.refreshing,
                            ) {
                                if (ui.refreshing) {
                                    CircularProgressIndicator(modifier = Modifier.size(18.dp))
                                } else {
                                    Icon(Icons.Default.Refresh, contentDescription = "Refresh")
                                }
                            }
                        }
                    }
                    HorizontalDivider(thickness = 0.5.dp)
                }
            }
        },
    ) { innerPadding ->
        LazyColumn(
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 14.dp, vertical = 12.dp),
        ) {
            item {
                StatusCard(
                    controller = controller,
                    pairing = pairing,
                    queuedCount = queuedCount,
                    keepAlive = keepAlive,
                    isEn = isEn,
                    onScan = { openScanner() },
                    onShowMessage = onShowMessage,
                )
            }
            if (pairing == null && !ui.hasLanPairing) {
                item {
                    PairingCard(
                        controller = controller,
                        isEn = isEn,
                        onScan = { openScanner() },
                        onShowMessage = onShowMessage,
                    )
                }
            } else {
                item {
                    ApprovalsEntryCard(
                        controller = controller,
                        isEn = isEn,
                        onOpenApprovals = onOpenApprovals,
                    )
                }
                item {
                    DispatchComposerCard(
                        controller = controller,
                        isEn = isEn,
                        onShowMessage = onShowMessage,
                    )
                }
                item {
                    MembersGroupsCard(
                        controller = controller,
                        isEn = isEn,
                        onShowMessage = onShowMessage,
                    )
                }
                item {
                    DispatchHistoryCard(
                        controller = controller,
                        dispatches = dispatches,
                        isEn = isEn,
                        onShowMessage = onShowMessage,
                    )
                }
            }
            item {
                KeepAliveGuideCard(
                    paired = pairing != null || ui.hasLanPairing,
                    keepAlive = keepAlive,
                    guideDismissed = guideDismissed,
                    notificationsEnabled = notificationsEnabled,
                    isEn = isEn,
                    onToggleKeepAlive = { controller.setKeepAlive(it) },
                    onGuideDismissedChange = onGuideDismissedChange,
                    onOpenNotificationSettings = onOpenNotificationSettings,
                    onShowMessage = onShowMessage,
                )
            }
            item {
                Text(
                    AppLang.bi(
                        isEn,
                        "安全说明：本机以设备密钥绑定 Mac，每次连接独立加密；手机不持有房间密钥与账号 Cookie，" +
                            "但绑定后可经中继查看 Mac 上账号的聊天/群聊并发送消息（远程主机模式）。" +
                            "也不能操作终端/文件。确认卡仅已绑定设备可在 Mac 开启远程审批后处理，决定签名回传并在 Mac 留痕，" +
                            "绝不自动批准、超时不默认批准。无第三方推送：保活关闭且 App 被彻底杀掉时收不到审批通知，打开 App 会补拉待审批列表。",
                        "Bound by a device key with per-session encryption; no room key or cookies, " +
                            "no terminal/files. Only bound devices may decide cards, only after the Mac " +
                            "opts in; decisions are signed and audited, never auto-approved. No third-party " +
                            "push: if the app is killed with keep-alive off, open it to re-pull pending cards.",
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 4.dp),
                )
            }
        }
    }
}

private fun phaseSubtitle(
    phase: RemotePhase,
    hostOnline: Boolean?,
    pairing: RemotePairingRecord?,
    isEn: Boolean,
): String = when (phase) {
    RemotePhase.UNPAIRED -> AppLang.bi(isEn, "尚未绑定 Mac", "No Mac paired")
    RemotePhase.PAIRING_CONNECTING ->
        AppLang.bi(isEn, "配对中 · 连接中继", "Pairing · connecting")
    RemotePhase.PAIRING_WAITING_HOST ->
        AppLang.bi(isEn, "配对中 · 等待 Mac 上线", "Pairing · waiting for Mac")
    RemotePhase.PAIRING_AWAITING_CONFIRM ->
        AppLang.bi(isEn, "配对中 · 核对校验码", "Pairing · check the code")
    RemotePhase.CONNECTING ->
        AppLang.bi(isEn, "正在建立加密会话…", "Establishing encrypted session…")
    RemotePhase.HOST_OFFLINE ->
        AppLang.bi(isEn, "电脑离线 · 任务将排队", "Mac offline · tasks queue")
    RemotePhase.CONNECTED -> {
        val name = pairing?.hostName?.takeIf { it.isNotBlank() }
        AppLang.bi(
            isEn,
            "已连接${name?.let { " · $it" } ?: ""}",
            "Connected${name?.let { " · $it" } ?: ""}",
        )
    }
    RemotePhase.RECONNECTING ->
        AppLang.bi(isEn, "连接中断 · 重连中", "Reconnecting…")
    RemotePhase.ERROR -> AppLang.bi(isEn, "连接出错", "Connection error")
}

@Composable
private fun SectionCard(
    title: String,
    content: @Composable ColumnScope.() -> Unit,
) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface,
        ),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth()
            .border(
                0.5.dp, MaterialTheme.colorScheme.outlineVariant,
                RoundedCornerShape(14.dp),
            ),
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Text(
                title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.height(10.dp))
            content()
        }
    }
}

@Composable
private fun StatusDot(color: Color) {
    Box(
        modifier = Modifier.size(9.dp).clip(CircleShape).background(color),
    )
}

@Composable
private fun StatusCard(
    controller: RemoteController,
    pairing: RemotePairingRecord?,
    queuedCount: Int,
    keepAlive: Boolean,
    isEn: Boolean,
    onScan: () -> Unit,
    onShowMessage: (String) -> Unit,
) {
    val ui by controller.state.collectAsState()
    var showDeleteConfirm by remember { mutableStateOf(false) }

    if (showDeleteConfirm) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            title = { Text(AppLang.bi(isEn, "删除配对？", "Remove pairing?")) },
            text = {
                Text(
                    AppLang.bi(
                        isEn,
                        "将抹掉本机保存的绑定凭据并断开连接。Mac 上的设备登记需在 Mac 设备列表中撤销；" +
                            "之后如需再用，重新扫码配对即可。",
                        "This erases the stored binding credential and disconnects. " +
                            "Revoke the device on the Mac as well; re-pair by scanning again.",
                    ),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showDeleteConfirm = false
                        controller.deletePairing()
                        onShowMessage(AppLang.bi(isEn, "已删除配对", "Pairing removed"))
                    },
                ) { Text(AppLang.bi(isEn, "删除", "Remove"), color = AtelierDanger) }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteConfirm = false }) {
                    Text(AppLang.bi(isEn, "取消", "Cancel"))
                }
            },
        )
    }

    SectionCard(AppLang.bi(isEn, "连接状态", "Connection")) {
        val dotColor = when (ui.phase) {
            RemotePhase.CONNECTED -> AtelierOnline
            RemotePhase.HOST_OFFLINE, RemotePhase.PAIRING_WAITING_HOST,
            RemotePhase.RECONNECTING -> AtelierWarn
            RemotePhase.ERROR -> AtelierDanger
            else -> MaterialTheme.colorScheme.onSurfaceVariant
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            StatusDot(dotColor)
            Spacer(Modifier.width(8.dp))
            Text(
                phaseSubtitle(ui.phase, ui.hostOnline, pairing, isEn),
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
            if (ui.phase == RemotePhase.CONNECTING ||
                ui.phase == RemotePhase.PAIRING_CONNECTING ||
                ui.phase == RemotePhase.RECONNECTING
            ) {
                CircularProgressIndicator(modifier = Modifier.size(16.dp))
            }
        }
        ui.statusMessage?.let { message ->
            Spacer(Modifier.height(6.dp))
            Text(
                message,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        ui.errorMessage?.let { message ->
            Spacer(Modifier.height(6.dp))
            Text(
                message,
                style = MaterialTheme.typography.bodySmall,
                color = AtelierDanger,
            )
            Spacer(Modifier.height(8.dp))
            OutlinedButton(onClick = { controller.retry() }) {
                Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text(AppLang.bi(isEn, "重试", "Retry"))
            }
        }
        // Transport switch: bound relay vs LAN direct. Scanning a LAN
        // code never overwrites the relay binding and vice versa.
        Spacer(Modifier.height(10.dp))
        Text(
            AppLang.bi(
                isEn,
                "当前通道：" + if (ui.transport == "lan") {
                    "局域网直连${ui.lanHostUrl?.let { "（$it）" } ?: ""}"
                } else {
                    "公网加密中继（已绑定设备）"
                },
                "Transport: " + if (ui.transport == "lan") {
                    "LAN direct${ui.lanHostUrl?.let { " ($it)" } ?: ""}"
                } else {
                    "Encrypted relay (bound device)"
                },
            ),
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(8.dp))
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            OutlinedButton(onClick = onScan, modifier = Modifier.weight(1f)) {
                Icon(
                    Icons.Default.QrCodeScanner, contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    AppLang.bi(
                        isEn, "扫码（中继/局域网）", "Scan (relay/LAN)",
                    ),
                )
            }
            if (ui.transport == "lan" && ui.hasRelayPairing) {
                OutlinedButton(
                    onClick = {
                        controller.switchToRelay()
                        onShowMessage(
                            AppLang.bi(
                                isEn, "正在切回公网加密中继…",
                                "Switching back to relay…",
                            ),
                        )
                    },
                    modifier = Modifier.weight(1f),
                ) {
                    Text(AppLang.bi(isEn, "切回公网中继", "Use relay"))
                }
            } else if (ui.transport != "lan" && ui.hasLanPairing) {
                OutlinedButton(
                    onClick = {
                        controller.switchToLan()
                        onShowMessage(
                            AppLang.bi(
                                isEn, "正在局域网直连…",
                                "Connecting over LAN…",
                            ),
                        )
                    },
                    modifier = Modifier.weight(1f),
                ) {
                    Text(AppLang.bi(isEn, "局域网直连", "LAN direct"))
                }
            }
        }
        if (ui.transport == "lan") {
            Spacer(Modifier.height(6.dp))
            Text(
                AppLang.bi(
                    isEn,
                    "局域网直连走同一 Wi-Fi / Tailscale HTTP（令牌仅发往局域网地址）；" +
                        "已绑定设备的确认卡详情与决定另走端到端加密通道（P-256 ECDH + AES-GCM、" +
                        "设备签名防重放），未绑定请先扫中继码绑定一次。绝不自动批准。",
                    "LAN direct uses HTTP on your Wi-Fi/Tailscale (token only to LAN hosts); " +
                        "for bound devices, card detail and decisions travel end-to-end encrypted " +
                        "(P-256 ECDH + AES-GCM, device-signed). Never auto-approved.",
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (pairing != null || ui.hasLanPairing) {
            Spacer(Modifier.height(8.dp))
            val hostLine = buildString {
                if (pairing == null) {
                    append(
                        AppLang.bi(
                            isEn, "局域网直连 Mac", "LAN-direct Mac",
                        ),
                    )
                    ui.hostInfo?.hostName?.takeIf { it.isNotBlank() }?.let {
                        append(" · $it")
                    }
                    ui.hostInfo?.appVersion?.takeIf { it.isNotBlank() }?.let {
                        append(" · MuseMux $it")
                    }
                    append("\n")
                    append(ui.lanHostUrl ?: "")
                } else {
                append(pairing.hostName.ifBlank { AppLang.bi(isEn, "已绑定 Mac", "Paired Mac") })
                ui.hostInfo?.appVersion?.takeIf { it.isNotBlank() }?.let {
                    append(" · MuseMux $it")
                }
                append("\n")
                append(pairing.relayUrl)
                append(" · ")
                append(AppLang.bi(isEn, "房间 ", "room "))
                append(pairing.roomId.take(8))
                append("…")
                if (queuedCount > 0) {
                    append("\n")
                    append(
                        AppLang.bi(
                            isEn,
                            "$queuedCount 个任务排队等待发送",
                            "$queuedCount task(s) queued",
                        ),
                    )
                }
                if (ui.lastSyncAtMs > 0) {
                    append("\n")
                    append(AppLang.bi(isEn, "上次同步 ", "Last sync "))
                    append(formatTime(ui.lastSyncAtMs))
                }
                }
            }
            Text(
                hostLine,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(10.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        AppLang.bi(isEn, "后台保持连接", "Keep connected in background"),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        AppLang.bi(
                            isEn,
                            "开启后用前台服务保活（通知栏明示），等派活结果时不断线；国产 ROM 仍可能杀后台",
                            "Foreground-service keep-alive while waiting for results",
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = keepAlive,
                    onCheckedChange = { controller.setKeepAlive(it) },
                )
            }
            Spacer(Modifier.height(6.dp))
            TextButton(onClick = { showDeleteConfirm = true }) {
                Icon(
                    Icons.Default.Delete, contentDescription = null,
                    modifier = Modifier.size(16.dp), tint = AtelierDanger,
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    AppLang.bi(isEn, "删除配对", "Remove pairing"),
                    color = AtelierDanger,
                )
            }
        }
    }
}

@Composable
private fun PairingCard(
    controller: RemoteController,
    isEn: Boolean,
    onScan: () -> Unit,
    onShowMessage: (String) -> Unit,
) {
    val ui by controller.state.collectAsState()
    val clipboard = LocalClipboardManager.current
    var pasteText by remember { mutableStateOf("") }
    var showManual by remember { mutableStateOf(false) }
    var manualRelay by remember { mutableStateOf(DEFAULT_RELAY_URL) }
    var manualRoom by remember { mutableStateOf("") }
    var manualCode by remember { mutableStateOf("") }
    val pairingInFlight = ui.phase == RemotePhase.PAIRING_CONNECTING ||
        ui.phase == RemotePhase.PAIRING_WAITING_HOST ||
        ui.phase == RemotePhase.PAIRING_AWAITING_CONFIRM

    SectionCard(AppLang.bi(isEn, "绑定 Mac", "Pair with Mac")) {
        if (ui.phase == RemotePhase.PAIRING_AWAITING_CONFIRM && ui.sas != null) {
            Text(
                AppLang.bi(
                    isEn,
                    "校验码（须与 Mac 上显示的一致）",
                    "Verification code (must match the Mac)",
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                ui.sas!!.chunked(3).joinToString(" "),
                style = MaterialTheme.typography.displaySmall,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier.align(Alignment.CenterHorizontally),
            )
            Spacer(Modifier.height(6.dp))
            Text(
                AppLang.bi(
                    isEn,
                    "一致后在 Mac 上点「确认绑定」完成绑定；不一致请取消并重新生成二维码。",
                    "If it matches, confirm binding on the Mac; otherwise cancel and regenerate.",
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(10.dp))
            OutlinedButton(
                onClick = { controller.cancelPairing() },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(AppLang.bi(isEn, "取消配对", "Cancel pairing"))
            }
            return@SectionCard
        }

        Text(
            AppLang.bi(
                isEn,
                "两种扫码都支持：公网加密中继（Mac「手机互联」点「添加设备」，配对码一次性、5 分钟有效）；" +
                    "或局域网直连（Mac「局域网 / Tailscale 直连」页二维码，手机与 Mac 同一 Wi-Fi / Tailscale）。" +
                    "中继需自建/自备（见仓库 relay-worker 说明），App 不内置任何中继地址。",
                "Enable the relay on the Mac, tap Add Device, then scan to bind this phone. " +
                    "Codes are one-time and expire in 5 minutes.",
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(12.dp))
        Button(
            onClick = onScan,
            enabled = !pairingInFlight,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Icon(Icons.Default.QrCodeScanner, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(AppLang.bi(isEn, "扫码配对", "Scan QR code"))
        }
        Spacer(Modifier.height(14.dp))
        OutlinedTextField(
            value = pasteText,
            onValueChange = { pasteText = it },
            label = {
                Text(
                    AppLang.bi(
                        isEn,
                        "粘贴配对串 musemux://pair?… 或局域网链接 http://…/#pair=…",
                        "Paste musemux://pair?… or LAN link http://…/#pair=…",
                    ),
                )
            },
            modifier = Modifier.fillMaxWidth(),
            minLines = 2,
            maxLines = 4,
        )
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = {
                    val clip = clipboard.getText()?.text.orEmpty()
                    if (clip.isBlank()) {
                        onShowMessage(AppLang.bi(isEn, "剪贴板为空", "Clipboard is empty"))
                    } else {
                        pasteText = clip
                    }
                },
                modifier = Modifier.weight(1f),
            ) {
                Icon(Icons.Default.ContentPaste, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text(AppLang.bi(isEn, "从剪贴板粘贴", "Paste"))
            }
            Button(
                onClick = {
                    when (val result = RemotePairing.parseScannedPairing(pasteText)) {
                        is ScannedPairing.Relay -> {
                            onShowMessage(
                                AppLang.bi(
                                    isEn, "已识别中继配对串，正在连接…",
                                    "Relay pairing recognized, connecting…",
                                ),
                            )
                            controller.startPairing(result.payload)
                        }
                        is ScannedPairing.Lan -> {
                            onShowMessage(
                                AppLang.bi(
                                    isEn,
                                    "已识别局域网链接，正在直连 ${result.payload.hostUrl} …",
                                    "LAN link recognized, connecting…",
                                ),
                            )
                            controller.startLanPairing(result.payload)
                        }
                        is ScannedPairing.Error -> onShowMessage(result.message)
                    }
                },
                enabled = pasteText.isNotBlank() && !pairingInFlight,
                modifier = Modifier.weight(1f),
            ) {
                Text(AppLang.bi(isEn, "开始配对", "Pair"))
            }
        }
        Spacer(Modifier.height(10.dp))
        TextButton(onClick = { showManual = !showManual }) {
            Text(
                AppLang.bi(
                    isEn,
                    if (showManual) "收起手输短码" else "无法扫码？手输短码配对",
                    if (showManual) "Hide manual code" else "Enter code manually",
                ),
            )
        }
        if (showManual) {
            Text(
                AppLang.bi(
                    isEn,
                    "按 Mac 上显示的内容填写。短码路径安全性弱于扫码，请务必核对校验码。",
                    "Copy the values shown on the Mac. Manual codes are weaker than QR — check the SAS.",
                ),
                style = MaterialTheme.typography.bodySmall,
                color = AtelierWarn,
            )
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = manualRelay,
                onValueChange = { manualRelay = it },
                label = {
                    Text(
                        AppLang.bi(
                            isEn,
                            "中继地址（自建，如 https://relay.example.com）",
                            "Relay URL (self-hosted)",
                        ),
                    )
                },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = manualRoom,
                onValueChange = { manualRoom = it },
                label = { Text(AppLang.bi(isEn, "房间号", "Room ID")) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = manualCode,
                onValueChange = { manualCode = it.uppercase().take(12) },
                label = { Text(AppLang.bi(isEn, "8 位短码", "8-character code")) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(8.dp))
            Button(
                onClick = {
                    val relayError = RemotePairing.validateRelayUrl(manualRelay)
                    when {
                        relayError != null ->
                            onShowMessage("中继地址不合法：$relayError")
                        !RemotePairing.isValidRoomId(manualRoom) ->
                            onShowMessage(AppLang.bi(isEn, "房间号不合法", "Invalid room ID"))
                        !RemoteCrypto.isValidManualCode(manualCode) ->
                            onShowMessage(AppLang.bi(isEn, "短码须为 8 位", "Code must be 8 characters"))
                        else -> controller.startManualPairing(
                            manualRelay, manualRoom, manualCode,
                        )
                    }
                },
                enabled = !pairingInFlight,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(AppLang.bi(isEn, "用短码配对", "Pair with code"))
            }
        }
        if (pairingInFlight) {
            Spacer(Modifier.height(10.dp))
            OutlinedButton(
                onClick = { controller.cancelPairing() },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(AppLang.bi(isEn, "取消配对", "Cancel pairing"))
            }
        }
    }
}

@Composable
private fun ApprovalsEntryCard(
    controller: RemoteController,
    isEn: Boolean,
    onOpenApprovals: () -> Unit,
) {
    val ui by controller.state.collectAsState()
    val approvalAllowed = ui.hostInfo?.remoteApprovalAllowed
    SectionCard(
        AppLang.bi(
            isEn,
            "审批（待批 ${ui.confirmations.size}）",
            "Approvals (${ui.confirmations.size} pending)",
        ),
    ) {
        Text(
            when {
                ui.transport == "lan" && ui.lanApprovalReady == false -> AppLang.bi(
                    isEn,
                    "局域网审批需要已绑定设备：请先在 Mac「手机互联」点「添加设备」扫中继码绑定一次，之后局域网直连即可审批（端到端加密+签名）。",
                    "LAN approval needs a bound device: pair once via the relay QR, then LAN direct approves with E2E encryption + signature.",
                )
                ui.transport == "lan" -> AppLang.bi(
                    isEn,
                    "局域网直连可审批：确认卡详情与决定端到端加密、设备密钥签名回传 Mac 留痕，一次点选即提交，绝不自动批准。",
                    "LAN direct can approve: card detail and decisions are E2E-encrypted and device-signed. One tap submits; never auto-approved.",
                )
                approvalAllowed == false -> AppLang.bi(
                    isEn,
                    "Mac 未开启手机审批：Mac 顶部手机图标「手机互联 · Muse Relay」→" +
                        "「允许已绑定手机审批确认卡」→「开启远程审批」。开启前审批页会明确提示。",
                    "Remote approval is off on the Mac — enable it under " +
                        "手机互联 · Muse Relay → 允许已绑定手机审批确认卡.",
                )
                ui.confirmations.isNotEmpty() -> AppLang.bi(
                    isEn,
                    "有 ${ui.confirmations.size} 张确认卡等待你决定，点下方进入独立审批页处理" +
                        "（一次点选即提交、签名留痕，绝不自动批准）。",
                    "${ui.confirmations.size} card(s) waiting in the approval page.",
                )
                else -> AppLang.bi(
                    isEn,
                    "暂无待审批卡。成员任务需要确认时会出现在这里并弹通知，审批在独立页面处理。",
                    "No pending cards. Approvals live on their own page.",
                )
            },
            style = MaterialTheme.typography.bodySmall,
            color = if (approvalAllowed == false || (ui.transport == "lan" && ui.lanApprovalReady == false)) {
                AtelierWarn
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            fontWeight = if (approvalAllowed == false) {
                FontWeight.SemiBold
            } else {
                FontWeight.Normal
            },
        )
        Spacer(Modifier.height(10.dp))
        Button(onClick = onOpenApprovals, modifier = Modifier.fillMaxWidth()) {
            Icon(
                Icons.Default.NotificationsActive,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
            )
            Spacer(Modifier.width(6.dp))
            Text(
                AppLang.bi(
                    isEn,
                    if (ui.confirmations.isNotEmpty()) {
                        "打开审批页（待批 ${ui.confirmations.size}）"
                    } else {
                        "打开审批页"
                    },
                    "Open approvals",
                ),
            )
        }
    }
}

@Composable
private fun KeepAliveGuideCard(
    paired: Boolean,
    keepAlive: Boolean,
    guideDismissed: Boolean,
    notificationsEnabled: Boolean,
    isEn: Boolean,
    onToggleKeepAlive: (Boolean) -> Unit,
    onGuideDismissedChange: (Boolean) -> Unit,
    onOpenNotificationSettings: () -> Unit,
    onShowMessage: (String) -> Unit,
) {
    val context = LocalContext.current
    var status by remember {
        mutableStateOf(KeepAliveGuide.check(context, keepAlive))
    }
    fun recheck() { status = KeepAliveGuide.check(context, keepAlive) }
    // Returning from system settings recomposes; also poll while visible
    // so toggles made in settings show up without leaving the page.
    LaunchedEffect(keepAlive) {
        while (true) {
            recheck()
            delay(2_000L)
        }
    }
    val notificationLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        recheck()
        if (!granted) {
            onShowMessage(
                AppLang.bi(
                    isEn,
                    "未授予通知权限，可在系统通知设置中开启",
                    "Notification permission denied — enable it in system settings",
                ),
            )
        }
    }
    fun requestNotifications() {
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            notificationLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        } else {
            onOpenNotificationSettings()
        }
    }

    SectionCard(
        AppLang.bi(isEn, "保活与审批通知", "Keep-alive & approval alerts"),
    ) {
        Text(
            AppLang.bi(
                isEn,
                "审批通知靠与 Mac 的长连接送达，不接第三方推送。以下设置决定 App 在后台时能否及时弹通知；" +
                    "不设置也能用，只是被系统杀掉后要打开 App 才会补拉待审批列表。",
                "Approval alerts arrive over the Mac long-connection (no third-party push). " +
                    "These settings decide whether alerts arrive while backgrounded.",
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(10.dp))

        GuideRow(
            title = AppLang.bi(isEn, "通知权限", "Notification permission"),
            desc = AppLang.bi(
                isEn,
                "待审批时弹系统通知（声音/振动按系统默认），点通知直达审批列表",
                "System alert when a card needs approval; tap opens the approval list",
            ),
            stateText = when {
                status.notificationGranted && notificationsEnabled ->
                    AppLang.bi(isEn, "已开启", "On")
                status.notificationGranted ->
                    AppLang.bi(isEn, "系统已授权，App 内提醒开关未开（设置页开启）", "Granted; in-app alerts off")
                else -> AppLang.bi(isEn, "未授权", "Not granted")
            },
            ok = status.notificationGranted && notificationsEnabled,
            actionLabel = if (status.notificationGranted) {
                AppLang.bi(isEn, "通知设置", "Settings")
            } else {
                AppLang.bi(isEn, "去授权", "Grant")
            },
            onAction = {
                if (status.notificationGranted) onOpenNotificationSettings()
                else requestNotifications()
            },
        )
        HorizontalDivider(thickness = 0.5.dp, modifier = Modifier.padding(vertical = 8.dp))

        GuideRow(
            title = AppLang.bi(isEn, "审批通知渠道", "Approval notification channel"),
            desc = AppLang.bi(
                isEn,
                "审批提醒走独立「审批通知」渠道（高重要性、悬浮+锁屏可见），" +
                    "与任务完成、保活常驻通知分开；铃声/振动/重要性可在系统渠道页单独调",
                "Approvals use their own high-importance channel (heads-up + lock screen), " +
                    "separate from task-completion and keep-alive notices",
            ),
            stateText = when {
                status.approvalChannelMuted ->
                    AppLang.bi(
                        isEn,
                        "已被系统静音（重要性：无）——审批不会弹通知，点右侧恢复",
                        "Muted in system settings — approvals will not alert",
                    )
                status.approvalChannelImportance == null ->
                    AppLang.bi(isEn, "尚未创建（发一次测试通知即创建）", "Not created yet")
                (status.approvalChannelImportance ?: 0) >= 4 ->
                    AppLang.bi(isEn, "高重要性 · 悬浮提醒", "High importance · heads-up")
                else ->
                    AppLang.bi(
                        isEn,
                        "重要性偏低（${status.approvalChannelImportance}），可能不悬浮",
                        "Low importance (${status.approvalChannelImportance}); may not peek",
                    )
            },
            ok = (status.approvalChannelImportance ?: 0) >= 4,
            actionLabel = AppLang.bi(isEn, "渠道设置", "Channel"),
            onAction = { KeepAliveGuide.openApprovalChannelSettings(context, isEn) },
        )
        HorizontalDivider(thickness = 0.5.dp, modifier = Modifier.padding(vertical = 8.dp))

        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    AppLang.bi(isEn, "后台保活前台服务", "Background keep-alive service"),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    AppLang.bi(
                        isEn,
                        "默认关。开启后通知栏常驻一条明示通知、保持与 Mac 的连接，会增加耗电；" +
                            "关闭时 App 被杀后收不到审批通知，打开后补拉。" +
                            if (paired) "" else "需先绑定 Mac 才能开启。",
                        "Off by default. Keeps the Mac connection with a visible notification; " +
                            "uses more battery. Pair with a Mac first.",
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    when {
                        !paired -> AppLang.bi(isEn, "未绑定 Mac", "No Mac paired")
                        keepAlive && status.keepAliveServiceRunning ->
                            AppLang.bi(isEn, "已开启 · 服务运行中", "On · running")
                        keepAlive ->
                            AppLang.bi(isEn, "已开启 · 服务未运行（连接 Mac 后启动）", "On · not running yet")
                        else -> AppLang.bi(isEn, "已关闭", "Off")
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (keepAlive && status.keepAliveServiceRunning) AtelierOnline
                    else AtelierWarn,
                )
            }
            Switch(
                checked = keepAlive,
                enabled = paired,
                onCheckedChange = { enabled ->
                    if (enabled && !status.notificationGranted) requestNotifications()
                    onToggleKeepAlive(enabled)
                },
            )
        }
        HorizontalDivider(thickness = 0.5.dp, modifier = Modifier.padding(vertical = 8.dp))

        GuideRow(
            title = AppLang.bi(isEn, "忽略电池优化", "Ignore battery optimization"),
            desc = AppLang.bi(
                isEn,
                "加入白名单后系统更少在后台冻结/杀掉连接；会增加后台耗电，可随时在系统设置撤销",
                "Whitelisting reduces background freezing; uses more battery, revocable anytime",
            ),
            stateText = if (status.batteryIgnored) {
                AppLang.bi(isEn, "已加入白名单", "Whitelisted")
            } else {
                AppLang.bi(isEn, "未加入白名单", "Not whitelisted")
            },
            ok = status.batteryIgnored,
            actionLabel = AppLang.bi(isEn, "去设置", "Open"),
            onAction = { KeepAliveGuide.requestIgnoreBatteryOptimizations(context) },
        )
        HorizontalDivider(thickness = 0.5.dp, modifier = Modifier.padding(vertical = 8.dp))

        GuideRow(
            title = AppLang.bi(isEn, "自启动", "Autostart"),
            desc = AppLang.bi(
                isEn,
                "部分国产 ROM 需允许自启动，后台被杀后才能恢复连接。安卓没有标准检测接口，" +
                    "是否已开启无法确认，请在系统页里核对 MuseMux" +
                    (if (status.manufacturer.isNotBlank()) "（本机厂商：${status.manufacturer}）" else "") +
                    "；找不到对应页时会打开应用详情。",
                "Some ROMs need autostart allowed. Android has no API to detect it, " +
                    "so the state cannot be confirmed here — check MuseMux on the system page.",
            ),
            stateText = AppLang.bi(isEn, "无法检测（无标准接口）", "Cannot detect (no standard API)"),
            ok = false,
            actionLabel = AppLang.bi(isEn, "去设置", "Open"),
            onAction = { KeepAliveGuide.openAutostartSettings(context) },
        )

        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { recheck() }) {
                Text(AppLang.bi(isEn, "复检状态", "Re-check"))
            }
            TextButton(onClick = { onGuideDismissedChange(!guideDismissed) }) {
                Text(
                    if (guideDismissed) {
                        AppLang.bi(isEn, "重新开启打开时引导", "Re-enable launch guide")
                    } else {
                        AppLang.bi(isEn, "不再提醒", "Don't remind again")
                    },
                )
            }
        }
        if (guideDismissed) {
            Text(
                AppLang.bi(
                    isEn,
                    "打开 App 时不再弹保活引导；状态仍可在此页查看。",
                    "Launch guide off; status remains visible here.",
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun GuideRow(
    title: String,
    desc: String,
    stateText: String,
    ok: Boolean,
    actionLabel: String,
    onAction: () -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
            Text(
                desc,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                stateText,
                style = MaterialTheme.typography.bodySmall,
                color = if (ok) AtelierOnline else AtelierWarn,
            )
        }
        Spacer(Modifier.width(8.dp))
        OutlinedButton(onClick = onAction) { Text(actionLabel) }
    }
}

@Composable
private fun DispatchComposerCard(
    controller: RemoteController,
    isEn: Boolean,
    onShowMessage: (String) -> Unit,
) {
    val ui by controller.state.collectAsState()
    val scope = rememberCoroutineScope()
    var targetIsGroup by remember { mutableStateOf(true) }
    var selectedGroup by remember { mutableStateOf<String?>(null) }
    var selectedMember by remember { mutableStateOf<String?>(null) }
    var text by remember { mutableStateOf("") }
    var sending by remember { mutableStateOf(false) }
    val attachmentState = rememberRemoteAttachmentDraftState("dispatch")

    LaunchedEffect(ui.groups) {
        if (selectedGroup == null || ui.groups.none { it.name == selectedGroup }) {
            selectedGroup = ui.groups.firstOrNull()?.name
        }
    }
    LaunchedEffect(ui.members) {
        if (selectedMember == null || ui.members.none { it.name == selectedMember }) {
            selectedMember = ui.members.firstOrNull()?.name
        }
    }

    SectionCard(AppLang.bi(isEn, "发任务", "Dispatch task")) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(
                selected = targetIsGroup,
                onClick = { targetIsGroup = true },
                label = { Text(AppLang.bi(isEn, "派给群", "To group")) },
                leadingIcon = {
                    Icon(Icons.Default.Groups, contentDescription = null, modifier = Modifier.size(16.dp))
                },
            )
            FilterChip(
                selected = !targetIsGroup,
                onClick = { targetIsGroup = false },
                label = { Text(AppLang.bi(isEn, "派给成员", "To member")) },
                leadingIcon = {
                    Icon(Icons.Default.Person, contentDescription = null, modifier = Modifier.size(16.dp))
                },
            )
        }
        Spacer(Modifier.height(10.dp))
        if (targetIsGroup) {
            if (ui.groups.isEmpty()) {
                Text(
                    AppLang.bi(
                        isEn,
                        if (ui.phase == RemotePhase.CONNECTED) {
                            "Mac 上暂无群，可在下方新建"
                        } else {
                            "连接 Mac 后显示群列表"
                        },
                        "No groups yet",
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                ) {
                    ui.groups.forEach { group ->
                        FilterChip(
                            selected = selectedGroup == group.name,
                            onClick = { selectedGroup = group.name },
                            label = { Text("${group.name}（${group.memberCount}）") },
                        )
                    }
                }
            }
        } else {
            if (ui.members.isEmpty()) {
                Text(
                    AppLang.bi(isEn, "连接 Mac 后显示成员列表", "Members appear after connecting"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                ) {
                    ui.members.forEach { member ->
                        FilterChip(
                            selected = selectedMember == member.name,
                            onClick = { selectedMember = member.name },
                            label = { Text(member.name) },
                        )
                    }
                }
            }
        }
        Spacer(Modifier.height(10.dp))
        OutlinedTextField(
            value = text,
            onValueChange = { if (it.length <= 8_000) text = it },
            label = { Text(AppLang.bi(isEn, "任务内容", "Task")) },
            placeholder = {
                Text(
                    AppLang.bi(
                        isEn,
                        "例如：汇总今天的进展并发到群里",
                        "e.g. Summarize today's progress",
                    ),
                )
            },
            modifier = Modifier.fillMaxWidth().heightIn(min = 96.dp),
            minLines = 3,
            maxLines = 8,
            supportingText = {
                Text("${text.length} / 8000")
            },
        )
        RemoteAttachmentTray(
            state = attachmentState,
            isEn = isEn,
            enabled = !sending,
            onShowMessage = onShowMessage,
            onRemoveDraft = { draft ->
                scope.launch { controller.abortAttachmentUpload(draft.uploadId) }
            },
            transport = ui.transport,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            VoiceInputButton(
                isEn = isEn,
                showLabel = true,
                onText = { spoken ->
                    text = appendVoiceText(text, spoken).take(8_000)
                },
            )
        }
        Spacer(Modifier.height(8.dp))
        val targetReady = if (targetIsGroup) selectedGroup != null else selectedMember != null
        Button(
            onClick = {
                sending = true
                val drafts = attachmentState.drafts
                scope.launch {
                    try {
                        val result = controller.dispatch(
                            text = text,
                            group = if (targetIsGroup) selectedGroup else null,
                            member = if (targetIsGroup) null else selectedMember,
                            attachments = drafts,
                            clientRequestId = attachmentState.clientRequestId,
                            onProgress = { attachmentState.progress = it },
                        )
                        text = ""
                        attachmentState.clearAfterSuccess()
                        onShowMessage(result)
                    } catch (e: Exception) {
                        onShowMessage(
                            (e.message ?: AppLang.bi(isEn, "派活失败", "Dispatch failed")) +
                                if (drafts.isEmpty()) ""
                                else "（附件草稿已保留，点发送重试，不会重复派活）",
                        )
                    } finally {
                        attachmentState.progress = null
                        sending = false
                    }
                }
            },
            enabled = (text.isNotBlank() || !attachmentState.isEmpty) &&
                targetReady && !sending,
            modifier = Modifier.fillMaxWidth(),
        ) {
            if (sending) {
                CircularProgressIndicator(modifier = Modifier.size(16.dp))
            } else {
                Icon(Icons.AutoMirrored.Filled.Send, contentDescription = null, modifier = Modifier.size(16.dp))
            }
            Spacer(Modifier.width(8.dp))
            Text(
                when {
                    ui.phase == RemotePhase.CONNECTED ->
                        AppLang.bi(isEn, "发送任务", "Send task")
                    !attachmentState.isEmpty ->
                        AppLang.bi(isEn, "电脑离线，附件任务不能排队", "Offline: attachments cannot queue")
                    else -> AppLang.bi(isEn, "排队发送（电脑上线后自动发）", "Queue task")
                },
            )
        }
        Text(
            if (ui.transport == "lan") {
                AppLang.bi(
                    isEn,
                    "照片/附件经绑定设备加密通道分片传到 Mac 后随任务发出（局域网直连：" +
                        "最多 10 个，单文件与总大小不限制，大文件可能耗时）；" +
                        "不接受 Mac 本地文件路径。带附件任务离线不能排队，失败重试不会重复派活。",
                    "Photos/files upload to the Mac over the bound-device encrypted " +
                        "channel (LAN direct: max 10, no size limit; large files may " +
                        "take a while). Mac local paths are not accepted; " +
                        "attachment tasks cannot queue offline.",
                )
            } else {
                AppLang.bi(
                    isEn,
                    "照片/附件经绑定设备加密通道分片传到 Mac 后随任务发出（公网中继：" +
                        "最多 10 个，单文件 ≤50MB、总计 ≤100MB；局域网直连不限制大小）；" +
                        "不接受 Mac 本地文件路径。带附件任务离线不能排队，失败重试不会重复派活。",
                    "Photos/files upload to the Mac over the bound-device encrypted " +
                        "channel (relay: max 10, ≤50MB each, ≤100MB total; LAN direct " +
                        "has no size limit). Mac local paths are not accepted; " +
                        "attachment tasks cannot queue offline.",
                )
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 6.dp),
        )
    }
}

@Composable
private fun MembersGroupsCard(
    controller: RemoteController,
    isEn: Boolean,
    onShowMessage: (String) -> Unit,
) {
    val ui by controller.state.collectAsState()
    val scope = rememberCoroutineScope()
    var showCreateGroup by remember { mutableStateOf(false) }
    var newGroupName by remember { mutableStateOf("") }
    var newGroupMembers by remember { mutableStateOf<Set<String>>(emptySet()) }
    var creating by remember { mutableStateOf(false) }

    if (showCreateGroup) {
        AlertDialog(
            onDismissRequest = { showCreateGroup = false },
            title = { Text(AppLang.bi(isEn, "新建群", "Create group")) },
            text = {
                Column(modifier = Modifier.heightIn(max = 420.dp)) {
                    OutlinedTextField(
                        value = newGroupName,
                        onValueChange = { if (it.length <= 32) newGroupName = it },
                        label = { Text(AppLang.bi(isEn, "群名（≤32 字）", "Group name")) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        AppLang.bi(
                            isEn,
                            "选择群成员（至少 1 位，已选 ${newGroupMembers.size} 位）",
                            "Members (at least 1, ${newGroupMembers.size} selected)",
                        ),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    if (ui.members.isEmpty()) {
                        Text(
                            AppLang.bi(
                                isEn,
                                "Mac 尚未返回成员列表，连接后重试。",
                                "No members from the Mac yet — retry after connecting.",
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Column(
                        modifier = Modifier
                            .heightIn(max = 260.dp)
                            .verticalScroll(rememberScrollState()),
                    ) {
                        ui.members.forEach { member ->
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.fillMaxWidth()
                                    .clickable {
                                        newGroupMembers = if (member.name in newGroupMembers) {
                                            newGroupMembers - member.name
                                        } else {
                                            newGroupMembers + member.name
                                        }
                                    }
                                    .padding(vertical = 2.dp),
                            ) {
                                Checkbox(
                                    checked = member.name in newGroupMembers,
                                    onCheckedChange = { checked ->
                                        newGroupMembers = if (checked) {
                                            newGroupMembers + member.name
                                        } else {
                                            newGroupMembers - member.name
                                        }
                                    },
                                )
                                Text(member.name, style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        creating = true
                        scope.launch {
                            try {
                                val result = controller.createGroup(
                                    newGroupName, newGroupMembers.toList(),
                                )
                                showCreateGroup = false
                                newGroupName = ""
                                newGroupMembers = emptySet()
                                onShowMessage(result)
                            } catch (e: Exception) {
                                onShowMessage(e.message ?: "创建失败")
                            } finally {
                                creating = false
                            }
                        }
                    },
                    enabled = newGroupName.isNotBlank() &&
                        newGroupMembers.isNotEmpty() && !creating,
                ) { Text(AppLang.bi(isEn, "创建", "Create")) }
            },
            dismissButton = {
                TextButton(onClick = { showCreateGroup = false }) {
                    Text(AppLang.bi(isEn, "取消", "Cancel"))
                }
            },
        )
    }

    SectionCard(AppLang.bi(isEn, "成员与额度", "Members & quota")) {
        if (ui.members.isEmpty()) {
            Text(
                AppLang.bi(
                    isEn,
                    if (ui.phase == RemotePhase.CONNECTED) "Mac 未返回成员" else "连接 Mac 后显示成员与额度",
                    "Members appear after connecting",
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            ui.members.forEachIndexed { index, member ->
                if (index > 0) {
                    Spacer(Modifier.height(8.dp))
                    HorizontalDivider(thickness = 0.5.dp)
                    Spacer(Modifier.height(8.dp))
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    StatusDot(
                        when (member.authState) {
                            "authenticated", "ok" -> AtelierOnline
                            "logged_out", "needs_auth" -> AtelierDanger
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                    Spacer(Modifier.width(8.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            member.name,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        val detail = listOfNotNull(
                            member.kind.takeIf { it.isNotBlank() },
                            authStateLabel(member.authState, isEn),
                        ).joinToString(" · ")
                        if (detail.isNotBlank()) {
                            Text(
                                detail,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    val quota = member.quotaText?.takeIf { it.isNotBlank() }
                        ?: member.quotaRemainingPercent?.let {
                            AppLang.bi(isEn, "剩余 $it%", "$it% left")
                        }
                    if (quota != null) {
                        Text(
                            quota,
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.SemiBold,
                            color = when {
                                (member.quotaRemainingPercent ?: 100) <= 10 -> AtelierDanger
                                (member.quotaRemainingPercent ?: 100) <= 25 -> AtelierWarn
                                else -> MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                    }
                }
            }
        }
        Spacer(Modifier.height(14.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                AppLang.bi(isEn, "群列表", "Groups"),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f),
            )
            TextButton(
                onClick = { showCreateGroup = true },
                enabled = ui.phase == RemotePhase.CONNECTED,
            ) {
                Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text(AppLang.bi(isEn, "新建群", "New group"))
            }
        }
        if (ui.groups.isEmpty()) {
            Text(
                AppLang.bi(isEn, "暂无群", "No groups"),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            ui.groups.forEach { group ->
                Spacer(Modifier.height(6.dp))
                Text(
                    "${group.name}（${group.memberCount} 人）",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                if (group.members.isNotEmpty()) {
                    Text(
                        group.members.joinToString("、"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

private fun authStateLabel(authState: String, isEn: Boolean): String? = when (authState) {
    "authenticated", "ok" -> AppLang.bi(isEn, "已登录", "signed in")
    "logged_out" -> AppLang.bi(isEn, "已登出", "signed out")
    "needs_auth" -> AppLang.bi(isEn, "需重新登录", "needs sign-in")
    "" -> null
    else -> authState
}

@Composable
private fun DispatchHistoryCard(
    controller: RemoteController,
    dispatches: List<RemoteDispatchRecord>,
    isEn: Boolean,
    onShowMessage: (String) -> Unit,
) {
    val ui by controller.state.collectAsState()
    val scope = rememberCoroutineScope()
    var expandedId by remember { mutableStateOf<String?>(null) }
    var nudgeTarget by remember { mutableStateOf<RemoteDispatchRecord?>(null) }
    var nudgeText by remember { mutableStateOf("") }

    nudgeTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { nudgeTarget = null },
            title = { Text(AppLang.bi(isEn, "催促一下", "Nudge")) },
            text = {
                Column {
                    Text(
                        AppLang.bi(
                            isEn,
                            "向「${target.group.ifEmpty { target.member }}」发送催促，可附一句话。",
                            "Send a nudge, optionally with a note.",
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = nudgeText,
                        onValueChange = { nudgeText = it },
                        label = { Text(AppLang.bi(isEn, "附言（可选）", "Note (optional)")) },
                        modifier = Modifier.fillMaxWidth(),
                        maxLines = 3,
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val dispatchId = target.dispatchId
                        val note = nudgeText
                        nudgeTarget = null
                        nudgeText = ""
                        scope.launch {
                            try {
                                onShowMessage(controller.nudge(dispatchId, note))
                            } catch (e: Exception) {
                                onShowMessage(e.message ?: "催促失败")
                            }
                        }
                    },
                ) { Text(AppLang.bi(isEn, "发送催促", "Send nudge")) }
            },
            dismissButton = {
                TextButton(onClick = { nudgeTarget = null }) {
                    Text(AppLang.bi(isEn, "取消", "Cancel"))
                }
            },
        )
    }

    SectionCard(AppLang.bi(isEn, "派活记录", "Dispatch history")) {
        if (dispatches.isEmpty()) {
            Text(
                AppLang.bi(isEn, "暂无派活记录", "No dispatches yet"),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            return@SectionCard
        }
        dispatches.forEachIndexed { index, record ->
            if (index > 0) {
                Spacer(Modifier.height(10.dp))
                HorizontalDivider(thickness = 0.5.dp)
                Spacer(Modifier.height(10.dp))
            }
            val expanded = expandedId == record.dispatchId
            Column(
                modifier = Modifier.fillMaxWidth()
                    .clickable {
                        expandedId = if (expanded) null else record.dispatchId
                        if (!expanded) {
                            scope.launch {
                                runCatching {
                                    controller.refreshDispatch(record.dispatchId)
                                }
                            }
                        }
                    },
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    StatusChip(record.status, isEn)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        record.group.ifEmpty { record.member }
                            .ifEmpty { AppLang.bi(isEn, "未知目标", "Unknown target") },
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        formatTime(record.createdAtMs),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    record.text,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = if (expanded) Int.MAX_VALUE else 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (record.nudges > 0) {
                    Text(
                        AppLang.bi(isEn, "已催促 ${record.nudges} 次", "Nudged ${record.nudges}×"),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (record.status == "waiting_confirmation") {
                    Text(
                        AppLang.bi(
                            isEn,
                            "等待确认卡处理 — 请回 Mac 上批准，手机端不可批准",
                            "Waiting on a confirmation card — approve on the Mac",
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = AtelierWarn,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
            }
            if (expanded) {
                if (record.replies.isEmpty()) {
                    Text(
                        AppLang.bi(
                            isEn,
                            if (record.status == "queued") {
                                "排队中，电脑上线后自动发送"
                            } else {
                                "暂无回复，点「查状态」刷新"
                            },
                            "No replies yet",
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                } else {
                    record.replies.forEach { reply ->
                        Spacer(Modifier.height(8.dp))
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(modifier = Modifier.padding(10.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        reply.sender.ifBlank {
                                            AppLang.bi(isEn, "成员", "Member")
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = FontWeight.Bold,
                                        modifier = Modifier.weight(1f),
                                    )
                                    if (reply.status.isNotBlank()) {
                                        StatusChip(reply.status, isEn)
                                    }
                                }
                                if (reply.content.isNotBlank()) {
                                    Spacer(Modifier.height(4.dp))
                                    Text(
                                        reply.content,
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                }
                                reply.error?.takeIf { it.isNotBlank() }?.let { error ->
                                    Spacer(Modifier.height(4.dp))
                                    Text(
                                        error,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = AtelierDanger,
                                    )
                                }
                                if (reply.fileNames.isNotEmpty()) {
                                    Spacer(Modifier.height(4.dp))
                                    Text(
                                        AppLang.bi(isEn, "附件：", "Files: ") +
                                            reply.fileNames.joinToString("、") +
                                            AppLang.bi(
                                                isEn,
                                                "（回 Mac 查看）",
                                                " (view on Mac)",
                                            ),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = {
                            scope.launch {
                                runCatching {
                                    controller.refreshDispatch(record.dispatchId)
                                }.onFailure {
                                    onShowMessage(it.message ?: "刷新失败")
                                }
                            }
                        },
                        enabled = ui.phase == RemotePhase.CONNECTED &&
                            !record.dispatchId.startsWith("queued:"),
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(AppLang.bi(isEn, "查状态", "Status"))
                    }
                    OutlinedButton(
                        onClick = { nudgeTarget = record },
                        enabled = ui.phase == RemotePhase.CONNECTED &&
                            !record.dispatchId.startsWith("queued:") &&
                            record.status != "done" && record.status != "error",
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(AppLang.bi(isEn, "催促", "Nudge"))
                    }
                    IconButton(onClick = { controller.removeDispatchRecord(record.dispatchId) }) {
                        Icon(
                            Icons.Default.Delete,
                            contentDescription = AppLang.bi(isEn, "删除记录", "Delete record"),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun StatusChip(status: String, isEn: Boolean) {
    val (label, color) = when (status) {
        "running" -> AppLang.bi(isEn, "进行中", "Running") to
            MaterialTheme.colorScheme.primary
        "waiting_confirmation", "waiting_approval" ->
            AppLang.bi(isEn, "待确认", "Confirm") to AtelierWarn
        "done", "completed", "ok" -> AppLang.bi(isEn, "已完成", "Done") to AtelierOnline
        "error", "failed" -> AppLang.bi(isEn, "出错", "Error") to AtelierDanger
        "queued" -> AppLang.bi(isEn, "已排队", "Queued") to AtelierWarn
        "nudged" -> AppLang.bi(isEn, "已催促", "Nudged") to
            MaterialTheme.colorScheme.primary
        else -> status to MaterialTheme.colorScheme.onSurfaceVariant
    }
    Surface(
        color = color.copy(alpha = 0.14f),
        shape = RoundedCornerShape(50),
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            color = color,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
        )
    }
}

private fun formatTime(ms: Long): String {
    if (ms <= 0) return ""
    return SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(ms))
}

