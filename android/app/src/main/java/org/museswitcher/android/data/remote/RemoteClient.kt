package org.museswitcher.android.data.remote

import android.content.Context
import android.util.Base64
import java.io.File
import java.security.MessageDigest
import android.content.Intent
import android.os.Build
import java.security.KeyPair
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.museswitcher.android.data.MuseJson
import org.museswitcher.android.data.PersistedAppState
import org.museswitcher.android.data.RemoteDispatchRecord
import org.museswitcher.android.data.RemoteDispatchReplyRecord
import org.museswitcher.android.data.LocalApprovalHistoryRecord
import org.museswitcher.android.data.RemoteLanPairingRecord
import org.museswitcher.android.data.RemotePairingRecord
import org.museswitcher.android.data.RemoteQueuedDispatch

enum class RemotePhase {
    /** No pairing stored (or pairing deleted). */
    UNPAIRED,
    /** Pairing: connecting to relay / waiting for Mac / awaiting SAS confirm. */
    PAIRING_CONNECTING,
    PAIRING_WAITING_HOST,
    PAIRING_AWAITING_CONFIRM,
    /** Bound: relay socket up, handshake not finished yet. */
    CONNECTING,
    /** Bound: relay reachable but Mac host offline (sleep/closed). */
    HOST_OFFLINE,
    /** Bound: session established, RPC available. */
    CONNECTED,
    /** Bound: socket dropped, backing off before reconnect. */
    RECONNECTING,
    /** Terminal error until the user acts (revoked, bad token, pair rejected…). */
    ERROR,
}

data class RemoteUiState(
    val phase: RemotePhase = RemotePhase.UNPAIRED,
    val hostOnline: Boolean? = null,
    /** 6-digit SAS shown during pairing for comparison with the Mac. */
    val sas: String? = null,
    val errorMessage: String? = null,
    val statusMessage: String? = null,
    val hostInfo: RemoteHostInfo? = null,
    val members: List<RemoteMember> = emptyList(),
    val groups: List<RemoteGroup> = emptyList(),
    val confirmations: List<RemoteConfirmation> = emptyList(),
    /** Already-decided cards (Mac audit), newest first. Never mixed
     *  into the pending list; shown collapsed on the approval page. */
    val approvalHistory: List<RemoteApprovalHistory> = emptyList(),
    /** Last decide failure per cardId, kept across reconnects so the
     *  approval page can show the reason and offer retry. */
    val approvalErrors: Map<String, String> = emptyMap(),
    /** Cards with a decide RPC in flight (button spinner state). */
    val decidingCardIds: Set<String> = emptySet(),
    /** Last time a bound/LAN session was established (0 = never). */
    val lastConnectedAtMs: Long = 0L,
    val refreshing: Boolean = false,
    val lastSyncAtMs: Long = 0L,
    val reconnectAttempt: Int = 0,
    // Remote-host UI (1.12.0): Mac accounts/groups/chat mirrored live.
    val accounts: List<RemoteAccount> = emptyList(),
    val groupChats: List<RemoteGroupChat> = emptyList(),
    val directChats: List<RemoteDirectChat> = emptyList(),
    val hostActiveAccountId: String? = null,
    val selectedAccountId: String? = null,
    val chat: RemoteChatState? = null,
    val threads: List<RemoteThreadItem> = emptyList(),
    val threadsLoading: Boolean = false,
    val selectedGroupId: String? = null,
    val groupDetail: RemoteGroupDetail? = null,
    val sendingChat: Boolean = false,
    val sendingGroup: Boolean = false,
    /** Active transport: "relay" (bound E2EE) or "lan" (direct HTTP). */
    val transport: String = "relay",
    /** LAN host base URL when transport == "lan" (for status display). */
    val lanHostUrl: String? = null,
    val hasRelayPairing: Boolean = false,
    val hasLanPairing: Boolean = false,
    /** 1.13.5 LAN approval: null = not probed, true = bound-device
     *  E2E session ready, false = this phone is not bound on that
     *  Mac (pair once via relay QR first). */
    val lanApprovalReady: Boolean? = null,
)

class RemoteException(message: String) : Exception(message)

/**
 * Bound-device remote session controller (docs/remote-relay.md §5–§7).
 *
 * Owns the relay WebSocket, pair/bound handshakes, e2ee2 framing, RPC
 * pending map, reconnect backoff, heartbeat/watchdog, the offline dispatch
 * queue and status reconciliation. All secrets stay in memory or Keystore:
 * the relay token is unwrapped only to build the Authorization header, the
 * room symmetric key is never held, and nothing secret is logged.
 *
 * Persistence goes through [readState]/[updateState] supplied by
 * MainActivity so remote records share the app's atomic state file.
 */
