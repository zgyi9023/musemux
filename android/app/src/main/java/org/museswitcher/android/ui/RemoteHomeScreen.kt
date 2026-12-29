package org.museswitcher.android.ui

import android.Manifest
import android.app.DownloadManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.BarChart
import androidx.compose.material.icons.filled.Chat
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.core.content.ContextCompat
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.museswitcher.android.R
import org.museswitcher.android.data.appendVoiceText
import org.museswitcher.android.data.RemotePairingRecord
import org.museswitcher.android.data.remote.GROUP_WORKFLOW_MODES
import org.museswitcher.android.data.remote.ScannedPairing
import org.museswitcher.android.data.remote.activeMentionQuery
import org.museswitcher.android.data.remote.applyMention
import org.museswitcher.android.data.remote.groupWorkflowDesc
import org.museswitcher.android.data.remote.groupWorkflowLabel
import org.museswitcher.android.data.remote.insertMentionAt
import org.museswitcher.android.data.remote.normalizeGroupWorkflow
import org.museswitcher.android.data.remote.RemoteAccount
import org.museswitcher.android.data.remote.RemoteController
import org.museswitcher.android.data.remote.RemoteGroupChat
import org.museswitcher.android.data.remote.RemotePairing
import org.museswitcher.android.data.remote.RemotePhase
import org.museswitcher.android.ui.theme.AtelierDanger
import org.museswitcher.android.ui.theme.AtelierOnline
import org.museswitcher.android.ui.theme.AtelierPrimaryLight
import org.museswitcher.android.ui.theme.AtelierWarn

/**
 * 1.12.0 remote-host home: the original Switcher shell (top bar, drawer
 * account cards, bottom account chips, welcome page) with every datum
 * coming from the paired Mac over the Cloudflare relay in real time.
 * Local container mode is a separate, clearly labelled entry; the two
 * never mix data. Approvals/keep-alive/pairing detail live in
 * [RemoteScreen], reached from the drawer / bell badge / more menu.
 */
