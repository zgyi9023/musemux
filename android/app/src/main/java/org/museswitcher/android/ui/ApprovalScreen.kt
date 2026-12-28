package org.museswitcher.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.museswitcher.android.data.remote.RemoteConfirmation
import org.museswitcher.android.data.remote.RemoteConfirmationOption
import org.museswitcher.android.data.remote.RemoteController
import org.museswitcher.android.data.remote.RemotePhase
import org.museswitcher.android.data.remote.accountPageApprovalBlockedMessage
import org.museswitcher.android.data.remote.approvalBlockedReason
import org.museswitcher.android.data.remote.remoteConfirmationCanDecide
import org.museswitcher.android.data.remote.approvalHistorySourceLabel
import org.museswitcher.android.data.remote.approvalWaitingLabel
import org.museswitcher.android.data.remote.remoteConfirmationKindLabel
import org.museswitcher.android.ui.theme.AtelierDanger
import org.museswitcher.android.ui.theme.AtelierOnline
import org.museswitcher.android.ui.theme.AtelierWarn

/**
 * Independent approval page (1.13.1): pending confirmation cards only,
 * decided history collapsed at the bottom. Every tap gives feedback —
 * blocked reasons (Mac switch off / LAN / reconnecting / expired) are
 * shown as a toast instead of a silently disabled button, and the
 * decide result is always reported. Success removes the card at once;
 * failure keeps it with the reason and a retry. Cards decided on
 * the Mac, expired, or manually ignored （忽略， phone-local only,
 * never a decision) leave the pending list and land in history
 * with result/time/source (1.13.5). One tap on an
 * option submits immediately (no second-confirmation dialog since
 * 1.13.4, per user request): the tap is the decision, signed +
 * audited, buttons disabled while in flight. Nothing here can
 * auto-approve.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ApprovalScreen(
    snackbarHostState: SnackbarHostState,
    controller: RemoteController,
    isEn: Boolean,
    focusCardId: String?,
    onBack: () -> Unit,
    onShowMessage: (String) -> Unit,
    onOpenRemoteSettings: () -> Unit,
) {
    val ui by controller.state.collectAsState()
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    var refreshing by remember { mutableStateOf(false) }
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    // Cards with a decision in flight from this screen, marked
    // synchronously on tap so a fast double-tap cannot launch two
    // submissions before the controller state catches up.
    var submittingCardIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var expandedCardId by remember { mutableStateOf<String?>(focusCardId) }
    var historyExpanded by remember { mutableStateOf(false) }
    // Last attempted option per card, so a failed card can retry the
    // same decision (one tap, same as the option buttons).
    var lastAttempt by remember {
        mutableStateOf<Map<String, RemoteConfirmationOption>>(emptyMap())
    }

    val connected = ui.phase == RemotePhase.CONNECTED
    val approvalAllowed = ui.hostInfo?.remoteApprovalAllowed

    fun refresh() {
        if (refreshing) return
        refreshing = true
        scope.launch {
            controller.ensureConnected()
            runCatching { controller.refreshConfirmations() }
                .onFailure {
                    onShowMessage(
                        it.message ?: AppLang.bi(isEn, "刷新失败", "Refresh failed"),
                    )
                }
            refreshing = false
        }
    }

    LaunchedEffect(Unit) {
        controller.ensureConnected()
        runCatching { controller.refreshConfirmations() }
    }
    // Polling fallback while the page is open (events also refresh via
    // the controller); waiting durations tick with it.
    LaunchedEffect(Unit) {
        while (true) {
            delay(10_000)
            nowMs = System.currentTimeMillis()
            if (controller.state.value.phase == RemotePhase.CONNECTED) {
                runCatching { controller.refreshConfirmations() }
            }
        }
    }
    // Notification tap: scroll to and expand the target card.
    LaunchedEffect(focusCardId, ui.confirmations.size) {
        val target = focusCardId ?: return@LaunchedEffect
        val idx = ui.confirmations.indexOfFirst { it.cardId == target }
        if (idx >= 0) {
            expandedCardId = target
            // +1 for the status/banner item above the cards.
            runCatching { listState.animateScrollToItem(idx + 1) }
        }
    }

    fun blockedReason(card: RemoteConfirmation): String? =
        approvalBlockedReason(
            transport = ui.transport,
            connected = connected,
            reconnectAttempt = ui.reconnectAttempt,
            approvalAllowed = approvalAllowed,
            expired = card.expired ||
                (card.expiresAtMs > 0 && nowMs > card.expiresAtMs),
            isEn = isEn,
            lanApprovalReady = ui.lanApprovalReady,
        )

    fun onOptionTap(card: RemoteConfirmation, option: RemoteConfirmationOption) {
        if (!remoteConfirmationCanDecide(card)) {
            onShowMessage(
                accountPageApprovalBlockedMessage(card.member, isEn),
            )
            return
        }
        if (card.cardId in submittingCardIds ||
            card.cardId in ui.decidingCardIds
        ) {
            return
        }
        val blocked = blockedReason(card)
        if (blocked != null) {
            // Never a silent no-op: name the blocker and how to fix it.
            onShowMessage(blocked)
            if (!connected) controller.ensureConnected()
            return
        }
        // One tap = the decision (1.13.4, user request): submit
        // immediately, no second-confirmation dialog. Still a manual
        // tap on a clearly labelled button (filled = allow, red
        // outline = deny); the decision is signed by the device key
        // and audited on the Mac, and nothing auto-approves. Buttons
        // disable while in flight so a double-tap cannot resubmit.
        submittingCardIds = submittingCardIds + card.cardId
        lastAttempt = lastAttempt + (card.cardId to option)
        scope.launch {
            try {
                val message = controller.decideConfirmation(card, option)
                onShowMessage(message)
            } catch (e: Exception) {
                onShowMessage(
                    AppLang.bi(
                        isEn,
                        "提交失败，卡片仍保留可重试：",
                        "Failed — card kept for retry: ",
                    ) + (e.message ?: "未知错误"),
                )
            } finally {
                submittingCardIds = submittingCardIds - card.cardId
            }
        }
    }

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
                            Icons.Default.VerifiedUser,
                            contentDescription = null,
                            modifier = Modifier.size(20.dp),
                            tint = MaterialTheme.colorScheme.primary,
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            AppLang.bi(isEn, "审批", "Approvals"),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                        )
                        if (ui.confirmations.isNotEmpty()) {
                            Spacer(Modifier.width(8.dp))
                            Box(
                                modifier = Modifier
                                    .clip(CircleShape)
                                    .background(AtelierDanger)
                                    .padding(horizontal = 8.dp, vertical = 2.dp),
                            ) {
                                Text(
                                    text = AppLang.bi(
                                        isEn,
                                        "待批 ${ui.confirmations.size}",
                                        "${ui.confirmations.size} pending",
                                    ),
                                    color = Color.White,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.Bold,
                                )
                            }
                        }
                        Spacer(Modifier.weight(1f))
                        IconButton(onClick = { refresh() }) {
                            if (refreshing) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(18.dp),
                                )
                            } else {
                                Icon(
                                    Icons.Default.Refresh,
                                    contentDescription = AppLang.bi(
                                        isEn, "刷新", "Refresh",
                                    ),
                                )
                            }
                        }
                    }
                    HorizontalDivider(thickness = 0.5.dp)
                }
            }
        },
    ) { innerPadding ->
        PullToRefreshBox(
            isRefreshing = refreshing,
            onRefresh = { refresh() },
            modifier = Modifier.fillMaxSize().padding(innerPadding),
        ) {
            LazyColumn(
                state = listState,
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.fillMaxSize()
                    .padding(horizontal = 14.dp, vertical = 12.dp),
            ) {
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        ConnectionStatusLine(
                            phase = ui.phase,
                            transport = ui.transport,
                            reconnectAttempt = ui.reconnectAttempt,
                            statusMessage = ui.statusMessage,
                            lastConnectedAtMs = ui.lastConnectedAtMs,
                            isEn = isEn,
                        )
                        if (approvalAllowed == false) {
                            Banner(
                                text = AppLang.bi(
                                    isEn,
                                    "Mac 未开启手机审批：请在 Mac 打开 MuseMux，点顶部手机图标" +
                                        "「手机互联 · Muse Relay」，找到「允许已绑定手机审批确认卡」" +
                                        "点「开启远程审批」。开启前点允许/拒绝只会提示此原因，" +
                                        "不会生效，也不会自动批准。",
                                    "Remote approval is off on the Mac: open MuseMux, " +
                                        "tap the phone icon (手机互联 · Muse Relay), enable " +
                                        "允许已绑定手机审批确认卡 → 开启远程审批.",
                                ),
                                danger = true,
                            )
                        }
                        if (ui.transport == "lan") {
                            if (ui.lanApprovalReady == false) {
                                Banner(
                                    text = AppLang.bi(
                                        isEn,
                                        "局域网审批需要已绑定设备：请先在 Mac「手机互联」" +
                                            "点「添加设备」，用手机扫公网中继配对码完成一次绑定；" +
                                            "绑定后局域网直连即可审批（详情与决定端到端加密、" +
                                            "设备密钥签名）。确认卡不会自动批准。",
                                        "LAN approval needs a bound device: pair once " +
                                            "via the relay QR (Mac 手机互联 → 添加设备); " +
                                            "then LAN direct approves with E2E encryption " +
                                            "+ device signature. Never auto-approved.",
                                    ),
                                    danger = true,
                                    actionLabel = AppLang.bi(
                                        isEn, "去远程设置", "Remote settings",
                                    ),
                                    onAction = onOpenRemoteSettings,
                                )
                            } else {
                                Banner(
                                    text = AppLang.bi(
                                        isEn,
                                        "局域网直连审批已开启：确认卡详情与决定走端到端加密" +
                                            "通道（P-256 ECDH + AES-GCM），决定以本机设备" +
                                            "密钥签名（含 nonce 防重放）回传 Mac 留痕；" +
                                            "一次点选即提交，绝不自动批准。",
                                        "LAN approval is on: card detail and decisions " +
                                            "travel end-to-end encrypted (P-256 ECDH + " +
                                            "AES-GCM), signed by this device with a " +
                                            "replay-proof nonce. One tap submits; " +
                                            "never auto-approved.",
                                    ),
                                    danger = false,
                                )
                            }
                        }
                        if (!connected && ui.transport != "lan") {
                            Banner(
                                text = when (ui.phase) {
                                    RemotePhase.HOST_OFFLINE -> AppLang.bi(
                                        isEn,
                                        "Mac 离线（睡眠、未开启中继或 MuseMux 未运行）。" +
                                            "决定暂时发不出去，卡片会保留；Mac 上线后自动重连再点。",
                                        "Mac offline (asleep, relay off, or MuseMux not " +
                                            "running). Cards are kept; decide after reconnect.",
                                    )
                                    RemotePhase.RECONNECTING -> AppLang.bi(
                                        isEn,
                                        "中继连接已断开，正在自动重连（第 ${ui.reconnectAttempt} 次）" +
                                            (ui.statusMessage?.let { "：$it" } ?: "") +
                                            "。审批页状态不会丢，恢复后下拉刷新即可。",
                                        "Relay disconnected, auto-reconnecting " +
                                            "(attempt ${ui.reconnectAttempt}). " +
                                            "This page keeps its state.",
                                    )
                                    RemotePhase.ERROR -> AppLang.bi(
                                        isEn,
                                        "连接出错：${ui.errorMessage ?: "未知错误"}",
                                        "Connection error: ${ui.errorMessage ?: ""}",
                                    )
                                    RemotePhase.UNPAIRED -> AppLang.bi(
                                        isEn,
                                        "尚未绑定 Mac。先在远程设置扫码绑定，审批卡才会出现在这里。",
                                        "No Mac paired yet. Pair in Remote settings first.",
                                    )
                                    else -> AppLang.bi(
                                        isEn,
                                        "正在连接 Mac…连上后待审批卡会自动出现。",
                                        "Connecting to the Mac… pending cards appear once connected.",
                                    )
                                },
                                danger = ui.phase == RemotePhase.HOST_OFFLINE ||
                                    ui.phase == RemotePhase.ERROR,
                                actionLabel = if (
                                    ui.phase == RemotePhase.UNPAIRED
                                ) {
                                    AppLang.bi(isEn, "去绑定", "Pair Mac")
                                } else {
                                    AppLang.bi(isEn, "立即重连", "Reconnect now")
                                },
                                onAction = {
                                    if (ui.phase == RemotePhase.UNPAIRED) {
                                        onOpenRemoteSettings()
                                    } else {
                                        controller.ensureConnected()
                                        refresh()
                                    }
                                },
                            )
                        }
                    }
                }

                if (ui.confirmations.isEmpty()) {
                    item {
                        Card(
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.surface,
                            ),
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth().border(
                                0.5.dp,
                                MaterialTheme.colorScheme.outlineVariant,
                                RoundedCornerShape(14.dp),
                            ),
                        ) {
                            Column(
                                modifier = Modifier.fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 28.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Icon(
                                    Icons.Default.VerifiedUser,
                                    contentDescription = null,
                                    modifier = Modifier.size(36.dp),
                                    tint = AtelierOnline,
                                )
                                Spacer(Modifier.height(10.dp))
                                Text(
                                    AppLang.bi(
                                        isEn,
                                        "没有待审批的确认卡",
                                        "No pending approvals",
                                    ),
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold,
                                )
                                Spacer(Modifier.height(6.dp))
                                Text(
                                    AppLang.bi(
                                        isEn,
                                        "成员任务需要你确认时，卡片会出现在这里并弹通知。" +
                                            "下拉可刷新；已审批的记录在下方折叠区。",
                                        "Cards needing your decision appear here with a " +
                                            "notification. Pull to refresh; history is below.",
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }

                items(ui.confirmations, key = { it.cardId }) { card ->
                    ApprovalCardItem(
                        card = card,
                        isEn = isEn,
                        nowMs = nowMs,
                        expanded = expandedCardId == card.cardId,
                        focused = focusCardId == card.cardId,
                        deciding = card.cardId in ui.decidingCardIds ||
                            card.cardId in submittingCardIds,
                        error = ui.approvalErrors[card.cardId],
                        lastAttempt = lastAttempt[card.cardId],
                        onToggleExpand = {
                            expandedCardId = if (expandedCardId == card.cardId) {
                                null
                            } else {
                                card.cardId
                            }
                        },
                        onOptionTap = { option -> onOptionTap(card, option) },
                        onRetry = { option -> onOptionTap(card, option) },
                        onIgnore = {
                            if (card.cardId !in ui.decidingCardIds &&
                                card.cardId !in submittingCardIds
                            ) {
                                onShowMessage(controller.ignoreConfirmation(card))
                            }
                        },
                    )
                }

                item {
                    Column {
                        Row(
                            modifier = Modifier.fillMaxWidth()
                                .clickable { historyExpanded = !historyExpanded }
                                .padding(vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                AppLang.bi(
                                    isEn,
                                    "已审批历史（${ui.approvalHistory.size}）",
                                    "Approval history (${ui.approvalHistory.size})",
                                ),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.weight(1f),
                            )
                            Icon(
                                if (historyExpanded) {
                                    Icons.Default.ExpandLess
                                } else {
                                    Icons.Default.ExpandMore
                                },
                                contentDescription = null,
                            )
                        }
                        if (historyExpanded) {
                            if (ui.approvalHistory.isEmpty()) {
                                Text(
                                    AppLang.bi(
                                        isEn,
                                        "暂无已审批记录（手机/Mac 审批、过期与手动忽略都会同步到这里）。",
                                        "No decided cards yet.",
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            } else {
                                ui.approvalHistory.forEach { h ->
                                    Column(
                                        modifier = Modifier.fillMaxWidth()
                                            .padding(vertical = 6.dp),
                                    ) {
                                        Text(
                                            listOf(
                                                h.member,
                                                remoteConfirmationKindLabel(h.kind, isEn),
                                                h.group,
                                                h.decisionLabel,
                                            ).filter { it.isNotBlank() }
                                                .joinToString(" · "),
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.SemiBold,
                                        )
                                        Text(
                                            buildString {
                                                if (h.atMs > 0) {
                                                    append(formatApprovalTime(h.atMs))
                                                    append(" · ")
                                                }
                                                append(
                                                    approvalHistorySourceLabel(
                                                        h.source, h.result, isEn,
                                                    ),
                                                )
                                                append(" · ")
                                                append(
                                                    when (h.result) {
                                                        "resumed" -> AppLang.bi(
                                                            isEn, "已继续原任务", "Resumed",
                                                        )
                                                        "waiting_again" -> AppLang.bi(
                                                            isEn, "又有新确认卡", "New card pending",
                                                        )
                                                        "error" -> AppLang.bi(
                                                            isEn, "恢复失败", "Resume failed",
                                                        )
                                                        "expired" -> AppLang.bi(
                                                            isEn,
                                                            "远程窗口已过期（Mac 仍可处理）",
                                                            "Remote window expired",
                                                        )
                                                        "manual_ignored" -> AppLang.bi(
                                                            isEn,
                                                            "仅本机移除，未发送决定",
                                                            "Removed on phone only",
                                                        )
                                                        "resolved" -> AppLang.bi(
                                                            isEn, "已处理", "Resolved",
                                                        )
                                                        else -> AppLang.bi(
                                                            isEn, "已受理", "Accepted",
                                                        )
                                                    },
                                                )
                                                if (h.summary.isNotBlank()) {
                                                    append(" · ")
                                                    append(h.summary.take(80))
                                                }
                                            },
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme
                                                .onSurfaceVariant,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    HorizontalDivider(thickness = 0.5.dp)
                                }
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                        Text(
                            AppLang.bi(
                                isEn,
                                "点「允许」/「拒绝」一次即提交（无二次确认），决定以本机" +
                                    "设备密钥签名回传 Mac 留痕（局域网下详情与决定端到端加密）；" +
                                    "执行中按钮禁用防连点。确认卡绝不自动批准，远程窗口" +
                                    "60 分钟超时后只能回 Mac 处理。右下角「忽略」仅把卡从" +
                                    "本机待批移除，不向 Mac 发送决定、不改变任务状态。",
                                "One tap on Allow/Deny submits immediately (no second " +
                                    "confirmation); decisions are signed by this device " +
                                    "and audited on the Mac; never auto-approved.",
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ConnectionStatusLine(
    phase: RemotePhase,
    transport: String,
    reconnectAttempt: Int,
    statusMessage: String?,
    lastConnectedAtMs: Long,
    isEn: Boolean,
) {
    val connected = phase == RemotePhase.CONNECTED
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            modifier = Modifier.size(8.dp).clip(CircleShape).background(
                when {
                    connected -> AtelierOnline
                    phase == RemotePhase.HOST_OFFLINE ||
                        phase == RemotePhase.ERROR -> AtelierDanger
                    else -> AtelierWarn
                },
            ),
        )
        Spacer(Modifier.width(6.dp))
        Text(
            text = buildString {
                append(
                    when {
                        connected -> AppLang.bi(
                            isEn,
                            "已连接 Mac · " +
                                if (transport == "lan") "局域网直连" else "加密中继",
                            "Connected to Mac",
                        )
                        phase == RemotePhase.RECONNECTING -> AppLang.bi(
                            isEn,
                            "已断开，自动重连第 $reconnectAttempt 次",
                            "Disconnected, reconnect attempt $reconnectAttempt",
                        )
                        phase == RemotePhase.HOST_OFFLINE -> AppLang.bi(
                            isEn, "Mac 离线", "Mac offline",
                        )
                        phase == RemotePhase.ERROR -> AppLang.bi(
                            isEn, "连接出错", "Connection error",
                        )
                        phase == RemotePhase.UNPAIRED -> AppLang.bi(
                            isEn, "未绑定 Mac", "No Mac paired",
                        )
                        else -> AppLang.bi(isEn, "连接中…", "Connecting…")
                    },
                )
                if (lastConnectedAtMs > 0) {
                    append(
                        AppLang.bi(
                            isEn,
                            " · 上次成功连接 ${formatApprovalTime(lastConnectedAtMs)}",
                            " · last connected ${formatApprovalTime(lastConnectedAtMs)}",
                        ),
                    )
                }
                if (!connected && !statusMessage.isNullOrBlank()) {
                    append(" · ")
                    append(statusMessage)
                }
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun Banner(
    text: String,
    danger: Boolean,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = if (danger) {
                AtelierDanger.copy(alpha = 0.08f)
            } else {
                AtelierWarn.copy(alpha = 0.10f)
            },
        ),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth().border(
            0.5.dp,
            if (danger) AtelierDanger else AtelierWarn,
            RoundedCornerShape(12.dp),
        ),
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.Top) {
                Icon(
                    Icons.Default.NotificationsActive,
                    contentDescription = null,
                    tint = if (danger) AtelierDanger else AtelierWarn,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text,
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
            }
            if (actionLabel != null && onAction != null) {
                Spacer(Modifier.height(8.dp))
                OutlinedButton(onClick = onAction) { Text(actionLabel) }
            }
        }
    }
}

@Composable
private fun ApprovalCardItem(
    card: RemoteConfirmation,
    isEn: Boolean,
    nowMs: Long,
    expanded: Boolean,
    focused: Boolean,
    deciding: Boolean,
    error: String?,
    lastAttempt: RemoteConfirmationOption?,
    onToggleExpand: () -> Unit,
    onOptionTap: (RemoteConfirmationOption) -> Unit,
    onRetry: (RemoteConfirmationOption) -> Unit,
    onIgnore: () -> Unit,
) {
    val expired = card.expired ||
        (card.expiresAtMs > 0 && nowMs > card.expiresAtMs)
    // 1.13.9 account-page DOM card: source-labelled, display-only.
    val accountPageOnly = !remoteConfirmationCanDecide(card)
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface,
        ),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth().border(
            if (focused) 1.5.dp else 0.5.dp,
            if (focused) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.outlineVariant
            },
            RoundedCornerShape(14.dp),
        ),
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth().clickable { onToggleExpand() },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        listOf(
                            card.member,
                            remoteConfirmationKindLabel(card.kind, isEn),
                            card.group,
                        ).filter { it.isNotBlank() }.joinToString(" · "),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        buildString {
                            append(approvalWaitingLabel(card.sinceMs, nowMs, isEn))
                            if (card.sinceMs > 0) {
                                append(" · ")
                                append(formatApprovalTime(card.sinceMs))
                            }
                            if (accountPageOnly) {
                                append(
                                    AppLang.bi(
                                        isEn,
                                        " · 账号页面 · 需回 Mac 处理",
                                        " · account page · decide on the Mac",
                                    ),
                                )
                            } else if (expired) {
                                append(
                                    AppLang.bi(
                                        isEn,
                                        " · 远程窗口已过期，请回 Mac",
                                        " · remote window expired",
                                    ),
                                )
                            } else if (card.expiresAtMs > 0) {
                                append(
                                    AppLang.bi(
                                        isEn,
                                        " · 可远程审批至 ${formatApprovalTime(card.expiresAtMs)}",
                                        " · decide by ${formatApprovalTime(card.expiresAtMs)}",
                                    ),
                                )
                            }
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (expired) {
                            AtelierDanger
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
                Icon(
                    if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                    contentDescription = AppLang.bi(isEn, "详情", "Details"),
                )
            }
            if (card.summary.isNotBlank()) {
                Spacer(Modifier.height(6.dp))
                Text(
                    card.summary,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = if (expanded) Int.MAX_VALUE else 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (expanded) {
                card.displayHint?.takeIf { it.isNotBlank() }?.let { hint ->
                    Spacer(Modifier.height(6.dp))
                    Text(
                        hint,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    if (accountPageOnly) {
                        AppLang.bi(
                            isEn,
                            "来源：账号页面" +
                                (if (card.group.isNotBlank()) {
                                    "「${card.group}」"
                                } else {
                                    ""
                                }) +
                                " · 账号 ${card.member}。此类卡没有协议 " +
                                "approvalId，手机仅显示、不能代批；请回 Mac " +
                                "打开该账号页面处理，不会自动批准。",
                            "Source: account page · ${card.member}. " +
                                "Display only on the phone; decide on the " +
                                "Mac account page. Never auto-approved.",
                        )
                    } else {
                        AppLang.bi(
                            isEn,
                            "来源：${remoteConfirmationKindLabel(card.kind, false)}" +
                                (if (card.group.isNotBlank()) "「${card.group}」" else "") +
                                " · 账号 ${card.member}。点下方选项一次即提交（无二次确认）；" +
                                "决定签名回传 Mac 并留痕。",
                            "Source: ${remoteConfirmationKindLabel(card.kind, true)}" +
                                " · ${card.member}. One tap submits; no second confirmation.",
                        )
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (!error.isNullOrBlank()) {
                Spacer(Modifier.height(10.dp))
                Box(
                    modifier = Modifier.fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(AtelierDanger.copy(alpha = 0.08f))
                        .padding(10.dp),
                ) {
                    Column {
                        Text(
                            AppLang.bi(
                                isEn,
                                "上次提交未生效：$error",
                                "Last attempt did not go through: $error",
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = AtelierDanger,
                            fontWeight = FontWeight.SemiBold,
                        )
                        if (lastAttempt != null) {
                            Spacer(Modifier.height(6.dp))
                            OutlinedButton(
                                onClick = { onRetry(lastAttempt) },
                                enabled = !deciding,
                            ) {
                                Text(
                                    AppLang.bi(
                                        isEn,
                                        "重试「${lastAttempt.label}」",
                                        "Retry ${lastAttempt.label}",
                                    ),
                                )
                            }
                        }
                    }
                }
            }
            if (accountPageOnly) {
                Spacer(Modifier.height(10.dp))
                if (card.options.isNotEmpty()) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        card.options.forEach { option ->
                            if (option.destructive) {
                                OutlinedButton(
                                    onClick = { onOptionTap(option) },
                                    enabled = false,
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text(option.label, color = AtelierDanger)
                                }
                            } else {
                                Button(
                                    onClick = { onOptionTap(option) },
                                    enabled = false,
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text(option.label)
                                }
                            }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                } else {
                    Button(
                        onClick = { },
                        enabled = false,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            AppLang.bi(
                                isEn,
                                "回 Mac 账号页审批",
                                "Decide on the Mac account page",
                            ),
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                }
                Text(
                    accountPageApprovalBlockedMessage(card.member, isEn),
                    style = MaterialTheme.typography.bodySmall,
                    color = AtelierWarn,
                    fontWeight = FontWeight.SemiBold,
                )
            } else if (card.options.isNotEmpty()) {
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    card.options.forEach { option ->
                        // Always tappable (except while this card is in
                        // flight): a blocked tap explains itself via
                        // toast instead of doing nothing. One tap
                        // submits, so allow (filled) and deny (red
                        // outline) are equal-width, clearly separated
                        // targets; the tapped one shows progress and
                        // both disable until the result lands.
                        val submittingThis = deciding &&
                            lastAttempt?.decision == option.decision
                        if (option.destructive) {
                            OutlinedButton(
                                onClick = { onOptionTap(option) },
                                enabled = !deciding,
                                modifier = Modifier.weight(1f),
                            ) {
                                if (submittingThis) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(16.dp),
                                        color = AtelierDanger,
                                    )
                                    Spacer(Modifier.width(6.dp))
                                }
                                Text(
                                    if (submittingThis) {
                                        AppLang.bi(isEn, "提交中…", "Sending…")
                                    } else {
                                        option.label
                                    },
                                    color = AtelierDanger,
                                )
                            }
                        } else {
                            Button(
                                onClick = { onOptionTap(option) },
                                enabled = !deciding,
                                modifier = Modifier.weight(1f),
                            ) {
                                if (submittingThis) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(16.dp),
                                        color = Color.White,
                                    )
                                    Spacer(Modifier.width(6.dp))
                                }
                                Text(
                                    if (submittingThis) {
                                        AppLang.bi(isEn, "提交中…", "Sending…")
                                    } else {
                                        option.label
                                    },
                                )
                            }
                        }
                    }
                }
            } else {
                Spacer(Modifier.height(8.dp))
                Text(
                    AppLang.bi(
                        isEn,
                        "这张卡没有可远程选择的选项，请回 Mac 处理。",
                        "No remote options on this card; handle it on the Mac.",
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = AtelierWarn,
                )
            }
            // 1.13.5 manual ignore: small grey secondary action, set
            // apart from allow/deny so it cannot be hit by mistake.
            // One tap removes the card from this phone's pending list
            // only — no decision is sent to the Mac.
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    AppLang.bi(
                        isEn,
                        "过期/同步未到时可手动清掉",
                        "Clear stale cards locally",
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                TextButton(
                    onClick = onIgnore,
                    enabled = !deciding,
                ) {
                    Text(
                        AppLang.bi(isEn, "忽略", "Ignore"),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

private fun formatApprovalTime(ms: Long): String =
    SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(ms))