class RemoteController(
    private val appContext: Context,
    private val readState: () -> PersistedAppState,
    private val updateState: ((PersistedAppState) -> PersistedAppState) -> Unit,
    private val onConfirmationsPending: (List<RemoteConfirmation>) -> Unit = {},
    private val onConfirmationsResolved: (List<String>) -> Unit = {},
    /** 1.13.7: execute a verified Mac phone-logout command locally
     *  (clear synced cookies + WebView session). Returns true when
     *  done (including "not present locally") so the ack is sent. */
    private val onLoginSyncLogout: suspend (macAccountId: String, alias: String) -> Boolean =
        { _, _ -> false },
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(0, java.util.concurrent.TimeUnit.MILLISECONDS)
        .build()

    private val _state = MutableStateFlow(
        run {
            val stored = readState()
            val lanPreferred = stored.remoteTransport == "lan" &&
                stored.remoteLanPairing != null
            RemoteUiState(
                phase = if (stored.remotePairing != null ||
                    stored.remoteLanPairing != null
                ) {
                    RemotePhase.CONNECTING
                } else {
                    RemotePhase.UNPAIRED
                },
                transport = if (lanPreferred) "lan" else "relay",
                lanHostUrl = if (lanPreferred) {
                    stored.remoteLanPairing?.hostUrl
                } else {
                    null
                },
                hasRelayPairing = stored.remotePairing != null,
                hasLanPairing = stored.remoteLanPairing != null,
                approvalHistory = mergeApprovalHistory(
                    emptyList(),
                    stored.localApprovalHistory.map { it.toRemoteHistory() },
                ),
            )
        },
    )
    val state: StateFlow<RemoteUiState> = _state.asStateFlow()

    private enum class Mode { NONE, PAIRING, BOUND, LAN }

    private class Session(
        val keys: RemoteCrypto.SessionKeys,
        val roomId: String,
        val hostDeviceId: String,
        val establishedAtMs: Long,
    ) {
        val sendSeq = AtomicLong(0)
        @Volatile var lastRecvSeq: Long = 0
        @Volatile var decryptFailures: Int = 0
    }

    private class Handshake(
        val ephKeyPair: KeyPair,
        val ephPub: String,
        val nonceC: String,
        val helloId: String,
    )

    @Volatile private var mode: Mode = Mode.NONE
    @Volatile private var webSocket: WebSocket? = null
    @Volatile private var socketOpen: Boolean = false
    @Volatile private var userWantsConnection: Boolean = false
    @Volatile private var terminalError: Boolean = false
    @Volatile private var session: Session? = null
    @Volatile private var handshake: Handshake? = null
    @Volatile private var waitingForHost: Boolean = false
    @Volatile private var lastFrameAtMs: Long = 0L
    @Volatile private var reconnectAttempt: Int = 0

    // Pairing context (memory only; pt/manual code never persisted).
    @Volatile private var pairPayload: PairPayload? = null
    @Volatile private var manualRelayUrl: String? = null
    @Volatile private var manualRoomId: String? = null
    @Volatile private var manualCode: String? = null
    @Volatile private var pairingHostIdPub: String? = null
    @Volatile private var pairingHostName: String = ""

    // LAN direct session (memory only; token persisted Keystore-wrapped
    // in remoteLanPairing, separate from the relay binding).
    private class LanSession(val hostUrl: String, val token: String) {
        // 1.13.5 bound-device E2E session for approvals (null until
        // the signed LAN handshake succeeds).
        @Volatile var boundKeys: RemoteCrypto.SessionKeys? = null
        @Volatile var boundHostDeviceId: String? = null
        @Volatile var boundHostIdPub: String? = null
        @Volatile var boundEstablishedAtMs: Long = 0L
        val boundSendSeq = AtomicLong(0)
        @Volatile var boundLastRecvSeq: Long = 0
        @Volatile var boundHandshakeFailedAtMs: Long = 0L
    }
    @Volatile private var lanSession: LanSession? = null
    @Volatile private var lanConnecting: Boolean = false
    private val lanClient = OkHttpClient.Builder()
        .connectTimeout(6, java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(35, java.util.concurrent.TimeUnit.SECONDS)
        .writeTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
        .build()

    private val pendingRpc = ConcurrentHashMap<String, CompletableDeferred<JsonObject>>()
    private var heartbeatJob: Job? = null
    private var reconnectJob: Job? = null
    private var backgroundGraceJob: Job? = null
    private var pollJob: Job? = null
    private var chatPollJob: Job? = null
    private var groupPollJob: Job? = null
    private var snapshotRefreshJob: Job? = null
    @Volatile private var lastSnapshotAtMs: Long = 0L
    private val lastStatusFetchAt = ConcurrentHashMap<String, Long>()

    val isPaired: Boolean
        get() = readState().remotePairing != null ||
            readState().remoteLanPairing != null
    val hasRelayPairing: Boolean get() = readState().remotePairing != null
    val hasLanPairing: Boolean get() = readState().remoteLanPairing != null
    val isConnected: Boolean get() = _state.value.phase == RemotePhase.CONNECTED

    // ---- public entry points ------------------------------------------------

    /** Enter remote screen / app foreground: connect if paired.
     *  Transport preference decides LAN direct vs bound relay; the
     *  relay binding is never touched by LAN use and vice versa. */
    fun ensureConnected() {
        backgroundGraceJob?.cancel()
        backgroundGraceJob = null
        if (!isPaired) {
            if (mode != Mode.PAIRING) {
                _state.update { it.copy(phase = RemotePhase.UNPAIRED) }
            }
            return
        }
        userWantsConnection = true
        if (terminalError) return
        val stored = readState()
        if (mode == Mode.LAN) {
            if (lanSession == null && !lanConnecting) {
                stored.remoteLanPairing?.let { connectStoredLan(it) }
            }
            return
        }
        if (stored.remoteTransport == "lan" && stored.remoteLanPairing != null &&
            mode != Mode.PAIRING
        ) {
            connectStoredLan(stored.remoteLanPairing)
            return
        }
        if (stored.remotePairing == null) {
            // LAN-only pairing but preference was reset: use LAN.
            stored.remoteLanPairing?.let { connectStoredLan(it) }
            return
        }
        if (webSocket == null && reconnectJob?.isActive != true) {
            mode = Mode.BOUND
            connect()
        }
        updateForegroundService()
    }

    /** App backgrounded: drop the socket unless keep-alive is enabled. */
    fun onAppBackground() {
        if (mode == Mode.LAN) return // stateless HTTP; nothing to drop
        if (readState().remoteKeepAlive && isPaired) {
            userWantsConnection = true
            if (webSocket == null && !terminalError && hasRelayPairing) {
                mode = Mode.BOUND
                connect()
            }
            updateForegroundService()
            return
        }
        if (mode == Mode.PAIRING) return // don't kill an in-flight pairing
        // 1.13.1: keep the socket for a 90s grace window after
        // backgrounding (keep-alive off). Switching to another app and
        // back — or tapping an approval notification — used to tear the
        // session down every time, which read as "一直在重连" and could
        // drop a decide RPC mid-flight. After the grace window the
        // socket drops as before; keep-alive still means indefinite.
        if (backgroundGraceJob?.isActive == true) return
        backgroundGraceJob = scope.launch {
            delay(90_000)
            backgroundGraceJob = null
            if (readState().remoteKeepAlive) return@launch
            userWantsConnection = false
            disconnectSocket()
            if (isPaired && !terminalError) {
                _state.update {
                    it.copy(phase = RemotePhase.CONNECTING, hostOnline = null)
                }
            }
            updateForegroundService()
        }
    }

    fun startPairing(payload: PairPayload) {
        disconnectSocket()
        terminalError = false
        mode = Mode.PAIRING
        pairPayload = payload
        manualRelayUrl = null
        manualRoomId = null
        manualCode = null
        pairingHostIdPub = null
        userWantsConnection = true
        _state.update {
            it.copy(
                phase = RemotePhase.PAIRING_CONNECTING, sas = null,
                errorMessage = null, hostOnline = null,
                statusMessage = "正在连接中继…",
                transport = "relay", lanHostUrl = null,
            )
        }
        lanSession = null
        connect()
    }

    fun startManualPairing(relayUrl: String, roomId: String, code: String) {
        disconnectSocket()
        terminalError = false
        mode = Mode.PAIRING
        pairPayload = null
        manualRelayUrl = RemotePairing.normalizeRelayUrl(relayUrl)
        manualRoomId = roomId.trim()
        manualCode = RemoteCrypto.normalizeManualCode(code)
        pairingHostIdPub = null
        userWantsConnection = true
        _state.update {
            it.copy(
                phase = RemotePhase.PAIRING_CONNECTING, sas = null,
                errorMessage = null, hostOnline = null,
                statusMessage = "正在连接中继…",
                transport = "relay", lanHostUrl = null,
            )
        }
        lanSession = null
        connect()
    }

    /**
     * LAN direct pairing/connect from the Mac 局域网直连 QR. Probes
     * /api/health first, then an authenticated hostInfo RPC, so every
     * failure mode (unreachable / wrong token / not MuseMux) gets a
     * specific, actionable message instead of silence. On success the
     * LAN record is stored separately; any relay binding stays intact.
     */
    fun startLanPairing(payload: LanPairPayload) {
        disconnectSocket()
        terminalError = false
        mode = Mode.LAN
        lanSession = null
        userWantsConnection = true
        _state.update {
            it.copy(
                phase = RemotePhase.CONNECTING, sas = null,
                errorMessage = null, hostOnline = null,
                transport = "lan", lanHostUrl = payload.hostUrl,
                statusMessage = "已识别局域网配对码，正在连接 ${payload.hostUrl} …",
            )
        }
        scope.launch { connectLan(payload.hostUrl, payload.token, persist = true) }
    }

    private fun connectStoredLan(record: RemoteLanPairingRecord) {
        val token = RemoteIdentity.unwrapSecret(record.wrapIv, record.wrappedToken)
        if (token == null) {
            mode = Mode.LAN
            _state.update {
                it.copy(
                    phase = RemotePhase.ERROR, transport = "lan",
                    lanHostUrl = record.hostUrl,
                    errorMessage = "本机保存的局域网配对凭据无法解密，请重新扫 Mac「局域网直连」二维码",
                    statusMessage = null,
                )
            }
            terminalError = true
            return
        }
        disconnectSocket()
        terminalError = false
        mode = Mode.LAN
        lanSession = null
        userWantsConnection = true
        _state.update {
            it.copy(
                phase = RemotePhase.CONNECTING, errorMessage = null,
                transport = "lan", lanHostUrl = record.hostUrl,
                statusMessage = "正在局域网直连 ${record.hostUrl} …",
            )
        }
        scope.launch { connectLan(record.hostUrl, token, persist = false) }
    }

    private suspend fun connectLan(hostUrl: String, token: String, persist: Boolean) {
        if (lanConnecting) return
        lanConnecting = true
        try {
            // 1) Reachability: unauthenticated health probe.
            val health = try {
                withContext(Dispatchers.IO) {
                    lanClient.newCall(
                        Request.Builder().url("$hostUrl/api/health").get().build(),
                    ).execute().use { resp ->
                        resp.code to (resp.body?.string() ?: "")
                    }
                }
            } catch (e: Exception) {
                throw RemoteException(lanUnreachableMessage(hostUrl, e))
            }
            if (health.first != 200 || !health.second.contains("muse-switcher-lan")) {
                throw RemoteException(
                    "连上了 $hostUrl，但对方不是 MuseMux 局域网服务" +
                        "（HTTP ${health.first}）。请确认扫的是 Mac「局域网直连」二维码，" +
                        "且 Mac 上 MuseMux 已开启手机互联",
                )
            }
            _state.update {
                it.copy(statusMessage = "已连上 Mac，正在校验配对令牌…")
            }
            // 2) Authenticated probe with the scanned token.
            val probe = LanSession(hostUrl, token)
            val info = rpcLan(probe, "relay.hostInfo", JsonObject(emptyMap()))
            lanSession = probe
            val hostName = info.str("hostName") ?: ""
            val now = System.currentTimeMillis()
            if (persist) {
                val (wrapIv, wrapped) = try {
                    RemoteIdentity.wrapSecret(token)
                } catch (e: Exception) {
                    throw RemoteException(
                        "局域网已连通，但无法安全保存配对凭据：${e.message ?: "Keystore 错误"}",
                    )
                }
                updateState { state ->
                    state.copy(
                        remoteLanPairing = RemoteLanPairingRecord(
                            hostUrl = hostUrl, hostName = hostName,
                            wrappedToken = wrapped, wrapIv = wrapIv,
                            pairedAtMs = state.remoteLanPairing?.pairedAtMs
                                ?.takeIf { it > 0 } ?: now,
                            lastConnectedAtMs = now,
                        ),
                        remoteTransport = "lan",
                    )
                }
            } else {
                updateState { state ->
                    val rec = state.remoteLanPairing
                    if (rec != null) {
                        state.copy(
                            remoteLanPairing = rec.copy(
                                hostName = hostName.ifBlank { rec.hostName },
                                lastConnectedAtMs = now,
                            ),
                            remoteTransport = "lan",
                        )
                    } else {
                        state
                    }
                }
            }
            _state.update {
                it.copy(
                    phase = RemotePhase.CONNECTED, hostOnline = true,
                    lastConnectedAtMs = now,
                    errorMessage = null, transport = "lan",
                    lanHostUrl = hostUrl,
                    hasLanPairing = true,
                    hasRelayPairing = hasRelayPairing,
                    statusMessage = "局域网直连成功${if (hostName.isNotBlank()) " · $hostName" else ""}（$hostUrl）",
                    hostInfo = RemoteHostInfo(
                        hostName = hostName,
                        appVersion = info.str("appVersion") ?: "",
                        protocol = info.int("protocol") ?: 2,
                        capabilities = info.strList("capabilities"),
                        remoteApprovalAllowed =
                            info.bool("remoteApprovalAllowed") ?: false,
                    ),
                )
            }
            scope.launch {
                refreshAll()
                if (_state.value.selectedAccountId != null &&
                    _state.value.selectedGroupId == null
                ) {
                    refreshChat()
                    startChatPolling()
                }
                if (_state.value.selectedGroupId != null) {
                    refreshGroupDetail()
                    startGroupPolling()
                }
                flushQueue()
                checkLoginSyncCommands()
                startStatusPolling()
            }
        } catch (e: Exception) {
            lanSession = null
            terminalError = true
            val relayHint = if (hasRelayPairing) {
                "。公网加密中继绑定仍保留，可在远程设置里切回中继"
            } else {
                ""
            }
            _state.update {
                it.copy(
                    phase = RemotePhase.ERROR, hostOnline = false,
                    transport = "lan", lanHostUrl = hostUrl,
                    errorMessage = (e.message ?: "局域网连接失败") + relayHint,
                    statusMessage = null,
                )
            }
        } finally {
            lanConnecting = false
        }
    }

    private fun lanUnreachableMessage(hostUrl: String, e: Exception): String {
        val detail = e.message ?: e.javaClass.simpleName
        val cause = when {
            detail.contains("timeout", ignoreCase = true) ||
                detail.contains("timed out", ignoreCase = true) ->
                "连接超时"
            detail.contains("refused", ignoreCase = true) ->
                "连接被拒绝（Mac 局域网服务可能未开启或端口不对）"
            detail.contains("Unable to resolve", ignoreCase = true) ->
                "无法解析主机地址"
            else -> "无法连接（$detail）"
        }
        return "局域网直连失败：$cause，目标 $hostUrl。" +
            "请确认：①手机与 Mac 在同一 Wi-Fi（或同一 Tailscale 网络）；" +
            "②Mac 上 MuseMux 已开启「手机互联」且局域网服务运行中；" +
            "③二维码里的 IP 是当前局域网地址（换网络后请在 Mac 上重新显示二维码）；" +
            "④Mac 防火墙允许 MuseMux 接入连接（系统设置 → 网络 → 防火墙）"
    }

    /** Switch back to the bound relay transport (binding untouched). */
    fun switchToRelay() {
        if (!hasRelayPairing) return
        updateState { it.copy(remoteTransport = "relay") }
        lanSession = null
        mode = Mode.BOUND
        terminalError = false
        userWantsConnection = true
        _state.update {
            it.copy(
                phase = RemotePhase.CONNECTING, transport = "relay",
                lanHostUrl = null, errorMessage = null,
                statusMessage = "正在切回公网加密中继…",
            )
        }
        disconnectSocket()
        connect()
        updateForegroundService()
    }

    /** Switch to the stored LAN direct transport. */
    fun switchToLan() {
        val record = readState().remoteLanPairing ?: return
        updateState { it.copy(remoteTransport = "lan") }
        connectStoredLan(record)
    }

    fun cancelPairing() {
        if (mode != Mode.PAIRING) return
        mode = Mode.NONE
        pairPayload = null
        manualCode = null
        userWantsConnection = false
        disconnectSocket()
        _state.update {
            it.copy(
                phase = if (isPaired) RemotePhase.CONNECTING else RemotePhase.UNPAIRED,
                sas = null, statusMessage = null, errorMessage = null,
            )
        }
        if (isPaired) ensureConnected()
    }

    /** Forget this Mac: erase relay + LAN tokens (identity kept). */
    fun deletePairing() {
        mode = Mode.NONE
        userWantsConnection = false
        terminalError = false
        pairPayload = null
        manualCode = null
        lanSession = null
        disconnectSocket()
        RemoteIdentity.clearPairingSecrets()
        updateState {
            it.copy(
                remotePairing = null, remoteLanPairing = null,
                remoteTransport = "relay",
                remoteQueue = emptyList(), remoteKeepAlive = false,
            )
        }
        _state.value = RemoteUiState(phase = RemotePhase.UNPAIRED)
        updateForegroundService()
    }

    fun setKeepAlive(enabled: Boolean) {
        updateState { it.copy(remoteKeepAlive = enabled) }
        if (enabled) ensureConnected() else updateForegroundService()
    }

    /** Retry after a terminal error (user action). */
    fun retry() {
        terminalError = false
        reconnectAttempt = 0
        when {
            mode == Mode.PAIRING && pairPayload != null -> startPairing(pairPayload!!)
            mode == Mode.PAIRING && manualCode != null ->
                startManualPairing(manualRelayUrl ?: DEFAULT_RELAY_URL, manualRoomId ?: "", manualCode!!)
            mode == Mode.LAN && hasLanPairing ->
                readState().remoteLanPairing?.let { connectStoredLan(it) }
            hasRelayPairing -> {
                mode = Mode.BOUND
                userWantsConnection = true
                disconnectSocket()
                connect()
            }
            hasLanPairing ->
                readState().remoteLanPairing?.let { connectStoredLan(it) }
        }
    }

    // ---- connection lifecycle -------------------------------------------------

    private fun relayTarget(): Triple<String, String, String?>? {
        // (relayUrl, roomId, bearerToken?)
        return when (mode) {
            Mode.PAIRING -> {
                val payload = pairPayload
                if (payload != null) {
                    Triple(payload.relayUrl, payload.roomId, null)
                } else if (manualRelayUrl != null && manualRoomId != null) {
                    Triple(manualRelayUrl!!, manualRoomId!!, null)
                } else {
                    null
                }
            }
            Mode.BOUND -> {
                val pairing = readState().remotePairing ?: return null
                val token = RemoteIdentity.unwrapSecret(pairing.wrapIv, pairing.wrappedToken)
                    ?: run {
                        failTerminal("本机保存的配对凭据无法解密，请删除配对后重新配对")
                        return null
                    }
                Triple(pairing.relayUrl, pairing.roomId, token)
            }
            Mode.LAN, Mode.NONE -> null
        }
    }

    private fun connect() {
        val target = relayTarget() ?: return
        val (relayUrl, roomId, token) = target
        val identity = try {
            RemoteIdentity.identity()
        } catch (e: Exception) {
            failTerminal("无法创建本机设备身份密钥：${e.message ?: "Keystore 错误"}")
            return
        }
        val url = RemotePairing.webSocketUrl(relayUrl, roomId, identity.deviceId)
        val request = Request.Builder().url(url).apply {
            if (token != null) header("Authorization", "Bearer $token")
        }.build()
        session = null
        handshake = null
        waitingForHost = false
        socketOpen = false
        _state.update {
            it.copy(
                phase = when {
                    mode == Mode.PAIRING -> RemotePhase.PAIRING_CONNECTING
                    reconnectAttempt > 0 -> RemotePhase.RECONNECTING
                    else -> RemotePhase.CONNECTING
                },
                reconnectAttempt = reconnectAttempt,
                errorMessage = null,
            )
        }
        webSocket = httpClient.newWebSocket(request, listener)
    }

    private fun disconnectSocket() {
        reconnectJob?.cancel()
        reconnectJob = null
        heartbeatJob?.cancel()
        heartbeatJob = null
        pollJob?.cancel()
        pollJob = null
        val ws = webSocket
        webSocket = null
        socketOpen = false
        session = null
        handshake = null
        waitingForHost = false
        failAllPending("连接已断开")
        runCatching { ws?.close(1000, "client closing") }
    }

    private fun scheduleReconnect(reason: String, minDelaySec: Long = 0L) {
        if (mode != Mode.BOUND || !userWantsConnection || terminalError) return
        if (reconnectJob?.isActive == true) return
        reconnectAttempt += 1
        // Exponential backoff 1/2/4/8/16/30s cap + jitter; a same-device
        // replacement (4001, e.g. a second app instance) starts slower
        // so two instances cannot kick each other in a tight loop.
        val baseSec = maxOf(
            minDelaySec,
            minOf(30L, 1L shl minOf(reconnectAttempt - 1, 5)),
        )
        val jitterMs = (0..1000).random().toLong()
        _state.update {
            it.copy(
                phase = RemotePhase.RECONNECTING,
                reconnectAttempt = reconnectAttempt,
                statusMessage = "$reason，${baseSec} 秒后重连（第 $reconnectAttempt 次）",
            )
        }
        reconnectJob = scope.launch {
            delay(baseSec * 1000 + jitterMs)
            reconnectJob = null
            if (mode == Mode.BOUND && userWantsConnection && !terminalError && webSocket == null) {
                connect()
            }
        }
    }

    private fun failTerminal(message: String) {
        terminalError = true
        disconnectSocket()
        _state.update {
            it.copy(
                phase = RemotePhase.ERROR, errorMessage = message,
                statusMessage = null, sas = null,
            )
        }
        updateForegroundService()
    }

    private fun startHeartbeat() {
        heartbeatJob?.cancel()
        lastFrameAtMs = System.currentTimeMillis()
        heartbeatJob = scope.launch {
            while (true) {
                delay(15_000)
                val ws = webSocket ?: break
                if (!socketOpen) continue
                runCatching { ws.send("""{"type":"ping"}""") }
                // Watchdog: no frame (pong/presence/data) for 50s = dead
                // link. 34s was tight enough that a mobile network
                // handover / brief stall killed a healthy session and
                // forced a visible reconnect; ping stays every 15s.
                if (System.currentTimeMillis() - lastFrameAtMs > 50_000) {
                    handleSocketDead("连接超时无响应")
                    break
                }
                // Session lifetime cap: re-handshake after 1h (§5.3).
                val current = session
                if (current != null &&
                    System.currentTimeMillis() - current.establishedAtMs > 3_600_000
                ) {
                    handleSocketDead("会话到期，重新握手")
                    break
                }
            }
        }
    }

    private fun handleSocketDead(reason: String) {
        val wasPairing = mode == Mode.PAIRING
        disconnectSocket()
        if (wasPairing) {
            failTerminal("$reason，配对未完成，请在 Mac 上重新生成二维码后重试")
        } else {
            scheduleReconnect(reason)
        }
    }

    private val listener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (webSocket !== this@RemoteController.webSocket) return
            socketOpen = true
            lastFrameAtMs = System.currentTimeMillis()
            startHeartbeat()
            sendHello()
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (webSocket !== this@RemoteController.webSocket) return
            lastFrameAtMs = System.currentTimeMillis()
            val frame = try {
                MuseJson.parseToJsonElement(text).jsonObject
            } catch (_: Exception) {
                return
            }
            when (frame.str("type")) {
                "presence" -> onPresence(frame.bool("hostOnline"))
                "pong" -> onPresence(frame.bool("hostOnline"), fromPong = true)
                "pair" -> onPairFrame(frame)
                "e2ee2" -> onE2ee2Frame(frame)
                "error" -> onRelayError(frame)
                else -> Unit // relay-ack etc. are host-only; ignore
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            runCatching { webSocket.close(1000, null) }
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            if (webSocket !== this@RemoteController.webSocket) return
            onSocketGone(code, reason)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (webSocket !== this@RemoteController.webSocket) return
            val httpCode = response?.code
            when {
                httpCode == 403 && mode == Mode.BOUND ->
                    failTerminal("中继拒绝了本机凭据（可能已在 Mac 上撤销或轮换），请删除配对后重新配对")
                httpCode == 429 && mode == Mode.PAIRING ->
                    failTerminal("中继配对通道已满（同时配对的设备过多），稍后再试")
                httpCode == 400 ->
                    failTerminal("中继拒绝连接（房间号不合法），请核对配对信息")
                mode == Mode.PAIRING ->
                    failTerminal("无法连接中继：${t.message ?: "网络错误"}。请检查网络后重试")
                else -> {
                    this@RemoteController.webSocket = null
                    socketOpen = false
                    session = null
                    failAllPending("连接已断开")
                    scheduleReconnect(
                        if (httpCode != null) "中继连接失败（HTTP $httpCode）"
                        else "网络连接中断",
                    )
                }
            }
        }
    }

    private fun onSocketGone(code: Int, reason: String) {
        webSocket = null
        socketOpen = false
        session = null
        handshake = null
        heartbeatJob?.cancel()
        pollJob?.cancel()
        failAllPending("连接已断开")
        when {
            terminalError || !userWantsConnection || mode == Mode.NONE -> Unit
            code == 4003 -> failTerminal("已被 Mac 撤销绑定。如需继续使用，请删除配对后重新配对")
            code == 4001 -> scheduleReconnect(
                "连接被同一设备的新连接替换（如另一个 MuseMux 实例在运行）",
                minDelaySec = 5L,
            )
            code == 4008 && mode == Mode.PAIRING ->
                failTerminal("配对超时（180 秒），请在 Mac 上重新生成二维码")
            mode == Mode.PAIRING ->
                failTerminal("配对连接已断开（$code），请重新生成二维码后重试")
            else -> scheduleReconnect("连接已断开")
        }
        updateForegroundService()
    }

    private fun onPresence(hostOnline: Boolean?, fromPong: Boolean = false) {
        if (hostOnline == null) return
        _state.update { it.copy(hostOnline = hostOnline) }
        if (hostOnline) {
            if (waitingForHost && session == null) {
                waitingForHost = false
                sendHello()
            }
        } else if (!fromPong) {
            // Host went away: its session keys are gone. Keep the relay
            // socket, fail in-flight RPCs, re-handshake when it returns.
            if (session != null) {
                session = null
                failAllPending("电脑已离线")
                pollJob?.cancel()
            }
            if (mode == Mode.PAIRING && _state.value.phase != RemotePhase.PAIRING_AWAITING_CONFIRM) {
                waitingForHost = true
                _state.update {
                    it.copy(
                        phase = RemotePhase.PAIRING_WAITING_HOST,
                        statusMessage = "已连上中继，等待 Mac 上线…请确认 Mac 已开启远程中继",
                    )
                }
            } else if (mode == Mode.BOUND) {
                waitingForHost = true
                _state.update {
                    it.copy(
                        phase = RemotePhase.HOST_OFFLINE,
                        statusMessage = "电脑离线（睡眠或未开启中继），任务将排队，上线后自动发送",
                    )
                }
            }
        }
    }

    private fun onRelayError(frame: JsonObject) {
        val message = frame.str("message") ?: return
        val id = frame.str("id")
        when (message) {
            "host_offline" -> {
                _state.update { it.copy(hostOnline = false) }
                val hs = handshake
                if (hs != null && id == hs.helloId && session == null) {
                    waitingForHost = true
                    handshake = null
                    _state.update {
                        it.copy(
                            phase = if (mode == Mode.PAIRING) {
                                RemotePhase.PAIRING_WAITING_HOST
                            } else {
                                RemotePhase.HOST_OFFLINE
                            },
                            statusMessage = if (mode == Mode.PAIRING) {
                                "已连上中继，等待 Mac 上线…请确认 Mac 已开启远程中继"
                            } else {
                                "电脑离线（睡眠或未开启中继），任务将排队，上线后自动发送"
                            },
                        )
                    }
                } else if (id != null) {
                    pendingRpc.remove(id)?.completeExceptionally(
                        RemoteException("电脑离线"),
                    )
                }
            }
            "kicked" -> failTerminal("已被 Mac 撤销绑定。如需继续使用，请删除配对后重新配对")
            "pairing_timeout" ->
                failTerminal("配对超时（180 秒），请在 Mac 上重新生成二维码")
            "unpaired_forbidden" ->
                failTerminal("本机尚未完成绑定，中继拒绝了数据帧。请重新配对")
            "rate_limited" -> {
                if (id != null) {
                    pendingRpc.remove(id)?.completeExceptionally(
                        RemoteException("请求过于频繁，请稍后再试"),
                    )
                }
            }
            "peer_offline", "frame_too_large", "bad_frame", "forbidden" -> {
                if (id != null) {
                    pendingRpc.remove(id)?.completeExceptionally(
                        RemoteException("中继拒绝了请求（$message）"),
                    )
                }
            }
            else -> Unit
        }
    }

    // ---- handshake (§5.2 / §5.3 / §6.3) ----------------------------------------

    private fun currentRoomId(): String? = when (mode) {
        Mode.PAIRING -> pairPayload?.roomId ?: manualRoomId
        Mode.BOUND -> readState().remotePairing?.roomId
        Mode.LAN, Mode.NONE -> null
    }

    private fun sendHello() {
        val ws = webSocket ?: return
        if (!socketOpen) return
        val roomId = currentRoomId() ?: return
        val identity = try {
            RemoteIdentity.identity()
        } catch (e: Exception) {
            failTerminal("无法读取本机设备身份密钥：${e.message ?: "Keystore 错误"}")
            return
        }
        val ephKeyPair = RemoteCrypto.generateEphemeralKeyPair()
        val ephPub = RemoteCrypto.b64UrlEncode(RemoteCrypto.ephPubX963(ephKeyPair.public))
        val nonceC = RemoteCrypto.b64UrlEncode(RemoteCrypto.randomBytes(16))
        val ts = System.currentTimeMillis()
        val helloId = "m_" + UUID.randomUUID().toString().replace("-", "").take(20)
        val signText = RemoteCrypto.helloSignText(
            roomId, identity.deviceId, identity.idPub, ephPub, nonceC, ts,
        )
        val signature = try {
            RemoteCrypto.b64UrlEncode(RemoteCrypto.sign(identity.privateKey, signText))
        } catch (e: Exception) {
            failTerminal("本机身份签名失败：${e.message ?: "Keystore 错误"}")
            return
        }
        handshake = Handshake(ephKeyPair, ephPub, nonceC, helloId)
        val frame = buildJsonObject {
            put("v", 2)
            put("type", "pair")
            put("id", helloId)
            put("phase", if (mode == Mode.PAIRING) "hello" else "hs.hello")
            put("deviceId", identity.deviceId)
            put("deviceName", RemoteIdentity.deviceName())
            put("platform", "android")
            put("idPub", identity.idPub)
            put("ephPub", ephPub)
            put("nonceC", nonceC)
            if (mode == Mode.PAIRING) {
                val payload = pairPayload
                if (payload != null) {
                    val ptBytes = RemoteCrypto.b64UrlDecode(payload.pairToken)
                    put(
                        "ptMac",
                        RemoteCrypto.pairTokenMac(
                            ptBytes, roomId, identity.deviceId, ephPub, nonceC,
                        ),
                    )
                } else if (manualCode != null) {
                    put("manualCode", manualCode!!)
                }
            }
            put("ts", ts)
            put("sig", signature)
        }
        ws.send(frame.toString())
        _state.update {
            it.copy(
                phase = if (mode == Mode.PAIRING) {
                    RemotePhase.PAIRING_CONNECTING
                } else {
                    RemotePhase.CONNECTING
                },
                statusMessage = if (mode == Mode.PAIRING) {
                    "已向 Mac 发起配对，等待响应…"
                } else {
                    "正在与 Mac 建立加密会话…"
                },
            )
        }
    }

    private fun onPairFrame(frame: JsonObject) {
        when (frame.str("phase")) {
            "welcome", "hs.welcome" -> onWelcome(frame)
            "error" -> {
                val code = frame.str("code") ?: "unknown"
                val message = frame.str("message")
                failTerminal(pairErrorMessage(code, message))
            }
            else -> Unit
        }
    }

    private fun pairErrorMessage(code: String, message: String?): String = when (code) {
        "pair_expired" -> "配对码已过期，请在 Mac 上重新生成二维码"
        "pair_attempts_exceeded" -> "配对尝试次数过多，配对码已作废，请重新生成二维码"
        "pair_bad_proof" -> "配对校验失败（二维码或短码不正确），请重新生成后重试"
        "pair_rejected" -> "Mac 上拒绝了本次绑定"
        "device_revoked" -> "本机绑定已被 Mac 撤销，请删除配对后重新配对"
        "identity_mismatch" -> "本机身份与 Mac 登记不一致，请删除配对后重新配对"
        "clock_skew" -> "手机与 Mac 时间相差过大，请校准系统时间后重试"
        else -> message?.takeIf { it.isNotBlank() } ?: "配对失败（$code）"
    }

    private fun onWelcome(frame: JsonObject) {
        val hs = handshake ?: return
        val roomId = currentRoomId() ?: return
        val identity = try {
            RemoteIdentity.identity()
        } catch (_: Exception) {
            return
        }
        val hostDeviceId = frame.str("hostDeviceId")
        val hostIdPub = frame.str("hostIdPub")
        val ephPubH = frame.str("ephPub")
        val nonceH = frame.str("nonceH")
        val ts = frame.long("ts")
        val sig = frame.str("sig")
        if (hostDeviceId == null || hostIdPub == null || ephPubH == null ||
            nonceH == null || ts == null || sig == null
        ) {
            failTerminal("Mac 握手响应不完整，请重试")
            return
        }
        if (kotlin.math.abs(System.currentTimeMillis() - ts) > 90_000) {
            failTerminal("手机与 Mac 时间相差过大，请校准系统时间后重试")
            return
        }
        // Pin checks: payload host id + fingerprint, or the stored pairing.
        when (mode) {
            Mode.PAIRING -> {
                val payload = pairPayload
                if (payload != null) {
                    if (hostDeviceId != payload.hostDeviceId) {
                        failTerminal("响应主机与二维码不一致，已中止配对")
                        return
                    }
                    val fp = try {
                        RemoteCrypto.hostFingerprint(RemoteCrypto.b64UrlDecode(hostIdPub))
                    } catch (_: Exception) {
                        ""
                    }
                    if (fp != payload.hostFingerprint) {
                        failTerminal("Mac 身份指纹与二维码不一致，已中止配对（可能存在中间人）")
                        return
                    }
                }
            }
            Mode.BOUND -> {
                val pairing = readState().remotePairing ?: return
                if (hostDeviceId != pairing.hostDeviceId || hostIdPub != pairing.hostIdPub) {
                    failTerminal("Mac 身份与已绑定记录不一致，已中止连接")
                    return
                }
            }
            Mode.LAN, Mode.NONE -> return
        }
        val hostPublicKey = try {
            RemoteCrypto.publicKeyFromSpki(RemoteCrypto.b64UrlDecode(hostIdPub))
        } catch (_: Exception) {
            failTerminal("Mac 身份公钥不合法，已中止")
            return
        }
        if (RemoteCrypto.deviceIdFor(RemoteCrypto.b64UrlDecode(hostIdPub)) != hostDeviceId) {
            failTerminal("Mac 主机标识与公钥不匹配，已中止")
            return
        }
        val signText = RemoteCrypto.welcomeSignText(
            roomId, hostDeviceId, hostIdPub, ephPubH, nonceH, ts,
        )
        val sigBytes = try {
            RemoteCrypto.b64UrlDecode(sig)
        } catch (_: Exception) {
            failTerminal("Mac 握手签名不合法，已中止")
            return
        }
        if (!RemoteCrypto.verify(hostPublicKey, signText, sigBytes)) {
            failTerminal("Mac 握手签名校验失败，已中止")
            return
        }
        val shared = try {
            RemoteCrypto.ecdhShared(
                hs.ephKeyPair.private,
                RemoteCrypto.ephPubFromX963(RemoteCrypto.b64UrlDecode(ephPubH)),
            )
        } catch (_: Exception) {
            failTerminal("与 Mac 的密钥协商失败，已中止")
            return
        }
        val transcript = RemoteCrypto.transcript(
            roomId = roomId,
            deviceId = identity.deviceId,
            hostDeviceId = hostDeviceId,
            idPub = identity.idPub,
            hostIdPub = hostIdPub,
            ephPubC = hs.ephPub,
            ephPubH = ephPubH,
            nonceC = hs.nonceC,
            nonceH = nonceH,
        )
        val keys = RemoteCrypto.deriveSessionKeys(shared, transcript)
        session = Session(keys, roomId, hostDeviceId, System.currentTimeMillis())
        handshake = null
        reconnectAttempt = 0
        if (mode == Mode.PAIRING) {
            pairingHostIdPub = hostIdPub
            _state.update {
                it.copy(
                    phase = RemotePhase.PAIRING_AWAITING_CONFIRM,
                    sas = RemoteCrypto.sasCode(transcript),
                    hostOnline = true,
                    statusMessage = "请核对两端校验码一致后，在 Mac 上点「确认绑定」",
                )
            }
        } else {
            onSessionEstablished()
        }
    }

    private fun onSessionEstablished() {
        val now = System.currentTimeMillis()
        updateState { state ->
            val pairing = state.remotePairing
            if (pairing != null) {
                state.copy(remotePairing = pairing.copy(lastConnectedAtMs = now))
            } else {
                state
            }
        }
        _state.update {
            it.copy(
                phase = RemotePhase.CONNECTED, hostOnline = true,
                sas = null, errorMessage = null, statusMessage = null,
                reconnectAttempt = 0, transport = "relay", lanHostUrl = null,
                lastConnectedAtMs = now,
                hasRelayPairing = hasRelayPairing,
                hasLanPairing = hasLanPairing,
            )
        }
        updateForegroundService()
        scope.launch {
            // Reconnect reconciliation: snapshot + open chat/group are
            // re-pulled so anything missed while offline shows up.
            refreshAll()
            if (_state.value.selectedAccountId != null &&
                _state.value.selectedGroupId == null
            ) {
                refreshChat()
                startChatPolling()
            }
            if (_state.value.selectedGroupId != null) {
                refreshGroupDetail()
                startGroupPolling()
            }
            flushQueue()
            // Queued phone-logout commands execute before state sync.
            checkLoginSyncCommands()
            startStatusPolling()
        }
    }

    // ---- e2ee2 frames (§6.5) -----------------------------------------------------

    private fun onE2ee2Frame(frame: JsonObject) {
        val current = session ?: return
        val identity = try {
            RemoteIdentity.identity()
        } catch (_: Exception) {
            return
        }
        val from = frame.str("from")
        val to = frame.str("to")
        val id = frame.str("id")
        val ivB64 = frame.str("iv")
        val ctB64 = frame.str("ct")
        if (from != current.hostDeviceId || to != identity.deviceId ||
            id == null || ivB64 == null || ctB64 == null
        ) {
            return
        }
        val iv = try {
            RemoteCrypto.b64Decode(ivB64)
        } catch (_: Exception) {
            return
        }
        val seq = RemoteCrypto.seqFromIv(iv)
        if (seq <= current.lastRecvSeq) return // replay / stale session frame
        val plaintext = try {
            RemoteCrypto.decryptFrame(
                current.keys.h2c, iv,
                RemoteCrypto.frameAad(current.roomId, from, to, id),
                RemoteCrypto.b64Decode(ctB64),
            )
        } catch (_: Exception) {
            current.decryptFailures += 1
            if (current.decryptFailures >= 5) {
                handleSocketDead("连续解密失败，重新握手")
            }
            return
        }
        current.decryptFailures = 0
        current.lastRecvSeq = seq
        val inner = try {
            MuseJson.parseToJsonElement(plaintext.toString(Charsets.UTF_8)).jsonObject
        } catch (_: Exception) {
            return
        }
        if (inner.str("roomId")?.let { it != current.roomId } == true) return
        if (inner.str("dir")?.let { it != "h2c" } == true) return
        inner.long("ts")?.let { ts ->
            if (kotlin.math.abs(System.currentTimeMillis() - ts) > 90_000) return
        }
        inner.long("seq")?.let { innerSeq ->
            if (innerSeq != seq) return
        }
        when {
            inner.str("kind") == "pair.accepted" -> onPairAccepted(inner)
            inner.str("kind") == "event" -> onEvent(inner)
            else -> {
                val rpcId = inner.str("id") ?: id
                val deferred = pendingRpc.remove(rpcId) ?: return
                if (inner.bool("ok") == true) {
                    deferred.complete(inner.obj("data") ?: JsonObject(emptyMap()))
                } else {
                    deferred.completeExceptionally(
                        RemoteException(rpcErrorMessage(inner.str("error"))),
                    )
                }
            }
        }
    }

    private fun rpcErrorMessage(error: String?): String =
        remoteRpcErrorMessage(error)

    private fun onPairAccepted(inner: JsonObject) {
        if (mode != Mode.PAIRING) return
        val token = inner.str("deviceRelayToken")
        val hostIdPub = pairingHostIdPub
        val current = session
        if (token.isNullOrBlank() || hostIdPub == null || current == null) {
            failTerminal("Mac 绑定响应不完整，请重新配对")
            return
        }
        val relayUrl = pairPayload?.relayUrl ?: manualRelayUrl ?: DEFAULT_RELAY_URL
        val (wrapIv, wrapped) = try {
            RemoteIdentity.wrapSecret(token)
        } catch (e: Exception) {
            failTerminal("无法安全保存配对凭据：${e.message ?: "Keystore 错误"}")
            return
        }
        val now = System.currentTimeMillis()
        pairingHostName = inner.str("hostName") ?: ""
        updateState {
            it.copy(
                remoteTransport = "relay",
                remotePairing = RemotePairingRecord(
                    relayUrl = relayUrl,
                    roomId = current.roomId,
                    hostDeviceId = current.hostDeviceId,
                    hostIdPub = hostIdPub,
                    hostName = pairingHostName,
                    wrappedToken = wrapped,
                    wrapIv = wrapIv,
                    pairedAtMs = now,
                    lastConnectedAtMs = now,
                ),
            )
        }
        // The live socket was promoted by the Mac; this session continues
        // as a bound session without reconnecting.
        mode = Mode.BOUND
        pairPayload = null
        manualCode = null
        pairingHostIdPub = null
        userWantsConnection = true
        onSessionEstablished()
    }

    private fun onEvent(inner: JsonObject) {
        when (inner.str("event")) {
            "dispatch.updated" -> {
                val dispatchId = inner.obj("data")?.str("dispatchId")
                if (dispatchId != null) {
                    scope.launch { refreshDispatch(dispatchId, throttleMs = 2_000) }
                } else {
                    scope.launch { pollRunningDispatches() }
                }
            }
            "login-sync.logout" -> scope.launch { checkLoginSyncCommands() }
            "confirmation.pending", "confirmation.decided" -> scope.launch {
                refreshConfirmations()
                pollRunningDispatches()
                refreshSnapshotThrottled()
            }
            // Mac pushed a UI change (account quota/auth/bot state, group
            // message/status, active account): re-pull the snapshot, and
            // the open chat/group if any. Throttled; polling reconciles
            // anything missed while disconnected.
            "ui.updated" -> {
                refreshSnapshotThrottled()
                scope.launch {
                    if (_state.value.selectedAccountId != null) refreshChat()
                    if (_state.value.selectedGroupId != null) refreshGroupDetail()
                }
            }
            else -> Unit
        }
    }

    // ---- RPC ---------------------------------------------------------------------

    private suspend fun rpc(method: String, params: JsonObject): JsonObject {
        if (mode == Mode.LAN) {
            val lan = lanSession
                ?: throw RemoteException("局域网尚未连通，请在远程设置里重试或重新扫码")
            // 1.13.5: confirmation detail + decisions never travel
            // the plaintext LAN channel when this phone is a bound
            // device — they go inside the E2E session. An unbound
            // phone may still list cards (token-authenticated, as
            // before) but decideConfirmation is refused locally with
            // the bind-first guidance and never sent in the clear.
            if (method == "relay.confirmations" ||
                method == "relay.decideConfirmation" ||
                method == "relay.loginSyncPull" ||
                method == "relay.loginSyncCommands" ||
                method == "relay.loginSyncAck" ||
                // 1.13.9: attachment bytes never travel plaintext LAN.
                method.startsWith("relay.attachment") ||
                // 1.13.11: media download bytes likewise.
                method.startsWith("relay.media")
            ) {
                return rpcLanBound(lan, method, params)
            }
            return rpcLan(lan, method, params)
        }
        val current = session ?: throw RemoteException("尚未与 Mac 建立连接")
        val ws = webSocket ?: throw RemoteException("尚未与 Mac 建立连接")
        val identity = RemoteIdentity.identity()
        val seq = current.sendSeq.incrementAndGet()
        if (seq >= 10_000) {
            handleSocketDead("会话帧数到期，重新握手")
            throw RemoteException("会话到期，正在重新连接，请重试")
        }
        val id = "m_" + UUID.randomUUID().toString().replace("-", "").take(20)
        val inner = buildJsonObject {
            put("id", id)
            put("method", method)
            put("params", params)
            put("ts", System.currentTimeMillis())
            put("dir", "c2h")
            put("roomId", current.roomId)
            put("seq", seq)
        }
        val ct = RemoteCrypto.encryptFrame(
            current.keys.c2h, seq,
            RemoteCrypto.frameAad(current.roomId, identity.deviceId, current.hostDeviceId, id),
            inner.toString().toByteArray(Charsets.UTF_8),
        )
        val frame = buildJsonObject {
            put("v", 2)
            put("type", "e2ee2")
            put("id", id)
            put("from", identity.deviceId)
            put("to", current.hostDeviceId)
            put("iv", RemoteCrypto.b64Encode(RemoteCrypto.frameIv(seq)))
            put("ct", RemoteCrypto.b64Encode(ct))
        }
        val deferred = CompletableDeferred<JsonObject>()
        pendingRpc[id] = deferred
        if (!ws.send(frame.toString())) {
            pendingRpc.remove(id)
            throw RemoteException("发送失败，连接可能已断开")
        }
        return try {
            withTimeoutOrNull(30_000) { deferred.await() }
                ?: throw RemoteException("Mac 响应超时（30 秒）")
        } finally {
            pendingRpc.remove(id)
        }
    }

    /**
     * Bound-device E2E RPC: relay frames are already E2E; on LAN this
     * forces the bound E2E session and never falls back to plaintext.
     * Used for attachment upload and for final sends carrying
     * attachment references.
     */
    private suspend fun rpcBoundE2ee(method: String, params: JsonObject): JsonObject {
        if (mode == Mode.LAN) {
            val lan = lanSession
                ?: throw RemoteException("局域网尚未连通，请在远程设置里重试或重新扫码")
            return rpcLanBound(lan, method, params)
        }
        return rpc(method, params)
    }

    /**
     * LAN direct RPC: POST {host}/api/rpc {method, params} with the
     * Mac LAN bearer token — the same endpoint/method set the mobile
     * PWA uses (caller .lan on the Mac). Confirmation detail and
     * decisions do not use this plaintext path when bound (see
     * rpcLanBound). Host was validated private/.local at
     * scan time, so the token never goes to a public http address.
     */
    private suspend fun rpcLan(
        lan: LanSession,
        method: String,
        params: JsonObject,
    ): JsonObject {
        val body = buildJsonObject {
            put("method", method)
            put("params", params)
        }.toString()
        val (code, text) = try {
            withContext(Dispatchers.IO) {
                lanClient.newCall(
                    Request.Builder()
                        .url("${lan.hostUrl}/api/rpc")
                        .header("Authorization", "Bearer ${lan.token}")
                        .post(body.toRequestBody("application/json".toMediaType()))
                        .build(),
                ).execute().use { resp -> resp.code to (resp.body?.string() ?: "") }
            }
        } catch (e: Exception) {
            throw RemoteException(lanUnreachableMessage(lan.hostUrl, e))
        }
        if (code == 401) {
            throw RemoteException(
                "局域网配对令牌已失效（Mac 可能重置了配对），请重新扫 Mac「局域网直连」二维码",
            )
        }
        val obj = try {
            MuseJson.parseToJsonElement(text).jsonObject
        } catch (_: Exception) {
            throw RemoteException("Mac 局域网服务返回了无法解析的响应（HTTP $code）")
        }
        if (obj.bool("ok") == true) {
            return obj.obj("data") ?: JsonObject(emptyMap())
        }
        throw RemoteException(rpcErrorMessage(obj.str("error")))
    }


    /**
     * 1.13.5 LAN bound-device handshake: same signed hs.hello as the
     * relay (channel id "lan"), over the token-authenticated LAN
     * HTTP endpoint. The Mac only welcomes registered bound devices;
     * the welcome is verified against the pinned host identity when
     * a relay pairing exists. On success the session keys encrypt
     * confirmation detail + decisions (P-256 ECDH + AES-256-GCM).
     * Returns false when this phone is not bound on that Mac.
     */
    private suspend fun ensureLanBoundSession(lan: LanSession): Boolean {
        val established = lan.boundEstablishedAtMs
        if (lan.boundKeys != null &&
            System.currentTimeMillis() - established < 3_500_000 &&
            lan.boundSendSeq.get() < 9_000
        ) {
            return true
        }
        // Negative cache: an unbound phone re-probes at most every
        // 60s instead of handshaking on every 15s poll.
        if (lan.boundKeys == null && lan.boundHandshakeFailedAtMs > 0 &&
            System.currentTimeMillis() - lan.boundHandshakeFailedAtMs < 60_000
        ) {
            return false
        }
        val identity = RemoteIdentity.identity()
        val ephKeyPair = RemoteCrypto.generateEphemeralKeyPair()
        val ephPub = RemoteCrypto.b64UrlEncode(
            RemoteCrypto.ephPubX963(ephKeyPair.public),
        )
        val nonceC = RemoteCrypto.b64UrlEncode(RemoteCrypto.randomBytes(16))
        val ts = System.currentTimeMillis()
        val signText = RemoteCrypto.helloSignText(
            "lan", identity.deviceId, identity.idPub, ephPub, nonceC, ts,
        )
        val sig = RemoteCrypto.b64UrlEncode(
            RemoteCrypto.sign(identity.privateKey, signText),
        )
        val data = try {
            rpcLan(
                lan,
                "relay.lanHandshake",
                buildJsonObject {
                    put("deviceId", identity.deviceId)
                    put("idPub", identity.idPub)
                    put("ephPub", ephPub)
                    put("nonceC", nonceC)
                    put("ts", ts)
                    put("sig", sig)
                    put("deviceName", RemoteIdentity.deviceName())
                    put("platform", "android")
                },
            )
        } catch (e: Exception) {
            lan.boundKeys = null
            lan.boundHandshakeFailedAtMs = System.currentTimeMillis()
            val msg = e.message ?: ""
            _state.update {
                it.copy(
                    lanApprovalReady = if (
                        msg.contains("尚未与这台 Mac 绑定") ||
                        msg.contains("device_revoked") ||
                        msg.contains("未绑定")
                    ) {
                        false
                    } else {
                        it.lanApprovalReady
                    },
                )
            }
            return false
        }
        val hostDeviceId = data.str("hostDeviceId")
        val hostIdPub = data.str("hostIdPub")
        val ephPubH = data.str("ephPub")
        val nonceH = data.str("nonceH")
        val welcomeTs = data.long("ts")
        val welcomeSig = data.str("sig")
        if (hostDeviceId == null || hostIdPub == null || ephPubH == null ||
            nonceH == null || welcomeTs == null || welcomeSig == null
        ) {
            lan.boundHandshakeFailedAtMs = System.currentTimeMillis()
            return false
        }
        if (kotlin.math.abs(System.currentTimeMillis() - welcomeTs) > 90_000) {
            lan.boundHandshakeFailedAtMs = System.currentTimeMillis()
            return false
        }
        // Pin check when a relay pairing exists for this Mac.
        val pairing = readState().remotePairing
        if (pairing != null &&
            (hostDeviceId != pairing.hostDeviceId ||
                hostIdPub != pairing.hostIdPub)
        ) {
            lan.boundKeys = null
            lan.boundHandshakeFailedAtMs = System.currentTimeMillis()
            _state.update { it.copy(lanApprovalReady = false) }
            throw RemoteException(
                "局域网对端身份与已绑定 Mac 不一致，已中止审批握手（可能连到了另一台 Mac）",
            )
        }
        val hostPublicKey = try {
            RemoteCrypto.publicKeyFromSpki(RemoteCrypto.b64UrlDecode(hostIdPub))
        } catch (_: Exception) {
            lan.boundHandshakeFailedAtMs = System.currentTimeMillis()
            return false
        }
        if (RemoteCrypto.deviceIdFor(RemoteCrypto.b64UrlDecode(hostIdPub)) !=
            hostDeviceId
        ) {
            lan.boundHandshakeFailedAtMs = System.currentTimeMillis()
            return false
        }
        val welcomeSignText = RemoteCrypto.welcomeSignText(
            "lan", hostDeviceId, hostIdPub, ephPubH, nonceH, welcomeTs,
        )
        val sigBytes = try {
            RemoteCrypto.b64UrlDecode(welcomeSig)
        } catch (_: Exception) {
            lan.boundHandshakeFailedAtMs = System.currentTimeMillis()
            return false
        }
        if (!RemoteCrypto.verify(hostPublicKey, welcomeSignText, sigBytes)) {
            lan.boundHandshakeFailedAtMs = System.currentTimeMillis()
            return false
        }
        val shared = try {
            RemoteCrypto.ecdhShared(
                ephKeyPair.private,
                RemoteCrypto.ephPubFromX963(RemoteCrypto.b64UrlDecode(ephPubH)),
            )
        } catch (_: Exception) {
            lan.boundHandshakeFailedAtMs = System.currentTimeMillis()
            return false
        }
        val transcript = RemoteCrypto.transcript(
            roomId = "lan",
            deviceId = identity.deviceId,
            hostDeviceId = hostDeviceId,
            idPub = identity.idPub,
            hostIdPub = hostIdPub,
            ephPubC = ephPub,
            ephPubH = ephPubH,
            nonceC = nonceC,
            nonceH = nonceH,
        )
        lan.boundKeys = RemoteCrypto.deriveSessionKeys(shared, transcript)
        lan.boundHostDeviceId = hostDeviceId
        lan.boundHostIdPub = hostIdPub
        lan.boundEstablishedAtMs = System.currentTimeMillis()
        lan.boundSendSeq.set(0)
        lan.boundLastRecvSeq = 0
        lan.boundHandshakeFailedAtMs = 0
        _state.update { it.copy(lanApprovalReady = true) }
        return true
    }

    /**
     * Approval RPC inside the LAN E2E session. Decisions are only
     * ever sent this way; the card list falls back to the plaintext
     * token channel only when this phone is not bound (visibility
     * without approval power, as before 1.13.5).
     */
    private suspend fun rpcLanBound(
        lan: LanSession,
        method: String,
        params: JsonObject,
    ): JsonObject {
        if (!ensureLanBoundSession(lan)) {
            if (method == "relay.confirmations") {
                return rpcLan(lan, method, params)
            }
            throw RemoteException(
                if (method.startsWith("relay.attachment") ||
                    method.startsWith("relay.media")
                ) {
                    "附件发送/媒体下载需要已绑定设备加密通道：请先在 Mac「手机互联」点「添加设备」，" +
                        "用手机扫公网中继配对码完成一次绑定；绑定后局域网直连或公网中继均可" +
                        "端到端加密发送附件（不会走明文通道）"
                } else if (method.startsWith("relay.loginSync")) {
                    "登录态同步需要已绑定设备：请先在 Mac「手机互联」点「添加设备」，" +
                        "用手机扫公网中继配对码完成一次绑定；绑定后在同一局域网内接收" +
                        "（端到端加密、设备密钥签名，公网中继不传 Cookie）"
                } else {
                    "局域网审批需要已绑定设备：请先在 Mac「手机互联」点「添加设备」，" +
                        "用手机扫公网中继配对码完成一次绑定；绑定后局域网直连即可审批" +
                        "（详情与决定端到端加密、设备密钥签名）。确认卡不会自动批准"
                },
            )
        }
        // One transparent re-handshake if the Mac session expired.
        try {
            return rpcLanE2ee(lan, method, params)
        } catch (e: RemoteException) {
            val msg = e.message ?: ""
            if (!msg.contains("lan_session_expired") &&
                !msg.contains("会话已过期") &&
                !msg.contains("会话不存在")
            ) {
                throw e
            }
            lan.boundKeys = null
            lan.boundHandshakeFailedAtMs = 0
            if (!ensureLanBoundSession(lan)) throw e
            return rpcLanE2ee(lan, method, params)
        }
    }

    private suspend fun rpcLanE2ee(
        lan: LanSession,
        method: String,
        params: JsonObject,
    ): JsonObject {
        val keys = lan.boundKeys
            ?: throw RemoteException("lan_session_expired: 局域网审批会话不存在")
        val hostDeviceId = lan.boundHostDeviceId
            ?: throw RemoteException("lan_session_expired: 局域网审批会话不存在")
        val identity = RemoteIdentity.identity()
        val seq = lan.boundSendSeq.incrementAndGet()
        val id = "m_" + UUID.randomUUID().toString().replace("-", "").take(20)
        val inner = buildJsonObject {
            put("id", id)
            put("method", method)
            put("params", params)
            put("ts", System.currentTimeMillis())
            put("dir", "c2h")
            put("roomId", "lan")
            put("seq", seq)
        }
        val ct = RemoteCrypto.encryptFrame(
            keys.c2h, seq,
            RemoteCrypto.frameAad("lan", identity.deviceId, hostDeviceId, id),
            inner.toString().toByteArray(Charsets.UTF_8),
        )
        val frame = buildJsonObject {
            put("v", 2)
            put("type", "e2ee2")
            put("id", id)
            put("from", identity.deviceId)
            put("to", hostDeviceId)
            put("iv", RemoteCrypto.b64Encode(RemoteCrypto.frameIv(seq)))
            put("ct", RemoteCrypto.b64Encode(ct))
        }.toString()
        val (code, text) = try {
            withContext(Dispatchers.IO) {
                lanClient.newCall(
                    Request.Builder()
                        .url("${lan.hostUrl}/api/rpc")
                        .header("Authorization", "Bearer ${lan.token}")
                        .post(frame.toRequestBody("application/json".toMediaType()))
                        .build(),
                ).execute().use { resp -> resp.code to (resp.body?.string() ?: "") }
            }
        } catch (e: Exception) {
            throw RemoteException(lanUnreachableMessage(lan.hostUrl, e))
        }
        if (code == 401) {
            throw RemoteException(
                "局域网配对令牌已失效（Mac 可能重置了配对），请重新扫 Mac「局域网直连」二维码",
            )
        }
        val obj = try {
            MuseJson.parseToJsonElement(text).jsonObject
        } catch (_: Exception) {
            throw RemoteException("Mac 局域网服务返回了无法解析的响应（HTTP $code）")
        }
        if (obj.str("type") != "e2ee2") {
            // Plaintext session-level error (no approval data in it).
            throw RemoteException(rpcErrorMessage(obj.str("error")))
        }
        val from = obj.str("from")
        val to = obj.str("to")
        val frameId = obj.str("id")
        val ivB64 = obj.str("iv")
        val ctB64 = obj.str("ct")
        if (from != hostDeviceId || to != identity.deviceId ||
            frameId == null || ivB64 == null || ctB64 == null
        ) {
            throw RemoteException("Mac 局域网审批响应帧不合法，已拒绝")
        }
        val iv = try {
            RemoteCrypto.b64Decode(ivB64)
        } catch (_: Exception) {
            throw RemoteException("Mac 局域网审批响应帧不合法，已拒绝")
        }
        val recvSeq = RemoteCrypto.seqFromIv(iv)
        if (recvSeq <= lan.boundLastRecvSeq) {
            throw RemoteException("replay_detected: Mac 响应帧序号重放，已拒绝")
        }
        val plain = try {
            RemoteCrypto.decryptFrame(
                keys.h2c, iv,
                RemoteCrypto.frameAad("lan", from, to, frameId),
                RemoteCrypto.b64Decode(ctB64),
            )
        } catch (_: Exception) {
            throw RemoteException("Mac 局域网审批响应解密校验失败，已拒绝")
        }
        lan.boundLastRecvSeq = recvSeq
        val respInner = try {
            MuseJson.parseToJsonElement(
                String(plain, Charsets.UTF_8),
            ).jsonObject
        } catch (_: Exception) {
            throw RemoteException("Mac 局域网审批响应无法解析")
        }
        if (respInner.str("id") != frameId ||
            respInner.str("dir") != "h2c" ||
            respInner.str("roomId") != "lan"
        ) {
            throw RemoteException("Mac 局域网审批响应校验失败，已拒绝")
        }
        if (respInner.bool("ok") == true) {
            return respInner.obj("data") ?: JsonObject(emptyMap())
        }
        throw RemoteException(rpcErrorMessage(respInner.str("error")))
    }

    private fun failAllPending(message: String) {
        val pending = pendingRpc.values.toList()
        pendingRpc.clear()
        pending.forEach { it.completeExceptionally(RemoteException(message)) }
    }

    // ---- 1.13.7 login-state sync + phone logout --------------------------
    //
    // Pull: LAN E2E only, signed fresh nonce, Mac must have a one-time
    // offer from the user ticking accounts + confirming there. The
    // relay path refuses locally and the Mac refuses it too, so
    // cookies never travel the public relay.
    // Logout: Mac-queued host-signed commands (no cookie), pulled on
    // connect / poll / push event over relay or LAN, executed by
    // MainActivity (clear synced cookies + WebView session), then
    // acked with a device signature.

    suspend fun pullLoginSync(): JsonObject {
        if (mode != Mode.LAN) {
            // Try to come up on LAN if we have a stored pairing.
            if (hasLanPairing) {
                switchToLan()
                var waited = 0
                while (lanSession == null && waited < 10_000) {
                    delay(250)
                    waited += 250
                }
            }
        }
        val lan = lanSession ?: throw RemoteException(
            "登录态同步仅限局域网：请让手机与 Mac 同一 Wi-Fi（或 Tailscale），" +
                "在远程设置切到「局域网直连」（未配对先扫 Mac 局域网二维码），再点接收。" +
                "公网中继禁止传输 Cookie",
        )
        if (mode != Mode.LAN) {
            throw RemoteException(
                "登录态同步仅限局域网加密通道，请先切到局域网直连再接收",
            )
        }
        val identity = RemoteIdentity.identity()
        val nonce = RemoteCrypto.b64UrlEncode(RemoteCrypto.randomBytes(16))
        val ts = System.currentTimeMillis()
        val sig = RemoteCrypto.b64UrlEncode(
            RemoteCrypto.sign(
                identity.privateKey,
                RemoteCrypto.loginSyncPullSignText(identity.deviceId, nonce, ts),
            ),
        )
        return rpcLanBound(
            lan, "relay.loginSyncPull",
            buildJsonObject {
                put("nonce", nonce)
                put("ts", ts)
                put("sig", sig)
            },
        )
    }

    /** Pull + execute + ack pending Mac phone-logout commands. */
    suspend fun checkLoginSyncCommands() {
        val data = try {
            rpc("relay.loginSyncCommands", JsonObject(emptyMap()))
        } catch (_: Exception) {
            return // offline / old Mac: queued commands wait for next connect
        }
        val commands = (data["commands"] as? JsonArray) ?: return
        if (commands.isEmpty()) return
        val identity = try {
            RemoteIdentity.identity()
        } catch (_: Exception) {
            return
        }
        // Verify against the pinned host key (relay pairing), or the
        // host key from the verified LAN handshake when LAN-only.
        val hostIdPub = readState().remotePairing?.hostIdPub
            ?: lanSession?.boundHostIdPub
            ?: return
        val hostKey = try {
            RemoteCrypto.publicKeyFromSpki(RemoteCrypto.b64UrlDecode(hostIdPub))
        } catch (_: Exception) {
            return
        }
        for (el in commands) {
            val cmd = el as? JsonObject ?: continue
            val commandId = cmd.str("commandId") ?: continue
            val accountId = cmd.str("accountId") ?: continue
            val alias = cmd.str("alias") ?: ""
            val requestedAt = cmd.long("requestedAtMs") ?: continue
            val sigB64 = cmd.str("sig") ?: continue
            val sigBytes = try {
                RemoteCrypto.b64UrlDecode(sigB64)
            } catch (_: Exception) {
                continue
            }
            val signText = RemoteCrypto.loginSyncLogoutSignText(
                identity.deviceId, commandId, accountId, requestedAt,
            )
            if (!RemoteCrypto.verify(hostKey, signText, sigBytes)) {
                continue // forged/foreign command: never execute, never ack
            }
            val executed = try {
                onLoginSyncLogout(accountId, alias)
            } catch (_: Exception) {
                false
            }
            if (!executed) continue
            val nonce = RemoteCrypto.b64UrlEncode(RemoteCrypto.randomBytes(16))
            val ts = System.currentTimeMillis()
            val ackSig = RemoteCrypto.b64UrlEncode(
                RemoteCrypto.sign(
                    identity.privateKey,
                    RemoteCrypto.loginSyncLogoutAckSignText(
                        identity.deviceId, commandId, accountId, nonce, ts,
                    ),
                ),
            )
            runCatching {
                rpc(
                    "relay.loginSyncAck",
                    buildJsonObject {
                        put("commandId", commandId)
                        put("accountId", accountId)
                        put("nonce", nonce)
                        put("ts", ts)
                        put("sig", ackSig)
                    },
                )
            }
        }
    }

    // ---- high-level operations -----------------------------------------------------

    suspend fun refreshAll() {
        if (!isConnected) return
        _state.update { it.copy(refreshing = true) }
        try {
            runCatching { refreshSnapshot() }
            runCatching {
                val data = rpc("relay.hostInfo", JsonObject(emptyMap()))
                _state.update {
                    it.copy(
                        hostInfo = RemoteHostInfo(
                            hostName = data.str("hostName") ?: "",
                            appVersion = data.str("appVersion") ?: "",
                            protocol = data.int("protocol") ?: 2,
                            capabilities = data.strList("capabilities"),
                            remoteApprovalAllowed = data.bool("remoteApprovalAllowed") ?: false,
                        ),
                    )
                }
            }
            runCatching {
                val data = rpc("relay.dispatchMembers", JsonObject(emptyMap()))
                val members = (data["members"] as? JsonArray)?.mapNotNull { el ->
                    val obj = el as? JsonObject ?: return@mapNotNull null
                    val name = obj.str("name") ?: return@mapNotNull null
                    RemoteMember(
                        name = name,
                        kind = obj.str("kind") ?: "",
                        authState = obj.str("authState") ?: "",
                        quotaRemainingPercent = obj.int("quotaRemainingPercent"),
                        quotaText = obj.str("quotaText"),
                    )
                } ?: emptyList()
                _state.update { it.copy(members = members) }
            }
            runCatching {
                val data = rpc("relay.dispatchGroups", JsonObject(emptyMap()))
                _state.update { it.copy(groups = parseGroups(data)) }
            }
            refreshConfirmations()
            _state.update { it.copy(lastSyncAtMs = System.currentTimeMillis()) }
        } finally {
            _state.update { it.copy(refreshing = false) }
        }
    }

    private fun parseGroups(data: JsonObject): List<RemoteGroup> =
        (data["groups"] as? JsonArray)?.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val name = obj.str("name") ?: return@mapNotNull null
            RemoteGroup(
                id = obj.str("id") ?: name,
                name = name,
                memberCount = obj.int("memberCount") ?: obj.strList("members").size,
                members = obj.strList("members"),
            )
        } ?: emptyList()

    /**
     * Re-pull the structured pending-confirmation list. Newly-seen
     * cards (by cardId, persisted across restarts) are reported via
     * [onConfirmationsPending] so the activity can post a system
     * notification; cards that disappeared are reported via
     * [onConfirmationsResolved] so stale notifications are cancelled.
     * This runs on connect, on confirmation events and on the 15s
     * poll — opening the app always reconciles, even if no event or
     * notification could be delivered while it was killed.
     */
    suspend fun refreshConfirmations() {
        if (!isConnected) return
        runCatching {
            val data = rpc("relay.confirmations", JsonObject(emptyMap()))
            val list = (data["confirmations"] as? JsonArray)?.mapNotNull { el ->
                val obj = el as? JsonObject ?: return@mapNotNull null
                val cardId = obj.str("cardId") ?: return@mapNotNull null
                RemoteConfirmation(
                    cardId = cardId,
                    kind = obj.str("kind") ?: "group",
                    dispatchId = obj.str("dispatchId"),
                    member = obj.str("member") ?: "",
                    group = obj.str("group") ?: "",
                    status = obj.str("status") ?: "waiting_confirmation",
                    sinceMs = obj.long("sinceMs") ?: 0L,
                    expiresAtMs = obj.long("expiresAtMs") ?: 0L,
                    expired = obj.bool("expired") ?: false,
                    summary = obj.str("summary") ?: "",
                    displayHint = obj.str("displayHint"),
                    canDecideRemotely = obj.bool("canDecideRemotely") ?: true,
                    source = obj.str("source") ?: "",
                    options = (obj["options"] as? JsonArray)?.mapNotNull { optEl ->
                        val opt = optEl as? JsonObject ?: return@mapNotNull null
                        val decision = opt.str("decision") ?: return@mapNotNull null
                        RemoteConfirmationOption(
                            label = opt.str("label") ?: decision,
                            decision = decision,
                            destructive = opt.bool("destructive") ?: false,
                        )
                    } ?: emptyList(),
                )
            } ?: emptyList()
            val macHistory = (data["history"] as? JsonArray)?.mapNotNull { el ->
                val obj = el as? JsonObject ?: return@mapNotNull null
                RemoteApprovalHistory(
                    cardId = obj.str("cardId") ?: "",
                    member = obj.str("member") ?: "",
                    group = obj.str("group") ?: "",
                    kind = obj.str("kind") ?: "group",
                    decisionLabel = obj.str("decisionLabel") ?: "",
                    atMs = obj.long("atMs") ?: 0L,
                    result = obj.str("result") ?: "",
                    summary = obj.str("summary") ?: "",
                    source = obj.str("source") ?: "",
                )
            } ?: emptyList()
            // 1.13.5 approval sync: reconcile by pending-set
            // difference with the Mac as source of truth. Decided /
            // expired / vanished cards leave 待审批 and enter
            // 已审批/历史 (result, time, Mac/phone source); manually
            // ignored cards stay out until a real Mac result
            // overwrites the ignore entry. Runs identically on both
            // transports (relay push/poll, LAN poll/refresh).
            val stored = readState()
            val localHistory = stored.localApprovalHistory
                .map { it.toRemoteHistory() }
            val reconciled = reconcileConfirmations(
                macPending = list,
                macHistory = macHistory,
                localHistory = localHistory,
                ignoredIds = stored.ignoredConfirmationIds.toSet(),
                previousPending = _state.value.confirmations,
                nowMs = System.currentTimeMillis(),
            )
            val visible = reconciled.visiblePending
            val known = stored.notifiedConfirmationIds.toSet()
            val currentIds = visible.map { it.cardId }.toSet()
            val newCards = visible.filter { it.cardId !in known }
            val resolvedIds = (known.filter { it !in currentIds } +
                reconciled.resolvedCardIds).distinct()
            _state.update {
                it.copy(
                    confirmations = visible,
                    approvalHistory = reconciled.history,
                    // Errors for cards that are gone are stale; errors
                    // for still-pending cards survive refresh/reconnect.
                    approvalErrors = it.approvalErrors
                        .filterKeys { id -> id in currentIds },
                )
            }
            // Persist synthesized local history (expired/vanished)
            // and prune ignores the Mac has since really decided.
            val mergedLocal = reconciled.history
                .filter { entry ->
                    entry.source == "manual" ||
                        entry.result == "manual_ignored" ||
                        (entry.result == "resolved" && entry.source == "mac") ||
                        (entry.result == "expired" &&
                            localHistory.any { it.cardId == entry.cardId })
                }
                .map { it.toLocalRecord() }
            updateState { state ->
                state.copy(
                    notifiedConfirmationIds =
                        (state.notifiedConfirmationIds.filter { it in currentIds } +
                            currentIds).distinct().takeLast(100),
                    ignoredConfirmationIds = state.ignoredConfirmationIds
                        .filter { it !in reconciled.prunedIgnoredIds }
                        .takeLast(100),
                    localApprovalHistory = (
                        state.localApprovalHistory.filter { rec ->
                            rec.cardId !in reconciled.prunedIgnoredIds &&
                                mergedLocal.none { it.cardId == rec.cardId }
                        } + mergedLocal
                    ).sortedByDescending { it.atMs }.take(50),
                )
            }
            if (resolvedIds.isNotEmpty()) onConfirmationsResolved(resolvedIds)
            if (newCards.isNotEmpty()) onConfirmationsPending(newCards)
            // Keep host approval opt-in fresh even without hostInfo refresh.
            data.bool("remoteApprovalAllowed")?.let { allowed ->
                _state.update { state ->
                    state.copy(
                        hostInfo = (state.hostInfo ?: RemoteHostInfo())
                            .copy(remoteApprovalAllowed = allowed),
                    )
                }
            }
        }
    }

    /**
     * Decide a confirmation card from this bound phone. The decision
     * is signed with the device identity key (Keystore) over
     * cardId+decision+clientRequestId+ts; the Mac verifies it against
     * the registered device, checks its own opt-in switch and the
     * 60-minute remote window, audits the decision and resumes the
     * original task. Nothing here can auto-approve: this is only
     * called from the user's explicit one-tap decision on the
     * approval page (no second-confirmation dialog since 1.13.4).
     */
    suspend fun decideConfirmation(
        card: RemoteConfirmation,
        option: RemoteConfirmationOption,
    ): String {
        // 1.13.9: account-page DOM cards are display-only here; never
        // send a decision for them (Mac rejects them too).
        if (!remoteConfirmationCanDecide(card)) {
            val message = accountPageApprovalBlockedMessage(card.member, false)
            _state.update {
                it.copy(
                    approvalErrors = it.approvalErrors + (card.cardId to message),
                )
            }
            throw RemoteException(message)
        }
        // 1.13.1: every blocked path throws a named, actionable reason.
        // The old UI disabled the buttons and swallowed this result, so
        // LAN mode / reconnecting / Mac switch off / RPC failure all
        // looked like "点通过没反应" while the card stayed pending.
        val ui = _state.value
        val blocked = approvalBlockedReason(
            transport = if (mode == Mode.LAN) "lan" else ui.transport,
            connected = isConnected,
            reconnectAttempt = ui.reconnectAttempt,
            approvalAllowed = ui.hostInfo?.remoteApprovalAllowed,
            expired = card.expired ||
                (card.expiresAtMs > 0 &&
                    System.currentTimeMillis() > card.expiresAtMs),
            isEn = false,
            lanApprovalReady = ui.lanApprovalReady,
        )
        if (blocked != null) {
            _state.update {
                it.copy(
                    approvalErrors = it.approvalErrors + (card.cardId to blocked),
                )
            }
            ensureConnected()
            throw RemoteException(blocked)
        }
        require(card.options.any { it.decision == option.decision }) {
            "该决策不在确认卡选项中"
        }
        if (card.cardId in ui.decidingCardIds) {
            throw RemoteException("该确认卡正在提交决定，请稍候，不要重复点击")
        }
        _state.update {
            it.copy(
                decidingCardIds = it.decidingCardIds + card.cardId,
                approvalErrors = it.approvalErrors - card.cardId,
            )
        }
        try {
            val identity = RemoteIdentity.identity()
            val clientRequestId = UUID.randomUUID().toString()
            val ts = System.currentTimeMillis()
            // LAN decisions sign a domain-separated string binding a
            // fresh nonce (Mac caches it: replay is rejected even
            // inside the timestamp window); relay string unchanged.
            val viaLan = mode == Mode.LAN
            val nonce = if (viaLan) {
                RemoteCrypto.b64UrlEncode(RemoteCrypto.randomBytes(16))
            } else {
                null
            }
            val signText = if (viaLan && nonce != null) {
                "musemux-remote/v2/decide-lan\n${identity.deviceId}\n" +
                    "${card.cardId}\n${option.decision}\n$clientRequestId\n$nonce\n$ts"
            } else {
                "musemux-remote/v2/decide\n${identity.deviceId}\n" +
                    "${card.cardId}\n${option.decision}\n$clientRequestId\n$ts"
            }
            val sig = RemoteCrypto.b64UrlEncode(
                RemoteCrypto.sign(identity.privateKey, signText),
            )
            val data = rpc(
                "relay.decideConfirmation",
                buildJsonObject {
                    put("cardId", card.cardId)
                    put("decision", option.decision)
                    put("clientRequestId", clientRequestId)
                    put("ts", ts)
                    put("sig", sig)
                    if (nonce != null) put("nonce", nonce)
                },
            )
            // Accepted by the Mac: remove from the pending list right
            // away (do not wait for the next poll/event), and show it
            // in history. A follow-up refresh reconciles the audit.
            _state.update {
                it.copy(
                    confirmations = it.confirmations
                        .filterNot { c -> c.cardId == card.cardId },
                    approvalErrors = it.approvalErrors - card.cardId,
                    approvalHistory = mergeApprovalHistory(
                        listOf(
                            RemoteApprovalHistory(
                                cardId = card.cardId,
                                member = card.member,
                                group = card.group,
                                kind = card.kind,
                                decisionLabel = option.label,
                                atMs = System.currentTimeMillis(),
                                result = "accepted",
                                summary = card.summary,
                                source = if (mode == Mode.LAN) {
                                    "phone-lan"
                                } else {
                                    "phone-relay"
                                },
                            ),
                        ),
                        it.approvalHistory,
                    ),
                )
            }
            scope.launch {
                refreshConfirmations()
                pollRunningDispatches()
            }
            return if (data.bool("deduped") == true) {
                "决定已受理（重复提交已去重），已从待审批移除"
            } else {
                "已${option.label}，Mac 已受理并正在继续原任务"
            }
        } catch (e: Exception) {
            val message = e.message?.takeIf { it.isNotBlank() }
                ?: "提交决定失败，请重试"
            _state.update {
                it.copy(
                    approvalErrors = it.approvalErrors +
                        (card.cardId to message),
                )
            }
            // Reconcile in case the Mac accepted but the reply was lost
            // (socket drop): the card then disappears via refresh, and
            // the audit history shows the decision. Never auto-retries
            // the decision itself.
            scope.launch { refreshConfirmations() }
            throw if (e is RemoteException) e else RemoteException(message)
        } finally {
            _state.update {
                it.copy(decidingCardIds = it.decidingCardIds - card.cardId)
            }
        }
    }


    /**
     * 1.13.5 manual ignore （忽略）: one tap removes the card from
     * 待审批 on this phone and files it in history as 手动忽略.
     * Nothing is sent to the Mac — the task state there is
     * unchanged (never an approval, never a rejection). For expired
     * cards or stale cards whose sync has not arrived yet. If the
     * Mac later syncs a real result for the same cardId, that result
     * overwrites this entry (see reconcileConfirmations).
     */
    fun ignoreConfirmation(card: RemoteConfirmation): String {
        val entry = RemoteApprovalHistory(
            cardId = card.cardId,
            member = card.member,
            group = card.group,
            kind = card.kind,
            decisionLabel = "手动忽略",
            atMs = System.currentTimeMillis(),
            result = "manual_ignored",
            summary = card.summary,
            source = "manual",
        )
        updateState { state ->
            state.copy(
                ignoredConfirmationIds =
                    (state.ignoredConfirmationIds + card.cardId)
                        .distinct().takeLast(100),
                localApprovalHistory = (
                    state.localApprovalHistory
                        .filter { it.cardId != card.cardId } +
                        entry.toLocalRecord()
                    ).sortedByDescending { it.atMs }.take(50),
                notifiedConfirmationIds = state.notifiedConfirmationIds
                    .filter { it != card.cardId },
            )
        }
        _state.update {
            it.copy(
                confirmations = it.confirmations
                    .filterNot { c -> c.cardId == card.cardId },
                approvalErrors = it.approvalErrors - card.cardId,
                approvalHistory = mergeApprovalHistory(
                    listOf(entry), it.approvalHistory,
                ),
            )
        }
        onConfirmationsResolved(listOf(card.cardId))
        return "已忽略此卡（仅本机移除，未向 Mac 发送决定，任务状态不变；" +
            "Mac 同步到真实结果后会覆盖此记录）"
    }

    // ---- Remote attachments (1.13.9+, channel-aware limits 1.13.10) ---
    //
    // Chunked upload over the bound E2E channel (relay frames, or the
    // LAN bound session — never plaintext LAN). Upload ids and the
    // composer's clientRequestId are stable across retries: begin is
    // idempotent and reports already-received chunks (resume), chunk
    // re-sends dedupe by hash on the Mac, finish is idempotent, and
    // the final send dedupes by clientRequestId. A failed attempt
    // therefore never double-sends the message or its attachments.

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    /**
     * Upload every draft (resuming where the Mac already has chunks),
     * reporting aggregate progress. Throws with the Mac's explicit
     * reason on rejection; the caller keeps the draft for retry.
     */
    suspend fun uploadAttachments(
        drafts: List<RemoteAttachmentDraft>,
        onProgress: (RemoteAttachmentProgress) -> Unit = {},
    ) {
        // Channel at upload time governs (the user may have switched
        // transport since picking): LAN unlimited, relay 50/100MB.
        // The Mac re-checks against the frame source regardless.
        val channel = if (mode == Mode.LAN) {
            RemoteAttachmentChannel.LAN
        } else {
            RemoteAttachmentChannel.RELAY
        }
        remoteAttachmentSetRejection(
            drafts.map { it.sizeBytes }, channel,
        )?.let { throw RemoteException(it) }
        val totalBytes = drafts.sumOf { it.sizeBytes }
        if (!isConnected) throw RemoteException("电脑离线，附件未上传（草稿已保留）")
        var sentBefore = 0L
        drafts.forEachIndexed { fileIndex, draft ->
            fun report(sentInFile: Long) {
                onProgress(
                    RemoteAttachmentProgress(
                        fileIndex = fileIndex,
                        fileCount = drafts.size,
                        fileName = draft.name,
                        sentBytes = sentBefore + sentInFile,
                        totalBytes = totalBytes,
                    ),
                )
            }
            report(0)
            val begin = rpcBoundE2ee(
                "relay.attachmentBegin",
                buildJsonObject {
                    put("uploadId", draft.uploadId)
                    put("name", draft.name)
                    put("mimeType", draft.mimeType)
                    put("sizeBytes", draft.sizeBytes)
                    put("sha256", draft.sha256)
                },
            )
            if (begin.str("state") != "ready") {
                val received = (begin["receivedChunks"] as? JsonArray)
                    ?.mapNotNull { (it as? JsonPrimitive)?.intOrNull }
                    ?.toSet() ?: emptySet()
                val file = File(draft.localPath)
                if (!file.exists()) {
                    throw RemoteException("附件草稿已失效，请移除后重新选择：${draft.name}")
                }
                val chunkCount = remoteAttachmentChunkCount(draft.sizeBytes)
                var sentInFile = received.sumOf { idx ->
                    val start = idx.toLong() * RemoteAttachmentLimits.CHUNK_BYTES
                    minOf(
                        RemoteAttachmentLimits.CHUNK_BYTES.toLong(),
                        draft.sizeBytes - start,
                    )
                }
                report(sentInFile)
                file.inputStream().use { input ->
                    val buffer = ByteArray(RemoteAttachmentLimits.CHUNK_BYTES)
                    for (index in 0 until chunkCount) {
                        val expected = minOf(
                            RemoteAttachmentLimits.CHUNK_BYTES.toLong(),
                            draft.sizeBytes -
                                index.toLong() * RemoteAttachmentLimits.CHUNK_BYTES,
                        ).toInt()
                        var read = 0
                        while (read < expected) {
                            val n = input.read(buffer, read, expected - read)
                            if (n < 0) break
                            read += n
                        }
                        require(read == expected) { "附件草稿读取不完整：${draft.name}" }
                        if (index in received) continue
                        val chunk = buffer.copyOf(expected)
                        val params = buildJsonObject {
                            put("uploadId", draft.uploadId)
                            put("index", index)
                            put("dataBase64", Base64.encodeToString(chunk, Base64.NO_WRAP))
                            put("chunkSha256", sha256Hex(chunk))
                        }
                        var lastError: Exception? = null
                        var delivered = false
                        for (attempt in 0 until 4) {
                            try {
                                rpcBoundE2ee("relay.attachmentChunk", params)
                                delivered = true
                                break
                            } catch (e: Exception) {
                                lastError = e
                                val msg = e.message ?: ""
                                // Definite rejections do not heal by retry.
                                if (msg.contains("invalid_params") ||
                                    msg.contains("chunk_conflict") ||
                                    msg.contains("attachment_bound_only")
                                ) {
                                    throw e
                                }
                                if (attempt < 3) {
                                    // Relay/Mac rate limits heal with a
                                    // longer pause; other errors retry fast.
                                    delay(
                                        if (msg.contains("rate_limited")) {
                                            2_500L * (attempt + 1)
                                        } else {
                                            600L * (attempt + 1)
                                        },
                                    )
                                }
                            }
                        }
                        if (!delivered) {
                            throw lastError
                                ?: RemoteException("附件分片上传失败，请重试")
                        }
                        sentInFile += expected
                        report(sentInFile)
                    }
                }
                rpcBoundE2ee(
                    "relay.attachmentFinish",
                    buildJsonObject { put("uploadId", draft.uploadId) },
                )
            }
            sentBefore += draft.sizeBytes
            report(draft.sizeBytes)
        }
    }

    /** Best-effort abort (draft removed before sending). */
    suspend fun abortAttachmentUpload(uploadId: String) {
        runCatching {
            rpcBoundE2ee(
                "relay.attachmentAbort",
                buildJsonObject { put("uploadId", uploadId) },
            )
        }
    }

    private fun attachmentIdsJson(drafts: List<RemoteAttachmentDraft>): JsonArray =
        JsonArray(drafts.map { JsonPrimitive(it.uploadId) })

    /**
     * Dispatch a task. When offline (or the send fails because the host
     * dropped), the task is persisted in the offline queue with its
     * clientRequestId and flushed on reconnect — never silently lost and
     * never double-dispatched (Mac dedupes by deviceId+clientRequestId).
     * Returns a user-facing result line.
     */
    suspend fun dispatch(
        text: String,
        group: String?,
        member: String?,
        attachments: List<RemoteAttachmentDraft> = emptyList(),
        clientRequestId: String = UUID.randomUUID().toString(),
        onProgress: (RemoteAttachmentProgress) -> Unit = {},
    ): String {
        val trimmed = text.trim()
        require(trimmed.isNotEmpty() || attachments.isNotEmpty()) { "任务内容不能为空" }
        require(trimmed.length <= 8_000) { "任务内容超过 8000 字上限" }
        if (attachments.isNotEmpty() && !isConnected) {
            throw RemoteException(
                "电脑离线：带附件的任务不能排队（附件不落离线队列），" +
                    "草稿已保留，上线后点重试发送",
            )
        }
        if (attachments.isNotEmpty()) {
            uploadAttachments(attachments, onProgress)
        }
        if (!isConnected) {
            enqueue(clientRequestId, trimmed, group, member)
            ensureConnected()
            return "电脑当前离线，任务已排队，上线后自动发送"
        }
        return try {
            val record = sendDispatch(clientRequestId, trimmed, group, member, attachments)
            "已派活到「${record.group.ifEmpty { record.member }}」，状态：${statusLabel(record.status)}"
        } catch (e: RemoteException) {
            if (attachments.isEmpty() &&
                (e.message?.contains("离线") == true || e.message?.contains("断开") == true)
            ) {
                enqueue(clientRequestId, trimmed, group, member)
                "发送时连接中断，任务已排队，重连后自动发送"
            } else {
                throw e
            }
        }
    }

    private fun enqueue(clientRequestId: String, text: String, group: String?, member: String?) {
        val now = System.currentTimeMillis()
        updateState { state ->
            state.copy(
                remoteQueue = state.remoteQueue + RemoteQueuedDispatch(
                    clientRequestId = clientRequestId,
                    text = text, group = group, member = member, queuedAtMs = now,
                ),
                remoteDispatches = capDispatches(
                    listOf(
                        RemoteDispatchRecord(
                            dispatchId = "queued:$clientRequestId",
                            clientRequestId = clientRequestId,
                            text = text,
                            group = group ?: "",
                            member = member ?: "",
                            status = "queued",
                            createdAtMs = now, updatedAtMs = now,
                        ),
                    ) + state.remoteDispatches,
                ),
            )
        }
    }

    private suspend fun sendDispatch(
        clientRequestId: String, text: String, group: String?, member: String?,
        attachments: List<RemoteAttachmentDraft> = emptyList(),
    ): RemoteDispatchRecord {
        val params = buildJsonObject {
            put("text", text)
            if (!group.isNullOrBlank()) put("group", group)
            if (!member.isNullOrBlank()) put("member", member)
            put("clientRequestId", clientRequestId)
            if (attachments.isNotEmpty()) {
                put("attachmentUploadIds", attachmentIdsJson(attachments))
            }
        }
        val data = if (attachments.isNotEmpty()) {
            rpcBoundE2ee("relay.dispatch", params)
        } else {
            rpc("relay.dispatch", params)
        }
        val now = System.currentTimeMillis()
        val record = RemoteDispatchRecord(
            dispatchId = data.str("dispatchId") ?: clientRequestId,
            clientRequestId = clientRequestId,
            text = text,
            group = data.str("group") ?: group ?: "",
            member = data.str("member") ?: member ?: "",
            status = data.str("status") ?: "running",
            createdAtMs = now, updatedAtMs = now,
        )
        updateState { state ->
            state.copy(
                remoteQueue = state.remoteQueue.filterNot {
                    it.clientRequestId == clientRequestId
                },
                remoteDispatches = capDispatches(
                    listOf(record) + state.remoteDispatches.filterNot {
                        it.clientRequestId == clientRequestId ||
                            it.dispatchId == record.dispatchId
                    },
                ),
            )
        }
        return record
    }

    private suspend fun flushQueue() {
        val queued = readState().remoteQueue
        for (item in queued) {
            if (!isConnected) return
            try {
                sendDispatch(item.clientRequestId, item.text, item.group, item.member)
            } catch (e: RemoteException) {
                // Stay queued; a later reconnect retries with the same id.
                if (e.message?.contains("离线") == true ||
                    e.message?.contains("断开") == true
                ) {
                    return
                }
                // Permanent rejection: drop from queue, mark the record.
                updateState { state ->
                    state.copy(
                        remoteQueue = state.remoteQueue.filterNot {
                            it.clientRequestId == item.clientRequestId
                        },
                        remoteDispatches = state.remoteDispatches.map { record ->
                            if (record.clientRequestId == item.clientRequestId) {
                                record.copy(
                                    status = "error",
                                    updatedAtMs = System.currentTimeMillis(),
                                    replies = listOf(
                                        RemoteDispatchReplyRecord(
                                            status = "error",
                                            error = e.message,
                                        ),
                                    ),
                                )
                            } else {
                                record
                            }
                        },
                    )
                }
            }
        }
    }

    suspend fun refreshDispatch(dispatchId: String, throttleMs: Long = 0) {
        if (!isConnected || dispatchId.startsWith("queued:")) return
        val now = System.currentTimeMillis()
        if (throttleMs > 0) {
            val last = lastStatusFetchAt[dispatchId] ?: 0L
            if (now - last < throttleMs) return
        }
        lastStatusFetchAt[dispatchId] = now
        val data = try {
            rpc(
                "relay.dispatchStatus",
                buildJsonObject { put("dispatchId", dispatchId) },
            )
        } catch (_: RemoteException) {
            return
        }
        val replies = (data["replies"] as? JsonArray)?.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            RemoteDispatchReplyRecord(
                sender = obj.str("sender") ?: "",
                status = obj.str("status") ?: "",
                content = (obj.str("content") ?: "").take(8_000),
                error = obj.str("error"),
                fileNames = (obj["files"] as? JsonArray)?.mapNotNull { fileEl ->
                    val file = fileEl as? JsonObject ?: return@mapNotNull null
                    val name = file.str("name") ?: return@mapNotNull null
                    val size = file.long("sizeBytes") ?: 0L
                    if (size > 0) "$name（${formatBytes(size)}）" else name
                }?.take(20) ?: emptyList(),
            )
        }?.take(30) ?: emptyList()
        updateState { state ->
            state.copy(
                remoteDispatches = state.remoteDispatches.map { record ->
                    if (record.dispatchId == dispatchId) {
                        record.copy(
                            group = data.str("group") ?: record.group,
                            status = data.str("status") ?: record.status,
                            nudges = data.int("nudges") ?: record.nudges,
                            updatedAtMs = System.currentTimeMillis(),
                            replies = replies,
                        )
                    } else {
                        record
                    }
                },
            )
        }
        if (data.str("status") == "waiting_confirmation") {
            refreshConfirmations()
        }
    }

    suspend fun nudge(dispatchId: String, text: String?): String {
        val data = rpc(
            "relay.dispatchNudge",
            buildJsonObject {
                put("dispatchId", dispatchId)
                if (!text.isNullOrBlank()) put("text", text.trim().take(2_000))
            },
        )
        updateState { state ->
            state.copy(
                remoteDispatches = state.remoteDispatches.map { record ->
                    if (record.dispatchId == dispatchId) {
                        record.copy(
                            nudges = data.int("nudges") ?: (record.nudges + 1),
                            updatedAtMs = System.currentTimeMillis(),
                        )
                    } else {
                        record
                    }
                },
            )
        }
        return "已催促（第 ${data.int("nudges") ?: "?"} 次）"
    }

    suspend fun createGroup(name: String, members: List<String>): String {
        val trimmed = name.trim()
        require(trimmed.isNotEmpty() && trimmed.length <= 32) { "群名须为 1–32 字" }
        // Batch A: members are picked explicitly on the phone. An empty
        // list used to mean "Mac defaults to all accounts", which is
        // exactly the 无法选择群成员 complaint — never send empty.
        val picked = normalizePickedGroupMembers(members)
        require(picked.isNotEmpty()) { "至少选择 1 位群成员" }
        val data = rpc(
            "relay.dispatchCreateGroup",
            buildJsonObject {
                put("name", trimmed)
                put(
                    "members",
                    kotlinx.serialization.json.JsonArray(
                        picked.map { JsonPrimitive(it) },
                    ),
                )
            },
        )
        refreshAll()
        // Enter the group right away (created or pre-existing same name).
        data.str("id")?.takeIf { it.isNotBlank() }?.let { openGroup(it) }
        return if (data.bool("created") == true) {
            "已创建群「$trimmed」（${picked.size} 位成员）"
        } else {
            "群「$trimmed」已存在，已为你打开"
        }
    }

    fun removeDispatchRecord(dispatchId: String) {
        updateState { state ->
            state.copy(
                remoteDispatches = state.remoteDispatches.filterNot {
                    it.dispatchId == dispatchId
                },
                remoteQueue = state.remoteQueue.filterNot {
                    "queued:${it.clientRequestId}" == dispatchId
                },
            )
        }
    }

    private fun startStatusPolling() {
        pollJob?.cancel()
        pollJob = scope.launch {
            // Reconcile running dispatches on (re)connect, then poll while
            // the session is up; events accelerate this but are not relied on.
            pollRunningDispatches()
            var tick = 0
            while (isConnected) {
                delay(15_000)
                if (!isConnected) break
                tick += 1
                pollRunningDispatches()
                refreshConfirmations()
                checkLoginSyncCommands()
                if (tick % 2 == 0) runCatching { refreshSnapshot() }
            }
        }
    }

    private suspend fun pollRunningDispatches() {
        val running = readState().remoteDispatches
            .filter { it.status == "running" || it.status == "waiting_confirmation" }
            .take(5)
        for (record in running) {
            if (!isConnected) return
            refreshDispatch(record.dispatchId, throttleMs = 5_000)
        }
    }

    private fun capDispatches(list: List<RemoteDispatchRecord>): List<RemoteDispatchRecord> =
        list.take(50)

    // ---- remote-host UI (1.12.0) ---------------------------------------------
    // Original Switcher shell, Mac data: accounts/groups/chat are read
    // and driven over the relay. Chat replies stream by short polling
    // while generating (Mac read-back of its WebView) plus ui.updated
    // push events; group replies poll getGroup while members run.

    suspend fun refreshSnapshot() {
        if (!isConnected) return
        val data = rpc("relay.snapshot", JsonObject(emptyMap()))
        lastSnapshotAtMs = System.currentTimeMillis()
        val accounts = (data["accounts"] as? JsonArray)?.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val id = obj.str("id") ?: return@mapNotNull null
            RemoteAccount(
                id = id,
                alias = obj.str("alias") ?: id,
                authState = obj.str("authState") ?: "",
                botState = obj.str("botState") ?: "idle",
                pinned = obj.bool("pinned") ?: false,
                warm = obj.bool("warm") ?: false,
                email = obj.str("email"),
                avatarUrl = obj.str("avatarUrl"),
                quotaText = obj.str("quotaText"),
                quotaRemainingPercent = obj.int("quotaPercent")?.coerceIn(0, 100),
            )
        } ?: emptyList()
        val groups = (data["groups"] as? JsonArray)?.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val id = obj.str("id") ?: return@mapNotNull null
            val memberNames = (obj["members"] as? JsonArray)?.mapNotNull { m ->
                (m as? JsonObject)?.str("name")
            } ?: emptyList()
            RemoteGroupChat(
                id = id,
                name = obj.str("name") ?: id,
                memberNames = memberNames,
                messageCount = obj.int("messageCount") ?: 0,
                lastPreview = obj.str("lastPreview") ?: "",
                workflowMode = obj.str("workflowMode") ?: "",
                memoryIsolated = obj.bool("memoryIsolated") ?: false,
            )
        } ?: emptyList()
        val directs = (data["directChats"] as? JsonArray)?.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val id = obj.str("id") ?: return@mapNotNull null
            RemoteDirectChat(
                id = id,
                title = obj.str("title") ?: id,
                memberName = obj.str("memberName") ?: "",
                messageCount = obj.int("messageCount") ?: 0,
                lastPreview = obj.str("lastPreview") ?: "",
                memoryIsolated = obj.bool("memoryIsolated") ?: false,
            )
        } ?: emptyList()
        _state.update { state ->
            // Keep the phone's selection; only adopt the Mac's active
            // account when nothing is selected yet (first connect).
            val selected = state.selectedAccountId
                ?.takeIf { id -> accounts.any { it.id == id } }
                ?: data.str("activeAccountId")?.takeIf { id ->
                    accounts.any { it.id == id }
                }
                ?: accounts.firstOrNull()?.id
            state.copy(
                accounts = accounts,
                groupChats = groups,
                directChats = directs,
                hostActiveAccountId = data.str("activeAccountId"),
                selectedAccountId = selected,
                lastSyncAtMs = System.currentTimeMillis(),
            )
        }
    }

    private fun refreshSnapshotThrottled() {
        if (!isConnected) return
        if (System.currentTimeMillis() - lastSnapshotAtMs < 2_000) return
        if (snapshotRefreshJob?.isActive == true) return
        snapshotRefreshJob = scope.launch { runCatching { refreshSnapshot() } }
    }

    /** Select an account in the drawer/bottom bar and open its chat. */
    fun openAccount(accountId: String) {
        _state.update {
            it.copy(
                selectedAccountId = accountId,
                selectedGroupId = null,
                groupDetail = null,
                threads = emptyList(),
                chat = if (it.chat?.accountId == accountId) it.chat
                else RemoteChatState(accountId = accountId, loading = true),
            )
        }
        groupPollJob?.cancel()
        scope.launch { refreshChat() }
        startChatPolling()
    }

    suspend fun refreshChat() {
        val accountId = _state.value.selectedAccountId ?: return
        if (!isConnected) return
        runCatching {
            val data = rpc(
                "relay.getChat",
                buildJsonObject { put("accountId", accountId) },
            )
            applyChatPayload(accountId, data)
        }.onFailure { e ->
            _state.update { state ->
                val chat = state.chat
                if (chat?.accountId == accountId) {
                    state.copy(
                        chat = chat.copy(
                            loading = false,
                            error = e.message ?: "读取聊天失败",
                        ),
                    )
                } else {
                    state
                }
            }
        }
    }

    private fun applyChatPayload(accountId: String, data: JsonObject) {
        val messages = parseChatMessages(data)
        _state.update { state ->
            if (state.selectedAccountId != accountId) return@update state
            val pendingEcho = state.chat?.messages
                ?.filter { it.pending }
                ?.filter { echo ->
                    messages.none {
                        it.role == "user" && it.content == echo.content
                    }
                } ?: emptyList()
            state.copy(
                chat = RemoteChatState(
                    accountId = accountId,
                    title = data.str("title") ?: "Muse",
                    isGenerating = data.bool("isGenerating") ?: false,
                    hasPendingApproval = data.bool("hasPendingApproval") ?: false,
                    messages = messages + pendingEcho,
                    loading = false,
                    error = null,
                    updatedAtMs = System.currentTimeMillis(),
                ),
            )
        }
    }

    private fun parseChatMessages(data: JsonObject): List<RemoteChatMessage> =
        (data["messages"] as? JsonArray)?.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val content = (obj.str("content") ?: "").take(20_000)
            val images = obj.strList("images")
                .filter { it.startsWith("http") || it.startsWith("data:image/") }
                .take(4)
            if (content.isBlank() && images.isEmpty()) return@mapNotNull null
            RemoteChatMessage(
                role = if (obj.str("role") == "user") "user" else "assistant",
                content = content,
                images = images,
            )
        }?.takeLast(120) ?: emptyList()

    private fun startChatPolling() {
        chatPollJob?.cancel()
        chatPollJob = scope.launch {
            while (true) {
                val chat = _state.value.chat
                val generating = chat?.isGenerating == true ||
                    chat?.messages?.any { it.pending } == true ||
                    _state.value.sendingChat
                // Fast while a reply streams in, slow heartbeat otherwise
                // (ui.updated events cover most idle changes).
                delay(if (generating) 2_500 else 10_000)
                if (_state.value.selectedAccountId == null) break
                if (isConnected) refreshChat()
            }
        }
    }

    fun stopChatPolling() {
        chatPollJob?.cancel()
        groupPollJob?.cancel()
    }

    suspend fun sendChat(
        text: String,
        attachments: List<RemoteAttachmentDraft> = emptyList(),
        clientRequestId: String = UUID.randomUUID().toString(),
        onProgress: (RemoteAttachmentProgress) -> Unit = {},
    ): String {
        val trimmed = text.trim()
        require(trimmed.isNotEmpty() || attachments.isNotEmpty()) { "消息不能为空" }
        require(trimmed.length <= 8_000) { "消息超过 8000 字上限" }
        val accountId = _state.value.selectedAccountId
            ?: throw RemoteException("尚未选择账号")
        if (!isConnected) throw RemoteException("电脑离线，无法发送（消息未排队）")
        _state.update { state ->
            val chat = state.chat
            state.copy(
                sendingChat = true,
                chat = chat?.copy(
                    messages = chat.messages + RemoteChatMessage(
                        role = "user",
                        content = trimmed.ifEmpty { "请查看并分析附件内容。" } +
                            if (attachments.isEmpty()) ""
                            else "\n[附件 ×${attachments.size}：" +
                                attachments.joinToString("、") { it.name } + "]",
                        pending = true,
                    ),
                    isGenerating = true,
                    error = null,
                ),
            )
        }
        startChatPolling()
        return try {
            if (attachments.isNotEmpty()) {
                uploadAttachments(attachments, onProgress)
            }
            val params = buildJsonObject {
                put("accountId", accountId)
                put("text", trimmed)
                put("clientRequestId", clientRequestId)
                if (attachments.isNotEmpty()) {
                    put("attachmentUploadIds", attachmentIdsJson(attachments))
                }
            }
            if (attachments.isNotEmpty()) {
                rpcBoundE2ee("relay.sendChat", params)
            } else {
                rpc("relay.sendChat", params)
            }
            scope.launch {
                delay(1_200)
                refreshChat()
                refreshSnapshotThrottled()
            }
            "已发送到 Mac 上的账号，回复实时同步中"
        } catch (e: Exception) {
            _state.update { state ->
                val chat = state.chat
                state.copy(
                    chat = chat?.copy(
                        messages = chat.messages.filterNot { it.pending },
                        isGenerating = false,
                        error = e.message ?: "发送失败",
                    ),
                )
            }
            throw e
        } finally {
            _state.update { it.copy(sendingChat = false) }
        }
    }

    suspend fun newChat(): String {
        val accountId = _state.value.selectedAccountId
            ?: throw RemoteException("尚未选择账号")
        if (!isConnected) throw RemoteException("电脑离线，无法新建会话")
        // Clear first so a pending echo from the old thread can never
        // leak into the fresh one; restore the old chat on failure.
        val previousChat = _state.value.chat
        _state.update { state ->
            state.copy(
                chat = RemoteChatState(accountId = accountId, loading = true),
                threads = emptyList(),
            )
        }
        return try {
            // Mac clicks the real 新建旁聊 control and verifies a fresh
            // thread (batch A; loading muse.ai/ root was the main chat,
            // not a new conversation). It returns the new chat payload.
            val data = rpc(
                "relay.newChat",
                buildJsonObject { put("accountId", accountId) },
            )
            if (data["messages"] != null) {
                applyChatPayload(accountId, data)
            } else {
                // Older Mac build: no payload, read back after a beat.
                scope.launch {
                    delay(900)
                    refreshChat()
                }
            }
            startChatPolling()
            "已在 Mac 上为该账号新建会话"
        } catch (e: Exception) {
            _state.update { state ->
                if (state.selectedAccountId == accountId) {
                    state.copy(chat = previousChat)
                } else {
                    state
                }
            }
            throw e
        }
    }

    suspend fun loadThreads() {
        val accountId = _state.value.selectedAccountId ?: return
        if (!isConnected) return
        _state.update { it.copy(threadsLoading = true) }
        try {
            val data = rpc(
                "relay.listThreads",
                buildJsonObject { put("accountId", accountId) },
            )
            val threads = (data["threads"] as? JsonArray)?.mapNotNull { el ->
                val obj = el as? JsonObject ?: return@mapNotNull null
                val title = obj.str("title") ?: obj.str("label")
                    ?: return@mapNotNull null
                RemoteThreadItem(
                    title = title,
                    href = obj.str("href"),
                    preview = obj.str("preview") ?: "",
                    active = obj.bool("active") ?: false,
                    unread = obj.bool("unread") ?: false,
                    isSideChat = obj.bool("isSideChat") ?: false,
                )
            } ?: emptyList()
            _state.update { it.copy(threads = threads) }
        } finally {
            _state.update { it.copy(threadsLoading = false) }
        }
    }

    suspend fun selectThread(thread: RemoteThreadItem): String {
        val accountId = _state.value.selectedAccountId
            ?: throw RemoteException("尚未选择账号")
        _state.update { state ->
            state.copy(
                chat = RemoteChatState(
                    accountId = accountId, title = thread.title, loading = true,
                ),
            )
        }
        val data = rpc(
            "relay.selectThread",
            buildJsonObject {
                put("accountId", accountId)
                thread.href?.let { put("href", it) }
                put("label", thread.title)
            },
        )
        applyChatPayload(accountId, data)
        startChatPolling()
        return "已切换到「${thread.title}」"
    }

    suspend fun refreshQuota(): String {
        rpc("relay.refreshQuota", JsonObject(emptyMap()))
        refreshSnapshot()
        return "已让 Mac 刷新各账号额度"
    }

    /** Open a group chat (list -> detail) and poll while members run. */
    fun openGroup(groupId: String) {
        val summary = _state.value.groupChats.firstOrNull { it.id == groupId }
        _state.update {
            it.copy(
                selectedGroupId = groupId,
                groupDetail = RemoteGroupDetail(
                    id = groupId,
                    name = summary?.name ?: groupId,
                    memberNames = summary?.memberNames ?: emptyList(),
                    workflowMode = normalizeGroupWorkflow(summary?.workflowMode),
                    memoryIsolated = summary?.memoryIsolated ?: false,
                    loading = true,
                ),
            )
        }
        chatPollJob?.cancel()
        scope.launch { refreshGroupDetail() }
        startGroupPolling()
    }

    fun closeGroup() {
        _state.update { it.copy(selectedGroupId = null, groupDetail = null) }
        groupPollJob?.cancel()
        if (_state.value.selectedAccountId != null) {
            scope.launch { refreshChat() }
            startChatPolling()
        }
    }

    suspend fun refreshGroupDetail() {
        if (_state.value.groupDetail?.containerKind == "direct") {
            refreshDirectDetail()
            return
        }
        val groupId = _state.value.selectedGroupId ?: return
        if (!isConnected) return
        runCatching {
            val data = rpc(
                "relay.getGroup",
                buildJsonObject { put("groupId", groupId) },
            )
            val memberNames = (data["members"] as? JsonArray)?.mapNotNull { m ->
                (m as? JsonObject)?.str("name")
            } ?: emptyList()
            val messages = (data["messages"] as? JsonArray)?.mapNotNull { el ->
                val obj = el as? JsonObject ?: return@mapNotNull null
                val files = (obj["files"] as? JsonArray)?.mapNotNull { f ->
                    val fo = f as? JsonObject ?: return@mapNotNull null
                    parseRemoteGroupFile(fo)
                } ?: emptyList()
                RemoteGroupMessage(
                    id = obj.str("id") ?: "",
                    role = obj.str("role") ?: "",
                    senderName = obj.str("senderName") ?: "",
                    content = (obj.str("content") ?: "").take(20_000),
                    status = obj.str("status") ?: "",
                    createdAtMs = obj.long("createdAtMs") ?: 0L,
                    error = obj.str("error"),
                    files = files,
                )
            } ?: emptyList()
            _state.update { state ->
                if (state.selectedGroupId != groupId) return@update state
                state.copy(
                    groupDetail = RemoteGroupDetail(
                        id = groupId,
                        name = data.str("name") ?: state.groupDetail?.name ?: "",
                        memberNames = memberNames,
                        workflowMode = normalizeGroupWorkflow(
                            data.str("workflowMode")
                                ?: state.groupDetail?.workflowMode,
                        ),
                        memoryIsolated = data.bool("memoryIsolated")
                            ?: state.groupDetail?.memoryIsolated ?: false,
                        messages = messages,
                        loading = false,
                        error = null,
                        updatedAtMs = System.currentTimeMillis(),
                    ),
                )
            }
        }.onFailure { e ->
            _state.update { state ->
                val detail = state.groupDetail
                if (detail?.id == groupId) {
                    state.copy(
                        groupDetail = detail.copy(
                            loading = false,
                            error = e.message ?: "读取群聊失败",
                        ),
                    )
                } else {
                    state
                }
            }
        }
    }

    private fun startGroupPolling() {
        groupPollJob?.cancel()
        groupPollJob = scope.launch {
            while (true) {
                val busy = _state.value.groupDetail?.isBusy == true ||
                    _state.value.sendingGroup
                delay(if (busy) 3_000 else 10_000)
                if (_state.value.selectedGroupId == null) break
                if (isConnected) {
                    if (_state.value.groupDetail?.containerKind == "direct") {
                        refreshDirectDetail()
                    } else {
                        refreshGroupDetail()
                    }
                }
            }
        }
    }

    private fun parseRemoteGroupFile(fo: JsonObject): RemoteGroupFile =
        RemoteGroupFile(
            kind = fo.str("kind") ?: "",
            name = fo.str("name") ?: "",
            sizeBytes = fo.long("sizeBytes") ?: 0L,
            url = fo.str("url"),
            imageDataUrl = fo.str("imageDataUrl")
                ?.takeIf { it.startsWith("data:image/") },
            fileId = fo.str("fileId") ?: "",
            source = fo.str("source") ?: "",
            containerKind = fo.str("containerKind") ?: "",
            containerId = fo.str("containerId") ?: "",
            messageId = fo.str("messageId") ?: "",
            mimeType = fo.str("mimeType") ?: "",
            sha256 = fo.str("sha256"),
            downloadable = fo.bool("downloadable") ?: false,
            saveError = fo.str("saveError"),
        )

    /** Open a Mac direct chat read-only (1.13.11): history + media
     *  download; sending stays on the account/dispatch paths. */
    fun openDirect(chatId: String) {
        val summary = _state.value.directChats.firstOrNull { it.id == chatId }
        _state.update {
            it.copy(
                selectedGroupId = chatId,
                groupDetail = RemoteGroupDetail(
                    id = chatId,
                    name = summary?.title ?: chatId,
                    memberNames = listOfNotNull(
                        summary?.memberName?.takeIf { n -> n.isNotBlank() },
                    ),
                    memoryIsolated = summary?.memoryIsolated ?: false,
                    containerKind = "direct",
                    loading = true,
                ),
            )
        }
        chatPollJob?.cancel()
        scope.launch { refreshDirectDetail() }
        startGroupPolling()
    }

    suspend fun refreshDirectDetail() {
        val detail = _state.value.groupDetail ?: return
        if (detail.containerKind != "direct") return
        val chatId = detail.id
        if (!isConnected) return
        runCatching {
            val data = rpc(
                "relay.getDirect",
                buildJsonObject { put("chatId", chatId) },
            )
            val messages = (data["messages"] as? JsonArray)?.mapNotNull { el ->
                val obj = el as? JsonObject ?: return@mapNotNull null
                val files = (obj["files"] as? JsonArray)?.mapNotNull { f ->
                    (f as? JsonObject)?.let { parseRemoteGroupFile(it) }
                } ?: emptyList()
                RemoteGroupMessage(
                    id = obj.str("id") ?: "",
                    role = obj.str("role") ?: "",
                    senderName = obj.str("senderName") ?: "",
                    content = (obj.str("content") ?: "").take(20_000),
                    status = obj.str("status") ?: "",
                    createdAtMs = obj.long("createdAtMs") ?: 0L,
                    error = obj.str("error"),
                    files = files,
                )
            } ?: emptyList()
            _state.update { state ->
                if (state.groupDetail?.id != chatId) return@update state
                state.copy(
                    groupDetail = state.groupDetail.copy(
                        name = data.str("name") ?: state.groupDetail.name,
                        messages = messages,
                        loading = false,
                        error = null,
                        updatedAtMs = System.currentTimeMillis(),
                    ),
                )
            }
        }.onFailure { e ->
            _state.update { state ->
                val d = state.groupDetail
                if (d?.id == chatId) {
                    state.copy(
                        groupDetail = d.copy(
                            loading = false,
                            error = e.message ?: "读取单聊失败",
                        ),
                    )
                } else {
                    state
                }
            }
        }
    }

    // ---- media download (1.13.11, Mac -> phone) -------------------------
    // Chunked pull over the bound-device E2E channel (relay or
    // LAN-bound; never plaintext). Partial files persist in cache so
    // a dropped connection resumes from the last whole chunk instead
    // of restarting; per-chunk + whole-file sha256 are verified.

    data class DownloadedMedia(
        val file: File,
        val name: String,
        val mimeType: String,
        val kind: String,
        val sizeBytes: Long,
    )

    private fun sha256HexOfFile(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    suspend fun downloadMedia(
        ref: RemoteGroupFile,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ): DownloadedMedia {
        require(ref.hasDownloadRef) {
            ref.saveError?.let { "该文件本体取回失败：$it" }
                ?: "该文件在 Mac 上没有可下载本体（旧版本 Mac 或仅远程链接）"
        }
        if (!isConnected) throw RemoteException("电脑离线，无法下载（已下载部分保留，重连后可续传）")
        val params = buildJsonObject {
            put("containerKind", ref.containerKind)
            put("containerId", ref.containerId)
            put("messageId", ref.messageId)
            put("source", ref.source)
            put("fileId", ref.fileId)
        }
        val info = rpcBoundE2ee("relay.mediaInfo", params)
        val total = info.long("sizeBytes") ?: 0L
        val sha = (info.str("sha256") ?: "").lowercase()
        val chunkBytes = (info.long("chunkBytes") ?: 0L).takeIf { it > 0 }
            ?: throw RemoteException("Mac 返回的媒体信息无效")
        val totalChunks = info.int("totalChunks") ?: 0
        val name = sanitizeMediaFileName(
            info.str("name") ?: ref.name.ifBlank { "musemux-file" },
        )
        val mime = info.str("mimeType") ?: ref.mimeType
        val kind = info.str("kind") ?: ref.kind
        require(total > 0 && totalChunks > 0 && sha.length == 64) {
            "Mac 返回的媒体信息无效"
        }
        return withContext(Dispatchers.IO) {
            val dir = File(appContext.cacheDir, "remote-media")
                .apply { mkdirs() }
            val key = sha256Hex(ref.mediaKey.toByteArray(Charsets.UTF_8))
                .take(32)
            val ext = name.substringAfterLast('.', "")
                .filter { it.isLetterOrDigit() }.take(8)
            val finalFile = File(dir, if (ext.isEmpty()) key else "$key.$ext")
            if (finalFile.isFile && finalFile.length() == total &&
                sha256HexOfFile(finalFile) == sha
            ) {
                onProgress(total, total)
                return@withContext DownloadedMedia(
                    finalFile, name, mime, kind, total,
                )
            }
            val part = File(dir, "$key.part")
            val meta = File(dir, "$key.meta")
            val metaText = "$total|$sha"
            if (part.isFile && runCatching { meta.readText() }
                    .getOrNull() != metaText
            ) {
                part.delete()
            }
            meta.writeText(metaText)
            var startChunk = mediaResumeStartChunk(
                if (part.isFile) part.length() else 0L,
                chunkBytes, totalChunks,
            )
            if (startChunk >= totalChunks) {
                // All chunks present but final verify never ran (app
                // killed): verify now, else restart cleanly.
                if (part.isFile && part.length() == total &&
                    sha256HexOfFile(part) == sha
                ) {
                    part.renameTo(finalFile)
                    meta.delete()
                    onProgress(total, total)
                    return@withContext DownloadedMedia(
                        finalFile, name, mime, kind, total,
                    )
                }
                part.delete()
                startChunk = 0
            }
            var downloaded = startChunk * chunkBytes
            onProgress(downloaded, total)
            try {
                java.io.RandomAccessFile(part, "rw").use { raf ->
                    raf.setLength(downloaded)
                    raf.seek(downloaded)
                    for (index in startChunk until totalChunks) {
                        val expected = minOf(
                            chunkBytes, total - index * chunkBytes,
                        ).toInt()
                        var lastError: Exception? = null
                        var written = false
                        for (attempt in 0 until 3) {
                            try {
                                val chunkParams = buildJsonObject {
                                    put("containerKind", ref.containerKind)
                                    put("containerId", ref.containerId)
                                    put("messageId", ref.messageId)
                                    put("source", ref.source)
                                    put("fileId", ref.fileId)
                                    put("index", index)
                                }
                                val data = rpcBoundE2ee(
                                    "relay.mediaChunk", chunkParams,
                                )
                                val b64 = data.str("dataBase64")
                                    ?: throw RemoteException("分片数据缺失")
                                val bytes = Base64.decode(
                                    b64, Base64.DEFAULT,
                                )
                                require(bytes.size == expected) {
                                    "分片大小不符（期望 ${expected}B，实际 ${bytes.size}B）"
                                }
                                val chunkSha = data.str("chunkSha256")
                                if (!chunkSha.isNullOrBlank()) {
                                    require(
                                        sha256Hex(bytes)
                                            .equals(chunkSha, true),
                                    ) { "分片校验失败" }
                                }
                                raf.write(bytes)
                                written = true
                                break
                            } catch (e: Exception) {
                                lastError = e
                                if (attempt < 2) delay(800L * (attempt + 1))
                            }
                        }
                        if (!written) {
                            throw RemoteException(
                                "下载中断（${lastError?.message ?: "网络错误"}）；" +
                                    "已下载 ${downloaded / 1024}KB/${total / 1024}KB，" +
                                    "点重试从断点续传",
                            )
                        }
                        downloaded += expected
                        onProgress(downloaded, total)
                    }
                }
            } catch (e: Exception) {
                // Keep .part + .meta: retry resumes, never restarts.
                throw e
            }
            require(part.length() == total) { "下载大小校验失败，请重试续传" }
            require(sha256HexOfFile(part) == sha) {
                part.delete(); meta.delete()
                "文件哈希校验失败，已丢弃损坏分片，请重新下载"
            }
            finalFile.delete()
            require(part.renameTo(finalFile)) { "下载文件落盘失败" }
            meta.delete()
            DownloadedMedia(finalFile, name, mime, kind, total)
        }
    }

    /**
     * Send a task/message into the open group.
     * Targets: @全体成员 (mentionAll) dispatches every member
     * explicitly; @成员名 targets those members only; no @ means the
     * whole group. [workflowMode] （协作模式） rides along so the Mac
     * applies parallel/commander/review/a2a_relay to this dispatch
     * even if a mode switch raced the send.
     */
    suspend fun sendGroup(
        text: String,
        workflowMode: String? = null,
        attachments: List<RemoteAttachmentDraft> = emptyList(),
        clientRequestId: String = UUID.randomUUID().toString(),
        onProgress: (RemoteAttachmentProgress) -> Unit = {},
    ): String {
        val trimmed = text.trim()
        require(trimmed.isNotEmpty() || attachments.isNotEmpty()) { "消息不能为空" }
        require(trimmed.length <= 8_000) { "消息超过 8000 字上限" }
        val groupId = _state.value.selectedGroupId
            ?: throw RemoteException("尚未打开群聊")
        if (!isConnected) throw RemoteException("电脑离线，无法发送（消息未排队）")
        val members = _state.value.groupDetail?.memberNames ?: emptyList()
        val targets = remoteGroupTargets(trimmed, members)
        val mode = normalizeGroupWorkflow(
            workflowMode ?: _state.value.groupDetail?.workflowMode,
        )
        _state.update { it.copy(sendingGroup = true) }
        startGroupPolling()
        return try {
            if (attachments.isNotEmpty()) {
                uploadAttachments(attachments, onProgress)
            }
            val groupParams = buildJsonObject {
                    put("groupId", groupId)
                    put("text", trimmed)
                    put("workflowMode", mode)
                    if (targets.mentionAll) {
                        put("mentionAll", true)
                        put(
                            "targets",
                            JsonArray(members.map { JsonPrimitive(it) }),
                        )
                    } else if (targets.memberNames.isNotEmpty()) {
                        put(
                            "targets",
                            JsonArray(
                                targets.memberNames.map { JsonPrimitive(it) },
                            ),
                        )
                    }
                    put("clientRequestId", clientRequestId)
                    if (attachments.isNotEmpty()) {
                        put("attachmentUploadIds", attachmentIdsJson(attachments))
                    }
                }
            if (attachments.isNotEmpty()) {
                rpcBoundE2ee("relay.sendGroup", groupParams)
            } else {
                rpc("relay.sendGroup", groupParams)
            }
            scope.launch {
                delay(800)
                refreshGroupDetail()
                refreshSnapshotThrottled()
            }
            val modeLabel = groupWorkflowLabel(mode, isEn = false)
            when {
                targets.mentionAll ->
                    "已派给全体成员（${members.size} 人 · $modeLabel 模式），状态实时同步中"
                targets.memberNames.isNotEmpty() ->
                    "已派给「${targets.memberNames.joinToString("、")}」" +
                        "（$modeLabel 模式），状态实时同步中"
                else -> "已发到群里（$modeLabel 模式），成员状态实时同步中"
            }
        } finally {
            _state.update { it.copy(sendingGroup = false) }
        }
    }

    /**
     * Switch the open group's 协作模式 on the Mac (persisted there,
     * same store the Mac workflow bar writes). Optimistic locally;
     * reverts and throws on failure so the UI can toast the reason.
     */
    suspend fun setGroupWorkflow(mode: String): String {
        val normalized = normalizeGroupWorkflow(mode)
        val groupId = _state.value.selectedGroupId
            ?: throw RemoteException("尚未打开群聊")
        if (!isConnected) throw RemoteException("电脑离线，无法切换协作模式")
        val previous = _state.value.groupDetail?.workflowMode ?: "parallel"
        if (previous == normalized) {
            return "协作模式已是「${groupWorkflowLabel(normalized, false)}」"
        }
        _state.update { state ->
            state.copy(
                groupDetail = state.groupDetail?.copy(workflowMode = normalized),
                groupChats = state.groupChats.map { g ->
                    if (g.id == groupId) g.copy(workflowMode = normalized) else g
                },
            )
        }
        return try {
            rpc(
                "relay.setGroupWorkflow",
                buildJsonObject {
                    put("groupId", groupId)
                    put("workflowMode", normalized)
                },
            )
            scope.launch { refreshSnapshotThrottled() }
            "协作模式已切换为「${groupWorkflowLabel(normalized, false)}」" +
                "（${groupWorkflowDesc(normalized, false)}）"
        } catch (e: Exception) {
            _state.update { state ->
                state.copy(
                    groupDetail = state.groupDetail?.copy(workflowMode = previous),
                    groupChats = state.groupChats.map { g ->
                        if (g.id == groupId) g.copy(workflowMode = previous) else g
                    },
                )
            }
            throw e
        }
    }

    /**
     * 1.13.8: toggle the open Mac group's isolation switches.
     * Turning sync off makes it Mac-local-only and invisible here.
     */
    suspend fun setChatIsolation(
        sync: Boolean?,
        isolated: Boolean?,
        deleteRemoteCopy: Boolean?,
    ): String {
        val groupId = _state.value.selectedGroupId
            ?: throw RemoteException("尚未打开群聊")
        if (!isConnected) throw RemoteException("电脑离线，无法修改对话隔离")
        rpc(
            "relay.setChatIsolation",
            buildJsonObject {
                put("groupId", groupId)
                if (sync != null) put("sync", sync)
                if (isolated != null) put("isolated", isolated)
                if (deleteRemoteCopy != null) {
                    put("deleteRemoteCopy", deleteRemoteCopy)
                }
            },
        )
        if (sync == false) {
            _state.update { state ->
                state.copy(
                    groupChats = state.groupChats.filterNot { it.id == groupId },
                )
            }
            closeGroup()
            return "已设为 Mac 仅本机·已隔离：手机端不可见，历史保留在 Mac"
        }
        if (isolated != null) {
            _state.update { state ->
                state.copy(
                    groupDetail = state.groupDetail?.copy(
                        memoryIsolated = isolated,
                    ),
                    groupChats = state.groupChats.map { g ->
                        if (g.id == groupId) g.copy(memoryIsolated = isolated) else g
                    },
                )
            }
        }
        scope.launch { refreshSnapshotThrottled() }
        return if (isolated == true) "记忆隔离已开启" else "对话隔离设置已更新"
    }

    // ---- foreground service -----------------------------------------------------

    private fun updateForegroundService() {
        val shouldRun = isPaired && readState().remoteKeepAlive &&
            (userWantsConnection || isConnected)
        val intent = Intent(appContext, RemoteKeepAliveService::class.java)
        try {
            if (shouldRun) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    appContext.startForegroundService(intent)
                } else {
                    appContext.startService(intent)
                }
            } else {
                appContext.stopService(intent)
            }
        } catch (_: Exception) {
            // FGS start can be refused from background on Android 12+;
            // the session still works while the app is foreground.
        }
    }

    companion object {
        fun statusLabel(status: String): String = when (status) {
            "running" -> "进行中"
            "waiting_confirmation" -> "等待确认"
            "done" -> "已完成"
            "error" -> "出错"
            "queued" -> "已排队"
            "nudged" -> "已催促"
            else -> status
        }

        fun formatBytes(bytes: Long): String = when {
            bytes >= 1024 * 1024 -> "%.1f MB".format(bytes / 1024.0 / 1024.0)
            bytes >= 1024 -> "%.1f KB".format(bytes / 1024.0)
            else -> "$bytes B"
        }
    }
}

