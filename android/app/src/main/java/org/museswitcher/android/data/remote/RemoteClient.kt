package org.museswitcher.android.data.remote

import android.content.Context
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
    val refreshing: Boolean = false,
    val lastSyncAtMs: Long = 0L,
    val reconnectAttempt: Int = 0,
    // Remote-host UI (1.12.0): Mac accounts/groups/chat mirrored live.
    val accounts: List<RemoteAccount> = emptyList(),
    val groupChats: List<RemoteGroupChat> = emptyList(),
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
    private class LanSession(val hostUrl: String, val token: String)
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
        userWantsConnection = false
        disconnectSocket()
        if (isPaired && !terminalError) {
            _state.update { it.copy(phase = RemotePhase.CONNECTING, hostOnline = null) }
        }
        updateForegroundService()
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

    private fun scheduleReconnect(reason: String) {
        if (mode != Mode.BOUND || !userWantsConnection || terminalError) return
        if (reconnectJob?.isActive == true) return
        reconnectAttempt += 1
        val baseSec = minOf(30L, 1L shl minOf(reconnectAttempt - 1, 5))
        val jitterMs = (0..500).random().toLong()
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
                // Watchdog: no frame (pong/presence/data) for 34s = dead link.
                if (System.currentTimeMillis() - lastFrameAtMs > 34_000) {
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
            code == 4001 -> scheduleReconnect("连接被同一设备的新连接替换")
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

    private fun rpcErrorMessage(error: String?): String {
        if (error.isNullOrBlank()) return "Mac 返回了未知错误"
        val code = error.substringBefore(':').trim()
        val detail = error.substringAfter(':', "").trim()
        val base = when (code) {
            "method_not_allowed" -> "该操作不允许远程执行"
            "invalid_params" -> "参数不合法"
            "not_found" -> "目标不存在（可能已被删除）"
            "rate_limited" -> "请求过于频繁，请稍后再试"
            "host_busy" -> "Mac 正忙，请稍后再试"
            "internal" -> "Mac 内部错误"
            else -> code
        }
        return if (detail.isNotEmpty()) "$base：$detail" else base
    }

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
     * LAN direct RPC: POST {host}/api/rpc {method, params} with the
     * Mac LAN bearer token — the same endpoint/method set the mobile
     * PWA uses (caller .lan on the Mac; confirmation decisions stay
     * bound-device-only there). Host was validated private/.local at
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

    private fun failAllPending(message: String) {
        val pending = pendingRpc.values.toList()
        pendingRpc.clear()
        pending.forEach { it.completeExceptionally(RemoteException(message)) }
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
            val known = readState().notifiedConfirmationIds.toSet()
            val currentIds = list.map { it.cardId }.toSet()
            val newCards = list.filter { it.cardId !in known }
            val resolvedIds = known.filter { it !in currentIds }
            _state.update { it.copy(confirmations = list) }
            if (newCards.isNotEmpty() || resolvedIds.isNotEmpty()) {
                updateState { state ->
                    state.copy(
                        notifiedConfirmationIds =
                            (state.notifiedConfirmationIds.filter { it in currentIds } +
                                currentIds).distinct().takeLast(100),
                    )
                }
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
     * called from the user's second-confirmation dialog.
     */
    suspend fun decideConfirmation(
        card: RemoteConfirmation,
        option: RemoteConfirmationOption,
    ): String {
        if (mode == Mode.LAN) {
            throw RemoteException(
                "局域网直连不能审批确认卡：请切回公网加密中继（已绑定设备）或在 Mac 上处理。" +
                    "确认卡不会自动批准",
            )
        }
        require(card.options.any { it.decision == option.decision }) {
            "该决策不在确认卡选项中"
        }
        val identity = RemoteIdentity.identity()
        val clientRequestId = UUID.randomUUID().toString()
        val ts = System.currentTimeMillis()
        val signText = "musemux-remote/v2/decide\n${identity.deviceId}\n" +
            "${card.cardId}\n${option.decision}\n$clientRequestId\n$ts"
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
            },
        )
        refreshConfirmations()
        pollRunningDispatches()
        return if (data.bool("deduped") == true) {
            "决定已受理（重复提交已去重）"
        } else {
            "已${option.label}，Mac 正在继续原任务"
        }
    }

    /**
     * Dispatch a task. When offline (or the send fails because the host
     * dropped), the task is persisted in the offline queue with its
     * clientRequestId and flushed on reconnect — never silently lost and
     * never double-dispatched (Mac dedupes by deviceId+clientRequestId).
     * Returns a user-facing result line.
     */
    suspend fun dispatch(text: String, group: String?, member: String?): String {
        val trimmed = text.trim()
        require(trimmed.isNotEmpty()) { "任务内容不能为空" }
        require(trimmed.length <= 8_000) { "任务内容超过 8000 字上限" }
        val clientRequestId = UUID.randomUUID().toString()
        if (!isConnected) {
            enqueue(clientRequestId, trimmed, group, member)
            ensureConnected()
            return "电脑当前离线，任务已排队，上线后自动发送"
        }
        return try {
            val record = sendDispatch(clientRequestId, trimmed, group, member)
            "已派活到「${record.group.ifEmpty { record.member }}」，状态：${statusLabel(record.status)}"
        } catch (e: RemoteException) {
            if (e.message?.contains("离线") == true || e.message?.contains("断开") == true) {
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
    ): RemoteDispatchRecord {
        val params = buildJsonObject {
            put("text", text)
            if (!group.isNullOrBlank()) put("group", group)
            if (!member.isNullOrBlank()) put("member", member)
            put("clientRequestId", clientRequestId)
        }
        val data = rpc("relay.dispatch", params)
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
        val data = rpc(
            "relay.dispatchCreateGroup",
            buildJsonObject {
                put("name", trimmed)
                if (members.isNotEmpty()) {
                    put(
                        "members",
                        kotlinx.serialization.json.JsonArray(
                            members.map { JsonPrimitive(it) },
                        ),
                    )
                }
            },
        )
        refreshAll()
        return if (data.bool("created") == true) {
            "已创建群「$trimmed」"
        } else {
            "群「$trimmed」已存在"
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

    suspend fun sendChat(text: String): String {
        val trimmed = text.trim()
        require(trimmed.isNotEmpty()) { "消息不能为空" }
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
                        role = "user", content = trimmed, pending = true,
                    ),
                    isGenerating = true,
                    error = null,
                ),
            )
        }
        startChatPolling()
        return try {
            rpc(
                "relay.sendChat",
                buildJsonObject {
                    put("accountId", accountId)
                    put("text", trimmed)
                },
            )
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
                        messages = chat.messages.filterNot {
                            it.pending && it.content == trimmed
                        },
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
        rpc(
            "relay.newChat",
            buildJsonObject { put("accountId", accountId) },
        )
        _state.update { state ->
            state.copy(
                chat = RemoteChatState(accountId = accountId, loading = true),
                threads = emptyList(),
            )
        }
        scope.launch {
            delay(900)
            refreshChat()
        }
        return "已在 Mac 上为该账号新建对话"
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
                    RemoteGroupFile(
                        kind = fo.str("kind") ?: "",
                        name = fo.str("name") ?: "",
                        sizeBytes = fo.long("sizeBytes") ?: 0L,
                        url = fo.str("url"),
                        imageDataUrl = fo.str("imageDataUrl")
                            ?.takeIf { it.startsWith("data:image/") },
                    )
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
                if (isConnected) refreshGroupDetail()
            }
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
    suspend fun sendGroup(text: String, workflowMode: String? = null): String {
        val trimmed = text.trim()
        require(trimmed.isNotEmpty()) { "消息不能为空" }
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
            rpc(
                "relay.sendGroup",
                buildJsonObject {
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
                },
            )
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