@Composable
fun RemoteHomeScreen(
    imeVisible: Boolean = false,
    snackbarHostState: SnackbarHostState,
    controller: RemoteController,
    pairing: RemotePairingRecord?,
    isEn: Boolean,
    onOpenRemoteSettings: (focusApprovals: Boolean) -> Unit,
    onOpenApprovals: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenLocalMode: () -> Unit,
    onShowMessage: (String) -> Unit,
) {
    val ui by controller.state.collectAsState()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    var showGroups by rememberSaveable { mutableStateOf(false) }
    var showScanner by remember { mutableStateOf(false) }
    var showThreads by remember { mutableStateOf(false) }
    var confirmNewChat by remember { mutableStateOf(false) }
    var previewImage by remember { mutableStateOf<String?>(null) }
    var moreExpanded by remember { mutableStateOf(false) }

    val cameraLauncher = rememberLauncherForActivityResult(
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
            onOpenRemoteSettings(false)
        }
    }
    fun openScanner() {
        val granted = ContextCompat.checkSelfPermission(
            context, Manifest.permission.CAMERA,
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) showScanner = true
        else cameraLauncher.launch(Manifest.permission.CAMERA)
    }

    LaunchedEffect(Unit) { controller.ensureConnected() }
    // First snapshot after (re)connect: open the selected/first account
    // chat automatically, like the original shell opened the active
    // container. Group view keeps priority when already open.
    LaunchedEffect(ui.phase, ui.accounts.size, ui.selectedAccountId) {
        if ((pairing != null || ui.hasLanPairing) &&
            ui.phase == RemotePhase.CONNECTED &&
            !showGroups && ui.selectedGroupId == null &&
            ui.accounts.isNotEmpty() && ui.chat == null
        ) {
            val target = ui.selectedAccountId ?: ui.accounts.first().id
            controller.openAccount(target)
        }
    }

    BackHandler(enabled = ui.selectedGroupId != null || showGroups) {
        if (ui.selectedGroupId != null) {
            controller.closeGroup()
        } else {
            showGroups = false
        }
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
                                "LAN pairing code recognized, connecting to ${result.payload.hostUrl} …",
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

    previewImage?.let { src ->
        ImagePreviewDialog(
            src = src,
            isEn = isEn,
            onDismiss = { previewImage = null },
            onShowMessage = onShowMessage,
        )
    }

    if (confirmNewChat) {
        AlertDialog(
            onDismissRequest = { confirmNewChat = false },
            title = { Text(AppLang.bi(isEn, "新建对话？", "New chat?")) },
            text = {
                Text(
                    AppLang.bi(
                        isEn,
                        "将在 Mac 上为当前账号新建对话，当前对话仍保留在会话列表里。",
                        "Starts a new chat for this account on the Mac; the current one stays in the thread list.",
                    ),
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmNewChat = false
                    scope.launch {
                        runCatching { controller.newChat() }
                            .onSuccess { onShowMessage(it) }
                            .onFailure { onShowMessage(it.message ?: "新建失败") }
                    }
                }) { Text(AppLang.bi(isEn, "新建", "New")) }
            },
            dismissButton = {
                TextButton(onClick = { confirmNewChat = false }) {
                    Text(AppLang.bi(isEn, "取消", "Cancel"))
                }
            },
        )
    }

    if (showThreads) {
        AlertDialog(
            onDismissRequest = { showThreads = false },
            title = { Text(AppLang.bi(isEn, "会话列表", "Threads")) },
            text = {
                Column(modifier = Modifier.heightIn(max = 420.dp)) {
                    if (ui.threadsLoading) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator(modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(AppLang.bi(isEn, "正在从 Mac 读取…", "Loading from Mac…"))
                        }
                    } else if (ui.threads.isEmpty()) {
                        Text(
                            AppLang.bi(
                                isEn,
                                "暂无会话（Mac 页面可能还没加载完，稍后重试）",
                                "No threads yet (the Mac page may still be loading)",
                            ),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            items(ui.threads) { thread ->
                                Surface(
                                    color = if (thread.active) {
                                        MaterialTheme.colorScheme.primaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.surfaceVariant
                                    },
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable {
                                            showThreads = false
                                            scope.launch {
                                                runCatching {
                                                    controller.selectThread(thread)
                                                }.onSuccess { onShowMessage(it) }
                                                    .onFailure {
                                                        onShowMessage(
                                                            it.message ?: "切换失败",
                                                        )
                                                    }
                                            }
                                        },
                                ) {
                                    Column(modifier = Modifier.padding(10.dp)) {
                                        Text(
                                            thread.title,
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = if (thread.active) {
                                                FontWeight.Bold
                                            } else {
                                                FontWeight.Medium
                                            },
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        val sub = listOfNotNull(
                                            if (thread.isSideChat) {
                                                AppLang.bi(isEn, "旁聊", "Side chat")
                                            } else {
                                                null
                                            },
                                            thread.preview.takeIf { it.isNotBlank() },
                                        ).joinToString(" · ")
                                        if (sub.isNotEmpty()) {
                                            Text(
                                                sub,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme
                                                    .onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showThreads = false }) {
                    Text(AppLang.bi(isEn, "关闭", "Close"))
                }
            },
        )
    }

    // Paired via bound relay OR LAN direct; LAN scanning must not hide
    // the shell just because no relay binding exists (and vice versa).
    val paired = pairing != null || ui.hasLanPairing ||
        (ui.transport == "lan" && ui.phase != RemotePhase.ERROR)
    val activeAccount = ui.accounts.firstOrNull { it.id == ui.selectedAccountId }
    val hostName = ui.hostInfo?.hostName?.takeIf { it.isNotBlank() }
        ?: pairing?.hostName?.takeIf { it.isNotBlank() }
    val connected = ui.phase == RemotePhase.CONNECTED

    ModalNavigationDrawer(
        drawerState = drawerState,
        gesturesEnabled = drawerState.isOpen,
        drawerContent = {
            ModalDrawerSheet(
                drawerContainerColor = MaterialTheme.colorScheme.background,
                modifier = Modifier.width(304.dp),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .statusBarsPadding()
                        .navigationBarsPadding()
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "MuseMux",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                            )
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Box(
                                    modifier = Modifier
                                        .size(7.dp)
                                        .clip(CircleShape)
                                        .background(
                                            when {
                                                !paired -> Color(0xFF94A3B8)
                                                connected -> AtelierOnline
                                                ui.phase == RemotePhase.HOST_OFFLINE ->
                                                    AtelierDanger
                                                else -> AtelierWarn
                                            },
                                        ),
                                )
                                Spacer(Modifier.width(5.dp))
                                Text(
                                    text = when {
                                        !paired -> AppLang.bi(
                                            isEn,
                                            "未绑定 Mac · 远程主机模式",
                                            "No Mac paired · Remote host",
                                        )
                                        connected -> AppLang.bi(
                                            isEn,
                                            "远程主机${hostName?.let { " · $it" } ?: ""} · " +
                                                (if (ui.transport == "lan") {
                                                    "局域网直连"
                                                } else {
                                                    "加密中继"
                                                }) +
                                                "在线 · ${ui.accounts.size} 个账号",
                                            "Remote host${hostName?.let { " · $it" } ?: ""} · Online · ${ui.accounts.size} accounts",
                                        )
                                        ui.phase == RemotePhase.HOST_OFFLINE ->
                                            AppLang.bi(
                                                isEn,
                                                "远程主机${hostName?.let { " · $it" } ?: ""} · 离线",
                                                "Remote host${hostName?.let { " · $it" } ?: ""} · Offline",
                                            )
                                        ui.phase == RemotePhase.RECONNECTING ->
                                            AppLang.bi(
                                                isEn,
                                                "远程主机 · 已断开，自动重连第 " +
                                                    "${ui.reconnectAttempt} 次" +
                                                    (ui.statusMessage?.let { "（$it）" }
                                                        ?: ""),
                                                "Remote host · reconnecting " +
                                                    "(attempt ${ui.reconnectAttempt})",
                                            )
                                        else -> AppLang.bi(
                                            isEn,
                                            "远程主机 · 连接中…",
                                            "Remote host · Connecting…",
                                        )
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        IconButton(onClick = {
                            scope.launch { drawerState.close() }
                            onOpenSettings()
                        }) {
                            Icon(
                                Icons.Default.Settings,
                                contentDescription = AppLang.bi(isEn, "设置", "Settings"),
                            )
                        }
                    }

                    Spacer(Modifier.height(10.dp))

                    if (!paired) {
                        Button(
                            onClick = {
                                scope.launch { drawerState.close() }
                                openScanner()
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(
                                Icons.Default.QrCodeScanner,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(AppLang.bi(isEn, "扫码绑定 Mac", "Scan to pair Mac"))
                        }
                        Spacer(Modifier.height(8.dp))
                        OutlinedButton(
                            onClick = {
                                scope.launch { drawerState.close() }
                                onOpenRemoteSettings(false)
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                AppLang.bi(
                                    isEn,
                                    "粘贴配对串 / 手输短码",
                                    "Paste pairing string / enter code",
                                ),
                            )
                        }
                    } else {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Button(
                                onClick = {
                                    showGroups = true
                                    scope.launch { drawerState.close() }
                                },
                                modifier = Modifier.weight(1f),
                            ) {
                                Icon(
                                    Icons.Default.Groups,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                )
                                Spacer(Modifier.width(4.dp))
                                Text(
                                    AppLang.bi(
                                        isEn,
                                        "群聊/单聊 (${ui.groupChats.size + ui.directChats.size})",
                                        "Groups/Directs (${ui.groupChats.size + ui.directChats.size})",
                                    ),
                                )
                            }
                            OutlinedButton(
                                onClick = {
                                    scope.launch {
                                        runCatching { controller.refreshQuota() }
                                            .onSuccess { onShowMessage(it) }
                                            .onFailure {
                                                onShowMessage(it.message ?: "刷新失败")
                                            }
                                    }
                                },
                                enabled = connected,
                            ) {
                                Icon(
                                    Icons.Default.BarChart,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                )
                                Spacer(Modifier.width(4.dp))
                                Text(AppLang.bi(isEn, "额度", "Quota"))
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                        OutlinedButton(
                            onClick = {
                                scope.launch { drawerState.close() }
                                onOpenApprovals()
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(
                                Icons.Default.VerifiedUser,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                                tint = if (ui.confirmations.isNotEmpty()) {
                                    AtelierDanger
                                } else {
                                    MaterialTheme.colorScheme.primary
                                },
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                if (ui.confirmations.isNotEmpty()) {
                                    AppLang.bi(
                                        isEn,
                                        "审批 · 待批 ${ui.confirmations.size}",
                                        "Approvals · ${ui.confirmations.size} pending",
                                    )
                                } else {
                                    AppLang.bi(isEn, "审批", "Approvals")
                                },
                            )
                            if (ui.confirmations.isNotEmpty()) {
                                Spacer(Modifier.width(6.dp))
                                Box(
                                    modifier = Modifier
                                        .clip(CircleShape)
                                        .background(AtelierDanger)
                                        .padding(horizontal = 7.dp, vertical = 1.dp),
                                ) {
                                    Text(
                                        text = ui.confirmations.size.toString(),
                                        color = Color.White,
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.Bold,
                                    )
                                }
                            }
                        }
                        Spacer(Modifier.height(12.dp))
                        HorizontalDivider()
                        Spacer(Modifier.height(8.dp))

                        if (ui.accounts.isEmpty()) {
                            Text(
                                text = if (connected) {
                                    AppLang.bi(
                                        isEn,
                                        "Mac 上暂无账号，或账号列表还没同步过来。",
                                        "No accounts on the Mac yet, or the list has not synced.",
                                    )
                                } else {
                                    AppLang.bi(
                                        isEn,
                                        "尚未连上 Mac，账号列表将在连接后实时同步（无需在手机上逐个登录）。",
                                        "Not connected yet — accounts sync live once connected (no per-account phone login).",
                                    )
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(vertical = 8.dp),
                            )
                            Spacer(Modifier.weight(1f))
                        } else {
                            LazyColumn(
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier.weight(1f),
                            ) {
                                items(ui.accounts, key = { it.id }) { acc ->
                                    RemoteDrawerAccountCard(
                                        account = acc,
                                        isActive = acc.id == ui.selectedAccountId &&
                                            ui.selectedGroupId == null && !showGroups,
                                        isEn = isEn,
                                        onSelect = {
                                            showGroups = false
                                            controller.openAccount(acc.id)
                                            scope.launch { drawerState.close() }
                                        },
                                    )
                                }
                            }
                        }
                    }

                    Spacer(Modifier.height(10.dp))
                    HorizontalDivider()
                    Spacer(Modifier.height(8.dp))
                    if (paired) {
                        OutlinedButton(
                            onClick = {
                                scope.launch { drawerState.close() }
                                onOpenRemoteSettings(false)
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(
                                Icons.Default.Computer,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                AppLang.bi(
                                    isEn,
                                    "远程设置 · 派活记录",
                                    "Remote settings · Dispatch history",
                                ),
                            )
                        }
                        Spacer(Modifier.height(8.dp))
                    }
                    OutlinedButton(
                        onClick = {
                            scope.launch { drawerState.close() }
                            onOpenLocalMode()
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(
                            Icons.Default.PhoneAndroid,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            AppLang.bi(
                                isEn,
                                "本机登录模式（与远程数据分开）",
                                "Local login mode (separate data)",
                            ),
                        )
                    }
                }
            }
        },
    ) {
        Scaffold(
            snackbarHost = { SnackbarHost(snackbarHostState) },
            containerColor = MaterialTheme.colorScheme.background,
            topBar = {
                Surface(
                    color = MaterialTheme.colorScheme.background,
                    tonalElevation = 1.dp,
                ) {
                    Column(modifier = Modifier.statusBarsPadding()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(54.dp)
                                .padding(horizontal = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            IconButton(
                                onClick = { scope.launch { drawerState.open() } },
                                modifier = Modifier.size(36.dp),
                            ) {
                                Icon(
                                    Icons.Default.Menu,
                                    contentDescription = AppLang.bi(
                                        isEn, "账号列表", "Accounts",
                                    ),
                                )
                            }
                            Box(
                                modifier = Modifier
                                    .size(30.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(MaterialTheme.colorScheme.surface)
                                    .border(
                                        0.5.dp,
                                        MaterialTheme.colorScheme.outline,
                                        RoundedCornerShape(8.dp),
                                    )
                                    .clickable { scope.launch { drawerState.open() } },
                                contentAlignment = Alignment.Center,
                            ) {
                                Image(
                                    painter = painterResource(
                                        id = R.mipmap.ic_launcher_foreground,
                                    ),
                                    contentDescription = "MuseMux",
                                    modifier = Modifier.fillMaxSize(),
                                )
                            }
                            Spacer(Modifier.width(7.dp))
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .clickable { scope.launch { drawerState.open() } },
                            ) {
                                Text(
                                    text = "MuseMux",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                val chipText = when {
                                    ui.selectedGroupId != null ->
                                        ui.groupDetail?.name
                                    showGroups -> AppLang.bi(isEn, "群聊", "Groups")
                                    else -> activeAccount?.alias
                                }
                                if (chipText != null) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                                    ) {
                                        Row(
                                            modifier = Modifier
                                                .widthIn(max = 150.dp)
                                                .clip(RoundedCornerShape(99.dp))
                                                .background(
                                                    MaterialTheme.colorScheme
                                                        .primaryContainer,
                                                )
                                                .padding(horizontal = 6.dp, vertical = 1.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Box(
                                                modifier = Modifier
                                                    .size(5.5.dp)
                                                    .clip(CircleShape)
                                                    .background(
                                                        if (connected) {
                                                            AtelierOnline
                                                        } else {
                                                            AtelierDanger
                                                        },
                                                    ),
                                            )
                                            Spacer(Modifier.width(4.dp))
                                            Text(
                                                text = chipText,
                                                style = MaterialTheme.typography.labelSmall,
                                                fontWeight = FontWeight.SemiBold,
                                                color = MaterialTheme.colorScheme
                                                    .onPrimaryContainer,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                        val sub = when {
                                            !paired -> ""
                                            connected -> {
                                                val via = if (ui.transport == "lan") {
                                                    AppLang.bi(isEn, "局域网直连", "LAN direct")
                                                } else {
                                                    AppLang.bi(isEn, "加密中继", "Relay")
                                                }
                                                hostName?.let {
                                                    AppLang.bi(
                                                        isEn, "$it 在线 · $via",
                                                        "$it online · $via",
                                                    )
                                                } ?: AppLang.bi(
                                                    isEn, "主机在线 · $via",
                                                    "Host online · $via",
                                                )
                                            }
                                            ui.phase == RemotePhase.HOST_OFFLINE ->
                                                AppLang.bi(isEn, "主机离线", "Host offline")
                                            else -> AppLang.bi(
                                                isEn, "连接中…", "Connecting…",
                                            )
                                        }
                                        if (sub.isNotEmpty()) {
                                            Text(
                                                text = sub,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme
                                                    .onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                }
                            }

                            if (ui.confirmations.isNotEmpty()) {
                                Box {
                                    IconButton(
                                        onClick = { onOpenApprovals() },
                                        modifier = Modifier.size(34.dp),
                                    ) {
                                        Icon(
                                            Icons.Default.Notifications,
                                            contentDescription = AppLang.bi(
                                                isEn, "待审批", "Approvals",
                                            ),
                                            tint = AtelierDanger,
                                            modifier = Modifier.size(20.dp),
                                        )
                                    }
                                    Box(
                                        modifier = Modifier
                                            .align(Alignment.TopEnd)
                                            .size(16.dp)
                                            .clip(CircleShape)
                                            .background(AtelierDanger),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text(
                                            text = ui.confirmations.size.toString(),
                                            color = Color.White,
                                            style = MaterialTheme.typography.labelSmall,
                                            fontWeight = FontWeight.Bold,
                                        )
                                    }
                                }
                            }
                            if (paired) {
                                IconButton(
                                    onClick = {
                                        showGroups = true
                                        if (ui.selectedGroupId != null) {
                                            controller.closeGroup()
                                        }
                                    },
                                    modifier = Modifier.size(34.dp),
                                ) {
                                    Icon(
                                        Icons.Default.Groups,
                                        contentDescription = AppLang.bi(
                                            isEn, "群聊", "Groups",
                                        ),
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(20.dp),
                                    )
                                }
                            }
                            Box {
                                IconButton(
                                    onClick = { moreExpanded = true },
                                    modifier = Modifier.size(34.dp),
                                ) {
                                    Icon(
                                        Icons.Default.MoreVert,
                                        contentDescription = AppLang.bi(
                                            isEn, "更多", "More",
                                        ),
                                        modifier = Modifier.size(20.dp),
                                    )
                                }
                                DropdownMenu(
                                    expanded = moreExpanded,
                                    onDismissRequest = { moreExpanded = false },
                                ) {
                                    if (paired && activeAccount != null &&
                                        ui.selectedGroupId == null
                                    ) {
                                        DropdownMenuItem(
                                            leadingIcon = {
                                                Icon(
                                                    Icons.Default.Add,
                                                    contentDescription = null,
                                                    modifier = Modifier.size(18.dp),
                                                )
                                            },
                                            text = {
                                                Text(
                                                    AppLang.bi(
                                                        isEn, "新建对话", "New chat",
                                                    ),
                                                )
                                            },
                                            onClick = {
                                                moreExpanded = false
                                                confirmNewChat = true
                                            },
                                        )
                                        DropdownMenuItem(
                                            leadingIcon = {
                                                Icon(
                                                    Icons.Default.Chat,
                                                    contentDescription = null,
                                                    modifier = Modifier.size(18.dp),
                                                )
                                            },
                                            text = {
                                                Text(
                                                    AppLang.bi(
                                                        isEn, "会话列表", "Threads",
                                                    ),
                                                )
                                            },
                                            onClick = {
                                                moreExpanded = false
                                                showThreads = true
                                                scope.launch { controller.loadThreads() }
                                            },
                                        )
                                    }
                                    if (paired) {
                                        DropdownMenuItem(
                                            leadingIcon = {
                                                Icon(
                                                    Icons.Default.Refresh,
                                                    contentDescription = null,
                                                    modifier = Modifier.size(18.dp),
                                                )
                                            },
                                            text = {
                                                Text(
                                                    AppLang.bi(
                                                        isEn,
                                                        "刷新账号与额度",
                                                        "Refresh accounts & quota",
                                                    ),
                                                )
                                            },
                                            onClick = {
                                                moreExpanded = false
                                                scope.launch {
                                                    runCatching {
                                                        controller.refreshAll()
                                                        controller.refreshQuota()
                                                    }.onSuccess { onShowMessage(it) }
                                                        .onFailure {
                                                            onShowMessage(
                                                                it.message ?: "刷新失败",
                                                            )
                                                        }
                                                }
                                            },
                                        )
                                        DropdownMenuItem(
                                            leadingIcon = {
                                                Icon(
                                                    Icons.Default.VerifiedUser,
                                                    contentDescription = null,
                                                    modifier = Modifier.size(18.dp),
                                                )
                                            },
                                            text = {
                                                Text(
                                                    AppLang.bi(
                                                        isEn,
                                                        if (ui.confirmations.isNotEmpty()) {
                                                            "审批（待批 ${ui.confirmations.size}）"
                                                        } else {
                                                            "审批"
                                                        },
                                                        "Approvals",
                                                    ),
                                                )
                                            },
                                            onClick = {
                                                moreExpanded = false
                                                onOpenApprovals()
                                            },
                                        )
                                        DropdownMenuItem(
                                            leadingIcon = {
                                                Icon(
                                                    Icons.Default.Computer,
                                                    contentDescription = null,
                                                    modifier = Modifier.size(18.dp),
                                                )
                                            },
                                            text = {
                                                Text(
                                                    AppLang.bi(
                                                        isEn,
                                                        "远程设置 · 派活记录",
                                                        "Remote settings · History",
                                                    ),
                                                )
                                            },
                                            onClick = {
                                                moreExpanded = false
                                                onOpenRemoteSettings(false)
                                            },
                                        )
                                    }
                                    DropdownMenuItem(
                                        leadingIcon = {
                                            Icon(
                                                Icons.Default.PhoneAndroid,
                                                contentDescription = null,
                                                modifier = Modifier.size(18.dp),
                                            )
                                        },
                                        text = {
                                            Text(
                                                AppLang.bi(
                                                    isEn,
                                                    "本机登录模式",
                                                    "Local login mode",
                                                ),
                                            )
                                        },
                                        onClick = {
                                            moreExpanded = false
                                            onOpenLocalMode()
                                        },
                                    )
                                    DropdownMenuItem(
                                        leadingIcon = {
                                            Icon(
                                                Icons.Default.Settings,
                                                contentDescription = null,
                                                modifier = Modifier.size(18.dp),
                                            )
                                        },
                                        text = {
                                            Text(
                                                AppLang.bi(
                                                    isEn,
                                                    "设置",
                                                    "Settings",
                                                ),
                                            )
                                        },
                                        onClick = {
                                            moreExpanded = false
                                            onOpenSettings()
                                        },
                                    )
                                }
                            }
                        }
                        HorizontalDivider(thickness = 0.5.dp)
                        if (paired && !connected) {
                            Surface(
                                color = AtelierWarn.copy(alpha = 0.14f),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(
                                    modifier = Modifier.padding(
                                        horizontal = 12.dp, vertical = 6.dp,
                                    ),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = when (ui.phase) {
                                            RemotePhase.HOST_OFFLINE -> AppLang.bi(
                                                isEn,
                                                "电脑离线（睡眠/关机/未开中继）。下面是最后同步的数据，恢复后自动重连补拉；群派活可排队，单聊发送需等上线。",
                                                "Mac offline. Showing last synced data; will reconnect and catch up. Group dispatch can queue; direct chat needs the host online.",
                                            )
                                            RemotePhase.ERROR -> ui.errorMessage
                                                ?: AppLang.bi(
                                                    isEn, "连接出错", "Connection error",
                                                )
                                            RemotePhase.RECONNECTING -> AppLang.bi(
                                                isEn,
                                                "连接中断，重连中…",
                                                "Connection lost, reconnecting…",
                                            )
                                            else -> ui.statusMessage ?: AppLang.bi(
                                                isEn,
                                                if (ui.transport == "lan") {
                                                    "正在局域网直连 Mac…"
                                                } else {
                                                    "正在连接 Mac（中继实时通信）…"
                                                },
                                                "Connecting to Mac…",
                                            )
                                        },
                                        style = MaterialTheme.typography.labelSmall,
                                        color = AtelierWarn,
                                        modifier = Modifier.weight(1f),
                                    )
                                    TextButton(onClick = {
                                        controller.retry()
                                        controller.ensureConnected()
                                    }) {
                                        Text(AppLang.bi(isEn, "重连", "Retry"))
                                    }
                                }
                            }
                        }
                    }
                }
            },
            bottomBar = {
                if (paired) {
                    Column(modifier = Modifier.navigationBarsPadding()) {
                        when {
                            ui.selectedGroupId != null &&
                                ui.groupDetail?.containerKind != "direct" ->
                                GroupComposer(
                                controller = controller,
                                connected = connected,
                                isEn = isEn,
                                onShowMessage = onShowMessage,
                            )
                            !showGroups && activeAccount != null -> ChatComposer(
                                controller = controller,
                                account = activeAccount,
                                connected = connected,
                                isEn = isEn,
                                onShowMessage = onShowMessage,
                            )
                        }
                        if (!showGroups && ui.selectedGroupId == null &&
                            ui.accounts.size >= 2
                        ) {
                            Surface(
                                color = MaterialTheme.colorScheme.background,
                                tonalElevation = 2.dp,
                            ) {
                                Column {
                                    HorizontalDivider(thickness = 0.5.dp)
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .horizontalScroll(rememberScrollState())
                                            .padding(horizontal = 10.dp, vertical = 7.dp),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        ui.accounts.forEach { acc ->
                                            val selected =
                                                acc.id == ui.selectedAccountId
                                            Row(
                                                modifier = Modifier
                                                    .clip(RoundedCornerShape(99.dp))
                                                    .background(
                                                        if (selected) {
                                                            MaterialTheme.colorScheme
                                                                .primaryContainer
                                                        } else {
                                                            MaterialTheme.colorScheme
                                                                .surface
                                                        },
                                                    )
                                                    .border(
                                                        1.dp,
                                                        if (selected) {
                                                            MaterialTheme.colorScheme
                                                                .primary
                                                        } else {
                                                            MaterialTheme.colorScheme
                                                                .outline
                                                        },
                                                        RoundedCornerShape(99.dp),
                                                    )
                                                    .clickable {
                                                        controller.openAccount(acc.id)
                                                    }
                                                    .padding(
                                                        horizontal = 10.dp,
                                                        vertical = 6.dp,
                                                    ),
                                                verticalAlignment =
                                                    Alignment.CenterVertically,
                                            ) {
                                                Box(
                                                    modifier = Modifier
                                                        .size(7.dp)
                                                        .clip(CircleShape)
                                                        .background(
                                                            remoteStatusColor(acc),
                                                        ),
                                                )
                                                Spacer(Modifier.width(6.dp))
                                                Text(
                                                    text = acc.alias,
                                                    style = MaterialTheme.typography
                                                        .labelMedium,
                                                    fontWeight = if (selected) {
                                                        FontWeight.Bold
                                                    } else {
                                                        FontWeight.Medium
                                                    },
                                                    maxLines = 1,
                                                )
                                                acc.quotaRemainingPercent?.let { rem ->
                                                    Spacer(Modifier.width(5.dp))
                                                    Text(
                                                        text = "$rem%",
                                                        style = MaterialTheme.typography
                                                            .labelSmall,
                                                        fontWeight = FontWeight.SemiBold,
                                                        color = when {
                                                            rem <= 15 -> AtelierDanger
                                                            rem >= 60 -> AtelierOnline
                                                            else -> MaterialTheme
                                                                .colorScheme
                                                                .onSurfaceVariant
                                                        },
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            },
        ) { innerPadding ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
            ) {
                when {
                    !paired -> WelcomeRemoteView(
                        phase = ui.phase,
                        sas = ui.sas,
                        statusMessage = ui.statusMessage,
                        errorMessage = ui.errorMessage,
                        isEn = isEn,
                        onScan = { openScanner() },
                        onManual = { onOpenRemoteSettings(false) },
                        onLocalMode = onOpenLocalMode,
                        onCancelPairing = { controller.cancelPairing() },
                        onRetry = { controller.retry() },
                    )
                    ui.selectedGroupId != null -> GroupDetailView(
                        imeVisible = imeVisible,
                        controller = controller,
                        isEn = isEn,
                        onBackToList = {
                            controller.closeGroup()
                            showGroups = true
                        },
                        onOpenApprovals = onOpenApprovals,
                        onPreviewImage = { previewImage = it },
                        onShowMessage = onShowMessage,
                    )
                    showGroups -> GroupListView(
                        groups = ui.groupChats,
                        directs = ui.directChats,
                        onOpenDirect = { controller.openDirect(it) },
                        accounts = ui.accounts,
                        connected = connected,
                        isEn = isEn,
                        onOpenGroup = { controller.openGroup(it) },
                        onCreateGroup = { name, members ->
                            scope.launch {
                                runCatching {
                                    controller.createGroup(name, members)
                                }.onSuccess { onShowMessage(it) }
                                    .onFailure {
                                        onShowMessage(it.message ?: "建群失败")
                                    }
                            }
                        },
                    )
                    activeAccount == null -> EmptyRemoteAccountsView(
                        connected = connected,
                        isEn = isEn,
                        onRefresh = {
                            scope.launch {
                                runCatching { controller.refreshAll() }
                                    .onFailure {
                                        onShowMessage(it.message ?: "刷新失败")
                                    }
                            }
                        },
                    )
                    else -> ChatView(
                        imeVisible = imeVisible,
                        controller = controller,
                        account = activeAccount,
                        isEn = isEn,
                        onOpenApprovals = onOpenApprovals,
                        onPreviewImage = { previewImage = it },
                    )
                }
            }
        }
    }
}

@Composable
private fun WelcomeRemoteView(
    phase: RemotePhase,
    sas: String?,
    statusMessage: String?,
    errorMessage: String?,
    isEn: Boolean,
    onScan: () -> Unit,
    onManual: () -> Unit,
    onLocalMode: () -> Unit,
    onCancelPairing: () -> Unit,
    onRetry: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(28.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = "MuseMux for Android",
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = AppLang.bi(
                isEn,
                "绑定你的 Mac 后，手机就是原版 Switcher 的样子：账号、额度、单聊、群聊全部与电脑实时同步，" +
                    "不用在手机上逐个登录。两种连接：公网加密中继（外出可用，确认卡可在手机审批、需 Mac 开启、绝不自动批准）" +
                    "或局域网直连（同一 Wi-Fi / Tailscale 扫码即连，已绑定设备同样可审批，详情与决定端到端加密）。",
                "Pair your Mac and this phone becomes the original Switcher: accounts, quota, chats and groups sync live — no per-account phone login. Two transports: encrypted relay (works anywhere; approvals here need Mac opt-in, never automatic) or LAN direct (same Wi-Fi / Tailscale QR; bound devices can approve there too, E2E-encrypted).",
            ),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = AppLang.bi(
                isEn,
                "在 Mac 的 MuseMux「手机互联」里：公网中继点「添加设备」扫码绑定；" +
                    "或切到「局域网 / Tailscale 直连」页扫那里的二维码直连。也可以粘贴配对串/局域网链接或手输短码。",
                "On the Mac (MuseMux → Mobile relay): scan the Add Device QR for the encrypted relay, or the LAN/Tailscale direct QR to connect locally. Paste a pairing string / LAN link or enter the short code instead.",
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(20.dp))

        when (phase) {
            RemotePhase.PAIRING_CONNECTING,
            RemotePhase.PAIRING_WAITING_HOST,
            RemotePhase.PAIRING_AWAITING_CONFIRM,
            -> {
                Surface(
                    color = MaterialTheme.colorScheme.primaryContainer,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(22.dp))
                        Spacer(Modifier.height(10.dp))
                        Text(
                            statusMessage ?: AppLang.bi(
                                isEn, "配对中…", "Pairing…",
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        if (!sas.isNullOrBlank()) {
                            Spacer(Modifier.height(8.dp))
                            Text(
                                sas,
                                style = MaterialTheme.typography.headlineMedium,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            Text(
                                AppLang.bi(
                                    isEn,
                                    "核对与 Mac 上显示的校验码一致后，在 Mac 点「确认绑定」",
                                    "Check this matches the Mac, then confirm binding on the Mac",
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Spacer(Modifier.height(10.dp))
                        TextButton(onClick = onCancelPairing) {
                            Text(AppLang.bi(isEn, "取消配对", "Cancel pairing"))
                        }
                    }
                }
            }
            RemotePhase.ERROR -> {
                Surface(
                    color = AtelierDanger.copy(alpha = 0.12f),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(
                            errorMessage ?: AppLang.bi(
                                isEn, "配对/连接出错", "Pairing/connection error",
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                            color = AtelierDanger,
                        )
                        Spacer(Modifier.height(8.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = onRetry) {
                                Text(AppLang.bi(isEn, "重试", "Retry"))
                            }
                            OutlinedButton(onClick = onScan) {
                                Text(AppLang.bi(isEn, "重新扫码", "Scan again"))
                            }
                        }
                    }
                }
            }
            else -> {
                Button(onClick = onScan, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.Default.QrCodeScanner, contentDescription = null)
                    Spacer(Modifier.width(6.dp))
                    Text(AppLang.bi(isEn, "扫码绑定 Mac", "Scan to pair Mac"))
                }
                Spacer(Modifier.height(10.dp))
                OutlinedButton(onClick = onManual, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.Default.Computer, contentDescription = null)
                    Spacer(Modifier.width(6.dp))
                    Text(
                        AppLang.bi(
                            isEn,
                            "粘贴配对串 / 手输短码",
                            "Paste pairing string / enter code",
                        ),
                    )
                }
            }
        }
        Spacer(Modifier.height(14.dp))
        TextButton(onClick = onLocalMode) {
            Icon(
                Icons.Default.PhoneAndroid,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
            )
            Spacer(Modifier.width(6.dp))
            Text(
                AppLang.bi(
                    isEn,
                    "改用本机登录模式（账号只存手机，与远程数据分开）",
                    "Use local login mode instead (separate data)",
                ),
            )
        }
    }
}

@Composable
private fun EmptyRemoteAccountsView(
    connected: Boolean,
    isEn: Boolean,
    onRefresh: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(28.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (!connected) {
            CircularProgressIndicator()
            Spacer(Modifier.height(14.dp))
        }
        Text(
            text = if (connected) {
                AppLang.bi(isEn, "Mac 上暂无账号", "No accounts on the Mac")
            } else {
                AppLang.bi(isEn, "正在连接 Mac…", "Connecting to Mac…")
            },
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = AppLang.bi(
                isEn,
                "账号与额度由 Mac 实时同步过来，手机上不用逐个登录。连接恢复后会自动补拉。",
                "Accounts and quota sync live from the Mac — no per-account login on the phone. Data catches up automatically after reconnect.",
            ),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(16.dp))
        OutlinedButton(onClick = onRefresh) {
            Icon(Icons.Default.Refresh, contentDescription = null)
            Spacer(Modifier.width(6.dp))
            Text(AppLang.bi(isEn, "刷新", "Refresh"))
        }
    }
}

@Composable
private fun RemoteDrawerAccountCard(
    account: RemoteAccount,
    isActive: Boolean,
    isEn: Boolean,
    onSelect: () -> Unit,
) {
    val bg = if (isActive) {
        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
    } else {
        MaterialTheme.colorScheme.surface
    }
    val border = if (isActive) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.outline
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(bg)
            .border(1.dp, border, RoundedCornerShape(12.dp))
            .clickable { onSelect() }
            .padding(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            RemoteAvatar(
                alias = account.alias,
                avatarUrl = account.avatarUrl,
                statusColor = remoteStatusColor(account),
                sizeDp = 34,
            )
            Spacer(Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = account.alias,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = remoteAccountSubtitle(account, isEn),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            account.quotaRemainingPercent?.let { rem ->
                Text(
                    text = "$rem%",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Bold,
                    color = when {
                        rem <= 15 -> AtelierDanger
                        rem >= 60 -> AtelierOnline
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
        }
        account.quotaRemainingPercent?.let { rem ->
            Spacer(Modifier.height(7.dp))
            LinearProgressIndicator(
                progress = { rem / 100f },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(4.dp)
                    .clip(RoundedCornerShape(99.dp)),
                color = when {
                    rem <= 15 -> AtelierDanger
                    rem <= 30 -> AtelierWarn
                    else -> AtelierOnline
                },
                trackColor = MaterialTheme.colorScheme.surfaceVariant,
            )
        }
    }
}

private fun remoteStatusColor(acc: RemoteAccount): Color = when {
    acc.authState == "logged_out" -> AtelierDanger
    acc.botState == "needs_auth" -> AtelierWarn
    acc.botState == "working" -> AtelierPrimaryLight
    acc.authState == "ok" || acc.authState == "authenticated" -> AtelierOnline
    else -> Color(0xFF94A3B8)
}

private fun remoteAccountSubtitle(acc: RemoteAccount, isEn: Boolean): String {
    val parts = mutableListOf<String>()
    when {
        acc.authState == "logged_out" ->
            parts.add(AppLang.bi(isEn, "Mac 上需登录", "Sign-in needed on Mac"))
        acc.botState == "needs_auth" ->
            parts.add(AppLang.bi(isEn, "待批准权限", "Approval needed"))
        acc.botState == "working" ->
            parts.add(AppLang.bi(isEn, "回复中…", "Replying…"))
    }
    acc.quotaRemainingPercent?.let {
        parts.add(AppLang.bi(isEn, "剩余 $it%", "$it% left"))
    }
    if (parts.size <= 1 && acc.quotaRemainingPercent == null) {
        val qt = acc.quotaText?.takeIf { it.isNotBlank() }
        if (qt != null) parts.add(qt)
        else if (!acc.email.isNullOrBlank()) parts.add(acc.email)
        else parts.add(AppLang.bi(isEn, "点击进入聊天", "Tap to chat"))
    }
    return parts.joinToString(" · ")
}

private val avatarPalette = listOf(
    Color(0xFF0064E0), Color(0xFF0284C7), Color(0xFF059669),
    Color(0xFFD97706), Color(0xFF4F46E5), Color(0xFF0F766E),
    Color(0xFFDB2777), Color(0xFF7C3AED),
)

@Composable
private fun RemoteAvatar(
    alias: String,
    avatarUrl: String?,
    statusColor: Color,
    sizeDp: Int,
) {
    val bitmap = rememberRemoteBitmap(avatarUrl)
    Box(modifier = Modifier.size(sizeDp.dp)) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .clip(RoundedCornerShape(9.dp))
                .background(
                    avatarPalette[
                        (alias.hashCode().mod(avatarPalette.size) +
                            avatarPalette.size) % avatarPalette.size
                    ],
                ),
            contentAlignment = Alignment.Center,
        ) {
            if (bitmap != null) {
                Image(
                    bitmap = bitmap.asImageBitmap(),
                    contentDescription = alias,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Text(
                    text = alias.trim().take(1).uppercase().ifEmpty { "M" },
                    color = Color.White,
                    fontWeight = FontWeight.Bold,
                    style = MaterialTheme.typography.labelLarge,
                )
            }
        }
        Box(
            modifier = Modifier
                .size(9.dp)
                .align(Alignment.BottomEnd)
                .clip(CircleShape)
                .background(statusColor)
                .border(1.5.dp, MaterialTheme.colorScheme.surface, CircleShape),
        )
    }
}

@Composable
private fun ChatView(
    imeVisible: Boolean = false,
    controller: RemoteController,
    account: RemoteAccount,
    isEn: Boolean,
    onOpenApprovals: () -> Unit,
    onPreviewImage: (String) -> Unit,
) {
    val ui by controller.state.collectAsState()
    val chat = ui.chat?.takeIf { it.accountId == account.id }
    val listState = rememberLazyListState()
    val messages = chat?.messages ?: emptyList()
    LaunchedEffect(messages.size, messages.lastOrNull()?.content?.length) {
        if (messages.isNotEmpty()) {
            listState.animateScrollToItem(messages.size - 1)
        }
    }
    ScrollToLatestOnIme(listState, messages.size, imeVisible)
    Column(modifier = Modifier.fillMaxSize()) {
        if (chat != null && (chat.title.isNotBlank() && chat.title != "Muse")) {
            Text(
                text = chat.title,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
            )
        }
        if (chat?.hasPendingApproval == true) {
            Surface(
                color = AtelierWarn.copy(alpha = 0.16f),
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onOpenApprovals() },
            ) {
                Text(
                    AppLang.bi(
                        isEn,
                        "该账号有待确认的权限卡 · 点此查看审批（不会自动批准）",
                        "This account has a pending confirmation card · Tap to review (never auto-approved)",
                    ),
                    style = MaterialTheme.typography.labelMedium,
                    color = AtelierWarn,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                )
            }
        }
        when {
            chat == null || (chat.loading && messages.isEmpty()) -> {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        CircularProgressIndicator()
                        Spacer(Modifier.height(10.dp))
                        Text(
                            AppLang.bi(
                                isEn,
                                "正在从 Mac 读取「${account.alias}」的聊天…",
                                "Loading ${account.alias}'s chat from the Mac…",
                            ),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            messages.isEmpty() -> {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier.padding(28.dp),
                    ) {
                        RemoteAvatar(
                            alias = account.alias,
                            avatarUrl = account.avatarUrl,
                            statusColor = remoteStatusColor(account),
                            sizeDp = 52,
                        )
                        Spacer(Modifier.height(12.dp))
                        Text(
                            account.alias,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            chat.error ?: AppLang.bi(
                                isEn,
                                "这是 Mac 上该账号的当前对话。在下方发消息，回复会实时同步到这里。",
                                "This is the account's current chat on the Mac. Send below; replies sync here live.",
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            else -> {
                LazyColumn(
                    state = listState,
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                ) {
                    items(messages) { msg ->
                        ChatBubble(
                            role = msg.role,
                            senderName = if (msg.role == "user") {
                                AppLang.bi(isEn, "我", "Me")
                            } else {
                                account.alias
                            },
                            content = msg.content,
                            images = msg.images,
                            pending = msg.pending,
                            avatarUrl = if (msg.role == "user") {
                                null
                            } else {
                                account.avatarUrl
                            },
                            isEn = isEn,
                            onPreviewImage = onPreviewImage,
                        )
                    }
                    if (chat.isGenerating) {
                        item {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.padding(start = 42.dp),
                            ) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(14.dp),
                                    strokeWidth = 2.dp,
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    AppLang.bi(
                                        isEn,
                                        "回复中… 实时同步",
                                        "Replying… syncing live",
                                    ),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                    chat.error?.let { err ->
                        item {
                            Text(
                                err,
                                style = MaterialTheme.typography.labelMedium,
                                color = AtelierDanger,
                                modifier = Modifier.padding(start = 42.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ChatBubble(
    role: String,
    senderName: String,
    content: String,
    images: List<String>,
    pending: Boolean,
    avatarUrl: String?,
    isEn: Boolean,
    onPreviewImage: (String) -> Unit,
) {
    val isUser = role == "user"
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start,
    ) {
        if (!isUser) {
            RemoteAvatar(
                alias = senderName,
                avatarUrl = avatarUrl,
                statusColor = AtelierOnline,
                sizeDp = 32,
            )
            Spacer(Modifier.width(8.dp))
        }
        Column(
            modifier = Modifier.widthIn(max = 320.dp),
            horizontalAlignment = if (isUser) Alignment.End else Alignment.Start,
        ) {
            Text(
                text = senderName + if (pending) {
                    AppLang.bi(isEn, " · 发送中", " · Sending")
                } else {
                    ""
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(3.dp))
            Surface(
                color = if (isUser) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.surface
                },
                contentColor = if (isUser) {
                    MaterialTheme.colorScheme.onPrimary
                } else {
                    MaterialTheme.colorScheme.onSurface
                },
                shape = RoundedCornerShape(
                    topStart = 14.dp, topEnd = 14.dp,
                    bottomStart = if (isUser) 14.dp else 4.dp,
                    bottomEnd = if (isUser) 4.dp else 14.dp,
                ),
                tonalElevation = if (isUser) 0.dp else 1.dp,
            ) {
                Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp)) {
                    if (content.isNotBlank()) {
                        SelectionContainer {
                            Text(
                                text = content,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }
                    images.forEach { src ->
                        Spacer(Modifier.height(8.dp))
                        RemoteImageThumb(
                            src = src,
                            onClick = { onPreviewImage(src) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ChatComposer(
    controller: RemoteController,
    account: RemoteAccount,
    connected: Boolean,
    isEn: Boolean,
    onShowMessage: (String) -> Unit,
) {
    var value by rememberSaveable(
        account.id, stateSaver = TextFieldValue.Saver,
    ) { mutableStateOf(TextFieldValue("")) }
    val ui by controller.state.collectAsState()
    val scope = rememberCoroutineScope()
    val attachmentState = rememberRemoteAttachmentDraftState(account.id)
    ComposerBar(
        value = value,
        onValueChange = { value = it },
        canSendEmptyText = !attachmentState.isEmpty,
        header = {
            RemoteAttachmentTray(
                state = attachmentState,
                isEn = isEn,
                enabled = connected && !ui.sendingChat,
                onShowMessage = onShowMessage,
                onRemoveDraft = { draft ->
                    scope.launch { controller.abortAttachmentUpload(draft.uploadId) }
                },
                transport = ui.transport,
            )
        },
        placeholder = if (connected) {
            AppLang.bi(
                isEn,
                "发消息给「${account.alias}」（经 Mac 实时发送）",
                "Message ${account.alias} (sent live via Mac)",
            )
        } else {
            AppLang.bi(isEn, "电脑离线，上线后可发送", "Mac offline")
        },
        enabled = connected && !ui.sendingChat,
        sending = ui.sendingChat,
        isEn = isEn,
        onSend = {
            val toSend = value.text
            val drafts = attachmentState.drafts
            value = TextFieldValue("")
            scope.launch {
                runCatching {
                    controller.sendChat(
                        toSend,
                        attachments = drafts,
                        clientRequestId = attachmentState.clientRequestId,
                        onProgress = { attachmentState.progress = it },
                    )
                }.onSuccess {
                    attachmentState.clearAfterSuccess()
                }.onFailure {
                    value = TextFieldValue(toSend, TextRange(toSend.length))
                    onShowMessage(
                        (it.message ?: "发送失败") +
                            if (drafts.isEmpty()) ""
                            else "（附件草稿已保留，点发送重试，不会重复发送）",
                    )
                }
                attachmentState.progress = null
            }
        },
    )
}

@Composable
private fun GroupComposer(
    controller: RemoteController,
    connected: Boolean,
    isEn: Boolean,
    onShowMessage: (String) -> Unit,
) {
    val ui by controller.state.collectAsState()
    var value by rememberSaveable(
        ui.selectedGroupId, stateSaver = TextFieldValue.Saver,
    ) { mutableStateOf(TextFieldValue("")) }
    val scope = rememberCoroutineScope()
    val attachmentState = rememberRemoteAttachmentDraftState(ui.selectedGroupId)
    val focusRequester = remember { FocusRequester() }
    val members = ui.groupDetail?.memberNames ?: emptyList()
    val workflowMode = normalizeGroupWorkflow(ui.groupDetail?.workflowMode)
    // "@" picker: driven by the text+cursor, so it fires for ASCII @,
    // fullwidth ＠ from Chinese IMEs, and mid-composition alike. The
    // panel renders above the composer (inside the bottom bar), so the
    // keyboard cannot cover it.
    val mention = activeMentionQuery(value.text, value.selection.start)
    fun pickMention(name: String) {
        val cursor = value.selection.start
        val (next, nextCursor) = if (mention != null) {
            applyMention(value.text, cursor, mention, name)
        } else {
            insertMentionAt(value.text, cursor, name)
        }
        value = TextFieldValue(next, TextRange(nextCursor))
        runCatching { focusRequester.requestFocus() }
    }
    ComposerBar(
        value = value,
        onValueChange = { value = it },
        placeholder = if (connected) {
            AppLang.bi(
                isEn,
                "发任务到群里，@全体成员 或 @成员名 指定派发",
                "Send a task; @all or @name targets members",
            )
        } else {
            AppLang.bi(
                isEn,
                "电脑离线：群任务可在「远程设置」里排队派活",
                "Mac offline: queue dispatch in Remote settings",
            )
        },
        enabled = connected && !ui.sendingGroup,
        sending = ui.sendingGroup,
        isEn = isEn,
        canSendEmptyText = !attachmentState.isEmpty,
        focusRequester = focusRequester,
        header = {
            RemoteAttachmentTray(
                state = attachmentState,
                isEn = isEn,
                enabled = connected && !ui.sendingGroup,
                onShowMessage = onShowMessage,
                onRemoveDraft = { draft ->
                    scope.launch { controller.abortAttachmentUpload(draft.uploadId) }
                },
                transport = ui.transport,
            )
            if (mention != null && members.isNotEmpty()) {
                MentionPickerPanel(
                    query = mention.query,
                    members = members,
                    isEn = isEn,
                    onPick = { pickMention(it) },
                )
            }
            if (members.isNotEmpty()) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                ) {
                    MentionChip(
                        label = AppLang.bi(isEn, "@全体成员", "@all"),
                        emphasized = true,
                        enabled = connected,
                    ) { pickMention(AppLang.bi(isEn, "全体成员", "all")) }
                    members.forEach { name ->
                        MentionChip(
                            label = "@$name",
                            emphasized = false,
                            enabled = connected,
                        ) { pickMention(name) }
                    }
                }
            }
        },
        onSend = {
            val toSend = value.text
            val drafts = attachmentState.drafts
            value = TextFieldValue("")
            scope.launch {
                runCatching {
                    controller.sendGroup(
                        toSend, workflowMode,
                        attachments = drafts,
                        clientRequestId = attachmentState.clientRequestId,
                        onProgress = { attachmentState.progress = it },
                    )
                }.onSuccess {
                    attachmentState.clearAfterSuccess()
                    onShowMessage(it)
                }.onFailure {
                    value = TextFieldValue(toSend, TextRange(toSend.length))
                    onShowMessage(
                        (it.message ?: "发送失败") +
                            if (drafts.isEmpty()) ""
                            else "（附件草稿已保留，点发送重试，不会重复发送）",
                    )
                }
                attachmentState.progress = null
            }
        },
    )
}

/** Member list shown while typing "@…": 全体成员 first, then members. */
@Composable
private fun MentionPickerPanel(
    query: String,
    members: List<String>,
    isEn: Boolean,
    onPick: (String) -> Unit,
) {
    val q = query.trim().lowercase()
    val showAll = q.isEmpty() || "全体成员".startsWith(q) ||
        "全体".startsWith(q) || "all".startsWith(q)
    val filtered = members.filter {
        q.isEmpty() || it.lowercase().contains(q)
    }
    if (!showAll && filtered.isEmpty()) return
    Surface(
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 3.dp,
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 10.dp, vertical = 4.dp)
            .border(
                0.5.dp, MaterialTheme.colorScheme.outline,
                RoundedCornerShape(14.dp),
            ),
    ) {
        Column(
            modifier = Modifier
                .heightIn(max = 232.dp)
                .verticalScroll(rememberScrollState()),
        ) {
            Text(
                AppLang.bi(isEn, "选择派发成员", "Dispatch to"),
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
            )
            if (showAll) {
                MentionPickerRow(
                    title = AppLang.bi(isEn, "@全体成员", "@all"),
                    subtitle = AppLang.bi(
                        isEn,
                        "派发全部 ${members.size} 位成员",
                        "Dispatch all ${members.size} members",
                    ),
                    emphasized = true,
                ) { onPick(AppLang.bi(isEn, "全体成员", "all")) }
            }
            filtered.forEach { name ->
                MentionPickerRow(
                    title = "@$name",
                    subtitle = AppLang.bi(isEn, "只派该成员", "Only this member"),
                    emphasized = false,
                ) { onPick(name) }
            }
        }
    }
}

@Composable
private fun MentionPickerRow(
    title: String,
    subtitle: String,
    emphasized: Boolean,
    onClick: () -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onClick() }
            .padding(horizontal = 14.dp, vertical = 10.dp),
    ) {
        Box(
            modifier = Modifier
                .size(30.dp)
                .clip(CircleShape)
                .background(
                    if (emphasized) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.primaryContainer
                    },
                ),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                "@",
                color = if (emphasized) {
                    MaterialTheme.colorScheme.onPrimary
                } else {
                    MaterialTheme.colorScheme.onPrimaryContainer
                },
                fontWeight = FontWeight.Bold,
                style = MaterialTheme.typography.labelLarge,
            )
        }
        Spacer(Modifier.width(10.dp))
        Column {
            Text(
                title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (emphasized) FontWeight.Bold else FontWeight.SemiBold,
            )
            Text(
                subtitle,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun MentionChip(
    label: String,
    emphasized: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        color = if (emphasized) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceVariant
        },
        shape = RoundedCornerShape(99.dp),
        modifier = Modifier.clickable(enabled = enabled) { onClick() },
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = if (emphasized) FontWeight.Bold else FontWeight.Medium,
            color = if (emphasized) {
                MaterialTheme.colorScheme.onPrimaryContainer
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
        )
    }
}

@Composable
private fun ComposerBar(
    value: TextFieldValue,
    onValueChange: (TextFieldValue) -> Unit,
    placeholder: String,
    enabled: Boolean,
    sending: Boolean,
    isEn: Boolean,
    canSendEmptyText: Boolean = false,
    focusRequester: FocusRequester? = null,
    header: @Composable () -> Unit = {},
    onSend: () -> Unit,
) {
    Surface(color = MaterialTheme.colorScheme.background, tonalElevation = 2.dp) {
        Column {
            HorizontalDivider(thickness = 0.5.dp)
            header()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = value,
                    onValueChange = onValueChange,
                    placeholder = {
                        Text(
                            placeholder,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    enabled = enabled,
                    maxLines = 5,
                    shape = RoundedCornerShape(20.dp),
                    modifier = Modifier
                        .weight(1f)
                        .then(
                            if (focusRequester != null) {
                                Modifier.focusRequester(focusRequester)
                            } else {
                                Modifier
                            },
                        ),
                )
                VoiceInputButton(
                    isEn = isEn,
                    enabled = enabled,
                    onText = { spoken ->
                        val merged = appendVoiceText(value.text, spoken)
                        onValueChange(
                            TextFieldValue(
                                text = merged,
                                selection = TextRange(merged.length),
                            ),
                        )
                    },
                )
                Button(
                    onClick = onSend,
                    enabled = enabled &&
                        (value.text.isNotBlank() || canSendEmptyText),
                    shape = CircleShape,
                    modifier = Modifier.size(48.dp),
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(0.dp),
                ) {
                    if (sending) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            color = MaterialTheme.colorScheme.onPrimary,
                            strokeWidth = 2.dp,
                        )
                    } else {
                        Icon(
                            Icons.AutoMirrored.Filled.Send,
                            contentDescription = AppLang.bi(isEn, "发送", "Send"),
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun GroupListView(
    groups: List<RemoteGroupChat>,
    directs: List<org.museswitcher.android.data.remote.RemoteDirectChat> =
        emptyList(),
    onOpenDirect: (String) -> Unit = {},
    accounts: List<RemoteAccount>,
    connected: Boolean,
    isEn: Boolean,
    onOpenGroup: (String) -> Unit,
    onCreateGroup: (String, List<String>) -> Unit,
) {
    var showCreate by remember { mutableStateOf(false) }
    var newName by remember { mutableStateOf("") }
    var pickedMembers by remember { mutableStateOf<Set<String>>(emptySet()) }
    if (showCreate) {
        AlertDialog(
            onDismissRequest = { showCreate = false },
            title = { Text(AppLang.bi(isEn, "新建群聊", "New group")) },
            text = {
                Column(modifier = Modifier.heightIn(max = 460.dp)) {
                    Text(
                        AppLang.bi(
                            isEn,
                            "将在 Mac 上建群，勾选要加入的账号（至少 1 位），创建后直接进入群聊。",
                            "Creates the group on the Mac; pick at least one account, then the group opens.",
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(10.dp))
                    OutlinedTextField(
                        value = newName,
                        onValueChange = { if (it.length <= 32) newName = it },
                        label = { Text(AppLang.bi(isEn, "群名（≤32 字）", "Group name")) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        AppLang.bi(
                            isEn,
                            "选择群成员（已选 ${pickedMembers.size} 位）",
                            "Members (${pickedMembers.size} selected)",
                        ),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    if (accounts.isEmpty()) {
                        Text(
                            AppLang.bi(
                                isEn,
                                "Mac 尚未返回账号列表，连接后重试。",
                                "No accounts from the Mac yet — retry after connecting.",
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
                        accounts.forEach { account ->
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        pickedMembers =
                                            if (account.alias in pickedMembers) {
                                                pickedMembers - account.alias
                                            } else {
                                                pickedMembers + account.alias
                                            }
                                    }
                                    .padding(vertical = 2.dp),
                            ) {
                                Checkbox(
                                    checked = account.alias in pickedMembers,
                                    onCheckedChange = { checked ->
                                        pickedMembers = if (checked) {
                                            pickedMembers + account.alias
                                        } else {
                                            pickedMembers - account.alias
                                        }
                                    },
                                )
                                Column {
                                    Text(
                                        account.alias,
                                        style = MaterialTheme.typography.bodyMedium,
                                    )
                                    if (account.authState.isNotBlank()) {
                                        Text(
                                            account.authState,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme
                                                .onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showCreate = false
                        onCreateGroup(newName.trim(), pickedMembers.toList())
                        newName = ""
                        pickedMembers = emptySet()
                    },
                    enabled = newName.isNotBlank() && pickedMembers.isNotEmpty(),
                ) { Text(AppLang.bi(isEn, "创建", "Create")) }
            },
            dismissButton = {
                TextButton(onClick = { showCreate = false }) {
                    Text(AppLang.bi(isEn, "取消", "Cancel"))
                }
            },
        )
    }
    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    AppLang.bi(isEn, "群聊", "Groups"),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    AppLang.bi(
                        isEn,
                        "Mac 上的群，成员与消息实时同步",
                        "Groups on the Mac, synced live",
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Button(onClick = { showCreate = true }, enabled = connected) {
                Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text(AppLang.bi(isEn, "新建群", "New"))
            }
        }
        if (groups.isEmpty() && directs.isEmpty()) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    if (connected) {
                        AppLang.bi(
                            isEn,
                            "Mac 上暂无群聊，点「新建群」创建。",
                            "No groups on the Mac yet — tap New.",
                        )
                    } else {
                        AppLang.bi(
                            isEn,
                            "尚未连上 Mac，群列表将在连接后同步。",
                            "Not connected — groups sync after connecting.",
                        )
                    },
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(28.dp),
                )
            }
        } else {
            LazyColumn(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 14.dp, vertical = 4.dp),
            ) {
                if (directs.isNotEmpty()) {
                    item {
                        Text(
                            AppLang.bi(isEn, "单聊（Mac 同步，可看图/视频/下载附件）", "Direct chats (synced from Mac; media downloadable)"),
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 6.dp),
                        )
                    }
                    items(directs, key = { "direct-" + it.id }) { direct ->
                        Surface(
                            color = MaterialTheme.colorScheme.surface,
                            shape = RoundedCornerShape(12.dp),
                            tonalElevation = 1.dp,
                            modifier = Modifier
                                .fillMaxWidth()
                                .border(
                                    1.dp,
                                    MaterialTheme.colorScheme.outline,
                                    RoundedCornerShape(12.dp),
                                )
                                .clickable { onOpenDirect(direct.id) },
                        ) {
                            Row(
                                modifier = Modifier.padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(40.dp)
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(
                                            MaterialTheme.colorScheme.primaryContainer,
                                        ),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        Icons.Default.Chat,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                    )
                                }
                                Spacer(Modifier.width(10.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        direct.title,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = listOfNotNull(
                                            direct.memberName.takeIf {
                                                it.isNotBlank()
                                            },
                                            AppLang.bi(
                                                isEn,
                                                "${direct.messageCount} 条消息",
                                                "${direct.messageCount} messages",
                                            ),
                                        ).joinToString(" · "),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme
                                            .onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (direct.lastPreview.isNotBlank()) {
                                        Text(
                                            direct.lastPreview,
                                            style = MaterialTheme.typography
                                                .labelSmall,
                                            color = MaterialTheme.colorScheme
                                                .onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                        }
                    }
                    item {
                        Text(
                            AppLang.bi(isEn, "群聊", "Groups"),
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 6.dp),
                        )
                    }
                }
                items(groups, key = { it.id }) { group ->
                    Surface(
                        color = MaterialTheme.colorScheme.surface,
                        shape = RoundedCornerShape(12.dp),
                        tonalElevation = 1.dp,
                        modifier = Modifier
                            .fillMaxWidth()
                            .border(
                                1.dp,
                                MaterialTheme.colorScheme.outline,
                                RoundedCornerShape(12.dp),
                            )
                            .clickable { onOpenGroup(group.id) },
                    ) {
                        Row(
                            modifier = Modifier.padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(40.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(MaterialTheme.colorScheme.primaryContainer),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    Icons.Default.Groups,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                )
                            }
                            Spacer(Modifier.width(10.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    group.name,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = listOfNotNull(
                                        AppLang.bi(isEn, "协作模式 · ", "Mode · ") +
                                            groupWorkflowLabel(
                                                normalizeGroupWorkflow(
                                                    group.workflowMode,
                                                ),
                                                isEn,
                                            ),
                                        isolationLabel(isEn, true, group.memoryIsolated),
                                        group.memberNames.takeIf { it.isNotEmpty() }
                                            ?.joinToString("、"),
                                        AppLang.bi(
                                            isEn,
                                            "${group.messageCount} 条消息",
                                            "${group.messageCount} messages",
                                        ),
                                    ).joinToString(" · "),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (group.lastPreview.isNotBlank()) {
                                    Text(
                                        group.lastPreview,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * 协作模式 bar (Mac workflow-bar parity): 并行 / 指挥官 / 评审流 /
 * A2A接力. Current mode comes from the Mac group record; switching
 * writes back to the Mac (relay.setGroupWorkflow) and the mode also
 * rides along with each sendGroup.
 */
@Composable
private fun GroupWorkflowBar(
    controller: RemoteController,
    workflowMode: String,
    connected: Boolean,
    isEn: Boolean,
    onShowMessage: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 7.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.horizontalScroll(rememberScrollState()),
        ) {
            Text(
                AppLang.bi(isEn, "协作模式", "Mode"),
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            GROUP_WORKFLOW_MODES.forEach { (mode, _) ->
                val active = mode == workflowMode
                Surface(
                    color = if (active) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.surfaceVariant
                    },
                    shape = RoundedCornerShape(99.dp),
                    modifier = Modifier.clickable(enabled = connected && !active) {
                        scope.launch {
                            runCatching { controller.setGroupWorkflow(mode) }
                                .onSuccess { onShowMessage(it) }
                                .onFailure {
                                    onShowMessage(
                                        it.message ?: AppLang.bi(
                                            isEn, "切换协作模式失败",
                                            "Failed to switch mode",
                                        ),
                                    )
                                }
                        }
                    },
                ) {
                    Text(
                        groupWorkflowLabel(mode, isEn),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                        color = if (active) {
                            MaterialTheme.colorScheme.onPrimary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier.padding(horizontal = 11.dp, vertical = 5.dp),
                    )
                }
            }
        }
        Text(
            groupWorkflowDesc(workflowMode, isEn) +
                if (!connected) {
                    AppLang.bi(isEn, "（离线时不可切换）", " (offline)")
                } else {
                    ""
                },
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 4.dp),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun GroupDetailView(
    imeVisible: Boolean = false,
    controller: RemoteController,
    isEn: Boolean,
    onBackToList: () -> Unit,
    onOpenApprovals: () -> Unit,
    onPreviewImage: (String) -> Unit,
    onShowMessage: (String) -> Unit,
) {
    val ui by controller.state.collectAsState()
    val detail = ui.groupDetail
    val context = LocalContext.current
    val listState = rememberLazyListState()
    val messages = detail?.messages ?: emptyList()
    LaunchedEffect(messages.size, messages.lastOrNull()?.content?.length) {
        if (messages.isNotEmpty()) {
            listState.animateScrollToItem(messages.size - 1)
        }
    }
    ScrollToLatestOnIme(listState, messages.size, imeVisible)
    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 6.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBackToList, modifier = Modifier.size(36.dp)) {
                Icon(
                    Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = AppLang.bi(isEn, "群列表", "Group list"),
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    detail?.name ?: "",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = detail?.memberNames?.joinToString("、") ?: "",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (detail?.isBusy == true) {
                CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    strokeWidth = 2.dp,
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    AppLang.bi(isEn, "成员处理中", "Working"),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.width(8.dp))
            }
        }
        HorizontalDivider(thickness = 0.5.dp)
        if (detail != null && detail.containerKind == "direct") {
            Text(
                AppLang.bi(
                    isEn,
                    "单聊同步视图：可预览/播放/下载附件；发送请用账号页或派活。",
                    "Direct chat (synced): preview/play/download media here; send via account page or dispatch.",
                ),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
            )
            HorizontalDivider(thickness = 0.5.dp)
        }
        if (detail != null && detail.containerKind != "direct") {
            GroupWorkflowBar(
                controller = controller,
                workflowMode = normalizeGroupWorkflow(detail.workflowMode),
                connected = ui.phase == RemotePhase.CONNECTED,
                isEn = isEn,
                onShowMessage = onShowMessage,
            )
            val isoScope = rememberCoroutineScope()
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 4.dp),
            ) {
                IsolationToggles(
                    isEn = isEn,
                    sync = true,
                    isolated = detail.memoryIsolated,
                    onChange = { sync, isolated, deleteRemote ->
                        isoScope.launch {
                            runCatching {
                                controller.setChatIsolation(
                                    sync, isolated, deleteRemote,
                                )
                            }.onSuccess { onShowMessage(it) }
                                .onFailure {
                                    onShowMessage(
                                        it.message ?: "对话隔离设置失败",
                                    )
                                }
                        }
                    },
                )
            }
            HorizontalDivider(thickness = 0.5.dp)
        }
        when {
            detail == null || (detail.loading && messages.isEmpty()) -> {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        CircularProgressIndicator()
                        Spacer(Modifier.height(10.dp))
                        Text(
                            AppLang.bi(
                                isEn,
                                "正在从 Mac 读取群聊…",
                                "Loading group from the Mac…",
                            ),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            messages.isEmpty() -> {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        detail.error ?: AppLang.bi(
                            isEn,
                            "群里还没有消息。在下方发任务，成员回复与状态会实时同步；@全体成员 派全部，@成员名 只派一人。",
                            "No messages yet. Send a task below; replies and status sync live. @all targets everyone, @name one member.",
                        ),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(28.dp),
                    )
                }
            }
            else -> {
                LazyColumn(
                    state = listState,
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                ) {
                    items(messages, key = { it.id.ifEmpty { it.hashCode().toString() } }) { msg ->
                        Column {
                            ChatBubble(
                                role = if (msg.role == "user") "user" else "assistant",
                                senderName = msg.senderName.ifBlank {
                                    if (msg.role == "user") {
                                        AppLang.bi(isEn, "我", "Me")
                                    } else {
                                        "Muse"
                                    }
                                },
                                content = msg.content,
                                images = emptyList(),
                                pending = false,
                                avatarUrl = null,
                                isEn = isEn,
                                onPreviewImage = onPreviewImage,
                            )
                            val statusText = groupStatusLabel(msg.status, isEn)
                            if (statusText != null || msg.error != null) {
                                Row(
                                    modifier = Modifier.padding(
                                        start = if (msg.role == "user") 0.dp else 42.dp,
                                        top = 3.dp,
                                    ),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    if (statusText != null) {
                                        val waiting =
                                            msg.status == "waiting_approval"
                                        Surface(
                                            color = when (msg.status) {
                                                "waiting_approval" ->
                                                    AtelierWarn.copy(alpha = 0.18f)
                                                "error" ->
                                                    AtelierDanger.copy(alpha = 0.14f)
                                                "done" ->
                                                    AtelierOnline.copy(alpha = 0.14f)
                                                else -> MaterialTheme.colorScheme
                                                    .surfaceVariant
                                            },
                                            shape = RoundedCornerShape(99.dp),
                                            modifier = if (waiting) {
                                                Modifier.clickable {
                                                    onOpenApprovals()
                                                }
                                            } else {
                                                Modifier
                                            },
                                        ) {
                                            Text(
                                                statusText + if (waiting) {
                                                    AppLang.bi(
                                                        isEn, " · 点此审批", " · Tap to review",
                                                    )
                                                } else {
                                                    ""
                                                },
                                                style = MaterialTheme.typography.labelSmall,
                                                fontWeight = FontWeight.SemiBold,
                                                color = when (msg.status) {
                                                    "waiting_approval" -> AtelierWarn
                                                    "error" -> AtelierDanger
                                                    "done" -> AtelierOnline
                                                    else -> MaterialTheme.colorScheme
                                                        .onSurfaceVariant
                                                },
                                                modifier = Modifier.padding(
                                                    horizontal = 8.dp, vertical = 3.dp,
                                                ),
                                            )
                                        }
                                    }
                                    msg.error?.let { err ->
                                        Spacer(Modifier.width(8.dp))
                                        Text(
                                            err,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = AtelierDanger,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                            msg.files.forEach { file ->
                                Box(
                                    modifier = Modifier.padding(
                                        start = if (msg.role == "user") {
                                            0.dp
                                        } else {
                                            42.dp
                                        },
                                        top = 6.dp,
                                    ),
                                ) {
                                    RemoteMediaFileCard(
                                        file = file,
                                        controller = controller,
                                        isEn = isEn,
                                        onPreviewImage = onPreviewImage,
                                        onShowMessage = onShowMessage,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun groupStatusLabel(status: String, isEn: Boolean): String? = when (status) {
    "running", "sending" -> AppLang.bi(isEn, "处理中…", "Working…")
    "queued" -> AppLang.bi(isEn, "排队中", "Queued")
    "waiting_approval" -> AppLang.bi(isEn, "等待确认", "Waiting approval")
    "done" -> AppLang.bi(isEn, "已完成", "Done")
    "error" -> AppLang.bi(isEn, "出错", "Error")
    "needs_auth" -> AppLang.bi(isEn, "待授权", "Needs auth")
    "stopped" -> AppLang.bi(isEn, "已停止", "Stopped")
    else -> null
}

private fun isImageUrl(url: String): Boolean {
    val lower = url.lowercase().substringBefore('?')
    return lower.endsWith(".png") || lower.endsWith(".jpg") ||
        lower.endsWith(".jpeg") || lower.endsWith(".webp") ||
        lower.endsWith(".gif")
}

// ---- remote images (no image library in the app; small manual loader) ----

private object RemoteBitmapCache {
    private val cache = object : LinkedHashMap<String, Bitmap>(32, 0.75f, true) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, Bitmap>,
        ): Boolean = size > 24
    }

    @Synchronized
    fun get(key: String): Bitmap? = cache[key]

    @Synchronized
    fun put(key: String, bitmap: Bitmap) {
        cache[key] = bitmap
    }
}

@Composable
private fun rememberRemoteBitmap(src: String?): Bitmap? {
    var bitmap by remember(src) {
        mutableStateOf(src?.let { RemoteBitmapCache.get(it) })
    }
    LaunchedEffect(src) {
        if (src.isNullOrBlank() || bitmap != null) return@LaunchedEffect
        val loaded = withContext(Dispatchers.IO) {
            runCatching { decodeRemoteImage(src) }.getOrNull()
        }
        if (loaded != null) {
            RemoteBitmapCache.put(src, loaded)
            bitmap = loaded
        }
    }
    return bitmap
}

private fun decodeRemoteImage(src: String): Bitmap? {
    val bytes: ByteArray = when {
        src.startsWith("data:image/") -> {
            val base64 = src.substringAfter("base64,", "")
            if (base64.isEmpty() || base64.length > 6_000_000) return null
            Base64.decode(base64, Base64.DEFAULT)
        }
        src.startsWith("http://") || src.startsWith("https://") -> {
            val conn = URL(src).openConnection()
            conn.connectTimeout = 10_000
            conn.readTimeout = 15_000
            conn.getInputStream().use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(32 * 1024)
                var total = 0
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > 12 * 1024 * 1024) return null
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            }
        }
        else -> return null
    }
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    var sample = 1
    while (bounds.outWidth / sample > 1600 || bounds.outHeight / sample > 1600) {
        sample *= 2
    }
    val options = BitmapFactory.Options().apply { inSampleSize = sample }
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
}

@Composable
private fun RemoteImageThumb(src: String, onClick: () -> Unit) {
    val bitmap = rememberRemoteBitmap(src)
    Box(
        modifier = Modifier
            .widthIn(max = 240.dp)
            .heightIn(min = 90.dp, max = 300.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .clickable { onClick() },
        contentAlignment = Alignment.Center,
    ) {
        if (bitmap != null) {
            Image(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .widthIn(max = 240.dp)
                    .heightIn(max = 300.dp),
            )
        } else {
            CircularProgressIndicator(modifier = Modifier.size(20.dp))
        }
    }
}

@Composable
private fun ImagePreviewDialog(
    src: String,
    isEn: Boolean,
    onDismiss: () -> Unit,
    onShowMessage: (String) -> Unit,
) {
    val context = LocalContext.current
    val bitmap = rememberRemoteBitmap(src)
    val scope = rememberCoroutineScope()
    Dialog(onDismissRequest = onDismiss) {
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(14.dp)) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 200.dp, max = 520.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    if (bitmap != null) {
                        Image(
                            bitmap = bitmap.asImageBitmap(),
                            contentDescription = null,
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else {
                        CircularProgressIndicator()
                    }
                }
                Spacer(Modifier.height(12.dp))
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Button(
                        onClick = {
                            scope.launch {
                                val ok = withContext(Dispatchers.IO) {
                                    saveImageToGallery(context, src)
                                }
                                onShowMessage(
                                    if (ok) {
                                        AppLang.bi(
                                            isEn,
                                            "已保存到相册",
                                            "Saved to gallery",
                                        )
                                    } else {
                                        AppLang.bi(
                                            isEn,
                                            "保存失败（图片可能还没加载完）",
                                            "Save failed (image may not be loaded yet)",
                                        )
                                    },
                                )
                            }
                        },
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(
                            Icons.Default.Download,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(AppLang.bi(isEn, "保存到相册", "Save to gallery"))
                    }
                    OutlinedButton(onClick = onDismiss) {
                        Text(AppLang.bi(isEn, "关闭", "Close"))
                    }
                }
            }
        }
    }
}

private fun saveImageToGallery(context: Context, src: String): Boolean {
    val bitmap = RemoteBitmapCache.get(src)
        ?: runCatching { decodeRemoteImage(src) }.getOrNull()
        ?: return false
    val name = "musemux-${System.currentTimeMillis()}.jpg"
    return try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, name)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(
                    MediaStore.Images.Media.RELATIVE_PATH,
                    Environment.DIRECTORY_PICTURES + "/MuseMux",
                )
            }
            val uri = context.contentResolver.insert(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values,
            ) ?: return false
            context.contentResolver.openOutputStream(uri)?.use { out ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, 92, out)
            } ?: return false
            true
        } else {
            @Suppress("DEPRECATION")
            val path = MediaStore.Images.Media.insertImage(
                context.contentResolver, bitmap, name, "MuseMux",
            )
            path != null
        }
    } catch (_: Exception) {
        false
    }
}

private fun downloadUrl(context: Context, url: String, fileName: String) {
    runCatching {
        val request = DownloadManager.Request(Uri.parse(url))
            .setTitle(fileName)
            .setNotificationVisibility(
                DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED,
            )
            .setDestinationInExternalPublicDir(
                Environment.DIRECTORY_DOWNLOADS, fileName,
            )
        val manager = context.getSystemService(Context.DOWNLOAD_SERVICE)
            as DownloadManager
        manager.enqueue(request)
    }.onFailure {
        runCatching {
            context.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(url))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }
}