// ---- small JsonObject accessors ------------------------------------------------

internal fun JsonObject.str(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull

internal fun JsonObject.int(key: String): Int? =
    (this[key] as? JsonPrimitive)?.intOrNull

internal fun JsonObject.long(key: String): Long? =
    (this[key] as? JsonPrimitive)?.longOrNull

internal fun JsonObject.bool(key: String): Boolean? =
    (this[key] as? JsonPrimitive)?.booleanOrNull

internal fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject

internal fun JsonObject.strList(key: String): List<String> =
    (this[key] as? JsonArray)?.mapNotNull {
        (it as? JsonPrimitive)?.contentOrNull
    } ?: emptyList()


internal fun LocalApprovalHistoryRecord.toRemoteHistory(): RemoteApprovalHistory =
    RemoteApprovalHistory(
        cardId = cardId,
        member = member,
        group = group,
        kind = kind,
        decisionLabel = decisionLabel,
        atMs = atMs,
        result = result,
        summary = summary,
        source = source,
    )

internal fun RemoteApprovalHistory.toLocalRecord(): LocalApprovalHistoryRecord =
    LocalApprovalHistoryRecord(
        cardId = cardId,
        member = member,
        group = group,
        kind = kind,
        decisionLabel = decisionLabel,
        atMs = atMs,
        result = result,
        summary = summary,
        source = source,
    )
