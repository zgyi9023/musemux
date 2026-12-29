package org.museswitcher.android.data.remote

import java.net.URI
import java.net.URLDecoder

/**
 * Pairing payload + relay URL rules + dispatch DTOs for the bound-device
 * remote mode (docs/remote-relay.md §5.1, §7). Pure JVM, unit-tested.
 */

/** No built-in relay: the pairing payload always carries its own relay
 *  address, and manual entry asks for the user's self-hosted relay
 *  (see relay-worker/ in the repo). Never ship a personal relay here. */
const val DEFAULT_RELAY_URL = ""

data class PairPayload(
    val relayUrl: String,
    val roomId: String,
    val hostDeviceId: String,
    val hostFingerprint: String,
    /** One-time pairing token, base64url (128 bit). Never persisted/logged. */
    val pairToken: String,
    val expiresAtSec: Long,
)

sealed interface PairPayloadResult {
    data class Ok(val payload: PairPayload) : PairPayloadResult
    data class Error(val message: String) : PairPayloadResult
}

/** LAN direct pairing from the Mac "局域网 / Tailscale 直连" QR:
 *  `http://192.168.x.x:17420/#pair=<token>`. The token is the Mac's
 *  LAN bearer token (same one the mobile PWA uses); it is only ever
 *  sent to a private/.local host, never to a public http address. */
data class LanPairPayload(
    val hostUrl: String,
    val token: String,
)

sealed interface ScannedPairing {
    data class Relay(val payload: PairPayload) : ScannedPairing
    data class Lan(val payload: LanPairPayload) : ScannedPairing
    data class Error(val message: String) : ScannedPairing
}

object RemotePairing {
    private val ROOM_RE = Regex("^[A-Za-z0-9_-]{12,64}$")
    private val DEVICE_RE = Regex("^[A-Za-z0-9_-]{16,64}$")

    /**
     * Parse `musemux://pair?v=2&relay=…&room=…&host=…&hfp=…&pt=…&exp=…`.
     * Tolerates surrounding text (pasted from chat) by extracting the URL.
     */
    fun parsePairPayload(rawInput: String, nowSec: Long = System.currentTimeMillis() / 1000): PairPayloadResult {
        val raw = rawInput.trim()
        val start = raw.indexOf("musemux://pair")
        if (start < 0) return PairPayloadResult.Error("不是 musemux://pair 配对串")
        val urlText = raw.substring(start).takeWhile { !it.isWhitespace() }
        val query = urlText.substringAfter('?', "")
        if (query.isEmpty()) return PairPayloadResult.Error("配对串缺少参数")
        val params = HashMap<String, String>()
        for (part in query.split('&')) {
            if (part.isEmpty()) continue
            val eq = part.indexOf('=')
            if (eq <= 0) continue
            val key = part.substring(0, eq)
            val value = try {
                URLDecoder.decode(part.substring(eq + 1), "UTF-8")
            } catch (_: Exception) {
                part.substring(eq + 1)
            }
            params[key] = value
        }
        val version = params["v"] ?: return PairPayloadResult.Error("配对串缺少版本号")
        if (version != "2") return PairPayloadResult.Error("配对串版本不支持：v=$version")
        val relay = params["relay"]?.trim().orEmpty()
        val relayError = validateRelayUrl(relay)
        if (relayError != null) return PairPayloadResult.Error("中继地址不合法：$relayError")
        val room = params["room"]?.trim().orEmpty()
        if (!ROOM_RE.matches(room)) return PairPayloadResult.Error("配对串房间号不合法")
        val host = params["host"]?.trim().orEmpty()
        if (!DEVICE_RE.matches(host)) return PairPayloadResult.Error("配对串主机标识不合法")
        val hfp = params["hfp"]?.trim()?.lowercase().orEmpty()
        if (!Regex("^[0-9a-f]{16}$").matches(hfp)) {
            return PairPayloadResult.Error("配对串主机指纹不合法")
        }
        val pt = params["pt"]?.trim().orEmpty()
        val ptBytes = try {
            RemoteCrypto.b64UrlDecode(pt)
        } catch (_: Exception) {
            return PairPayloadResult.Error("配对令牌不合法")
        }
        if (ptBytes.size != 16) return PairPayloadResult.Error("配对令牌长度不合法")
        val exp = params["exp"]?.toLongOrNull()
            ?: return PairPayloadResult.Error("配对串缺少过期时间")
        if (exp < nowSec - 90) {
            return PairPayloadResult.Error("配对码已过期，请在 Mac 上重新生成二维码")
        }
        return PairPayloadResult.Ok(
            PairPayload(
                relayUrl = normalizeRelayUrl(relay),
                roomId = room,
                hostDeviceId = host,
                hostFingerprint = hfp,
                pairToken = pt,
                expiresAtSec = exp,
            ),
        )
    }

    /**
     * Parse a LAN direct pair URL (`http://<private-ip>:<port>/#pair=…`,
     * also tolerates `?pair=`). Returns null when the text is not a LAN
     * pair URL at all; a non-null Error explains why it was rejected so
     * scanning never fails silently.
     */
    fun parseLanPairPayload(rawInput: String): ScannedPairing? {
        val raw = rawInput.trim()
        val start = raw.indexOf("http://").takeIf { it >= 0 }
            ?: raw.indexOf("https://").takeIf { it >= 0 }
            ?: return null
        val urlText = raw.substring(start).takeWhile { !it.isWhitespace() }
        if (!urlText.contains("pair=")) return null
        val uri = try {
            URI(urlText)
        } catch (_: Exception) {
            return ScannedPairing.Error("局域网配对链接无法解析，请在 Mac 上重新显示二维码")
        }
        val scheme = uri.scheme?.lowercase()
        val host = uri.host
            ?: return ScannedPairing.Error("局域网配对链接缺少主机地址，请重新扫码")
        if (scheme == "http" && !isPrivateHost(host)) {
            return ScannedPairing.Error(
                "已拒绝：配对令牌不能通过公网明文 HTTP 发送（$host 不是局域网地址）。" +
                    "请扫 Mac「局域网直连」页的二维码，或改用公网加密中继配对",
            )
        }
        if (scheme != "http" && scheme != "https") {
            return ScannedPairing.Error("局域网配对链接协议不支持：$scheme")
        }
        val tokenRaw = listOfNotNull(uri.fragment, uri.query)
            .flatMap { it.split('&') }
            .firstOrNull { it.startsWith("pair=") }
            ?.substringAfter('=')
            .orEmpty()
        val token = try {
            URLDecoder.decode(tokenRaw, "UTF-8")
        } catch (_: Exception) {
            tokenRaw
        }.trim()
        if (token.length < 8) {
            return ScannedPairing.Error("局域网配对链接缺少有效令牌，请在 Mac 上重新显示二维码")
        }
        val portPart = if (uri.port > 0) ":${uri.port}" else ""
        return ScannedPairing.Lan(
            LanPairPayload(hostUrl = "$scheme://$host$portPart", token = token),
        )
    }

    /** Unified entry for scanner / paste: relay pair string or LAN URL. */
    fun parseScannedPairing(
        rawInput: String,
        nowSec: Long = System.currentTimeMillis() / 1000,
    ): ScannedPairing {
        parseLanPairPayload(rawInput)?.let { return it }
        return when (val result = parsePairPayload(rawInput, nowSec)) {
            is PairPayloadResult.Ok -> ScannedPairing.Relay(result.payload)
            is PairPayloadResult.Error -> ScannedPairing.Error(
                result.message +
                    "。可扫 Mac「添加设备」的公网加密中继二维码，" +
                    "或「局域网直连」页的二维码（手机与 Mac 同一 Wi-Fi / Tailscale）",
            )
        }
    }

    fun isValidRoomId(room: String): Boolean = ROOM_RE.matches(room.trim())

    /**
     * Relay must be https anywhere; plain http only for loopback/private/
     * CGNAT/.local hosts (self-hosted dev relays), mirroring WebDavSync.
     * Returns an error message or null when acceptable.
     */
    fun validateRelayUrl(raw: String): String? {
        val text = raw.trim()
        if (text.isEmpty()) return "为空"
        val uri = try {
            URI(text)
        } catch (_: Exception) {
            return "无法解析"
        }
        val scheme = uri.scheme?.lowercase() ?: return "缺少协议"
        if (scheme !in setOf("https", "http", "wss", "ws")) return "协议须为 https"
        val host = uri.host ?: return "缺少主机名"
        if (scheme == "http" || scheme == "ws") {
            if (!isPrivateHost(host)) return "公网中继必须使用 https"
        }
        if (uri.userInfo != null) return "不能包含账号信息"
        return null
    }

    /** Canonical https base (no trailing slash) for storage/display. */
    fun normalizeRelayUrl(raw: String): String {
        var text = raw.trim().trimEnd('/')
        text = when {
            text.startsWith("wss://", ignoreCase = true) -> "https://" + text.substring(6)
            text.startsWith("ws://", ignoreCase = true) -> "http://" + text.substring(5)
            else -> text
        }
        return text
    }

    /** https://relay.example.com -> wss://relay.example.com/ws?room=…&role=client&device=… */
    fun webSocketUrl(relayUrl: String, roomId: String, deviceId: String): String {
        val base = normalizeRelayUrl(relayUrl)
        val wsBase = when {
            base.startsWith("https://", ignoreCase = true) -> "wss://" + base.substring(8)
            base.startsWith("http://", ignoreCase = true) -> "ws://" + base.substring(7)
            else -> base
        }
        val path = if (wsBase.endsWith("/ws")) "" else "/ws"
        return "$wsBase$path?room=$roomId&role=client&device=$deviceId"
    }

    fun isPrivateHost(hostRaw: String): Boolean {
        val host = hostRaw.lowercase().trim('[', ']')
        if (host == "localhost" || host.endsWith(".local")) return true
        if (host == "::1") return true
        val parts = host.split('.')
        if (parts.size != 4) return false
        val nums = parts.map { it.toIntOrNull() ?: return false }
        if (nums.any { it !in 0..255 }) return false
        val (a, b) = nums
        return a == 127 || a == 10 ||
            (a == 192 && b == 168) ||
            (a == 172 && b in 16..31) ||
            (a == 100 && b in 64..127) ||
            (a == 169 && b == 254)
    }
}

// ---- dispatch DTOs (relay.* RPC payloads, §7.1) ---------------------------

data class RemoteMember(
    val name: String,
    val kind: String = "",
    val authState: String = "",
    val quotaRemainingPercent: Int? = null,
    val quotaText: String? = null,
)

data class RemoteGroup(
    val id: String,
    val name: String,
    val memberCount: Int = 0,
    val members: List<String> = emptyList(),
)

data class RemoteReply(
    val sender: String = "",
    val status: String = "",
    val content: String = "",
    val error: String? = null,
    val files: List<RemoteReplyFile> = emptyList(),
)

data class RemoteReplyFile(
    val kind: String = "",
    val name: String = "",
    val sizeBytes: Long = 0L,
    val url: String? = null,
    val fileId: String = "",
    val source: String = "",
    val containerKind: String = "",
    val containerId: String = "",
    val messageId: String = "",
    val mimeType: String = "",
    val sha256: String? = null,
    val downloadable: Boolean = false,
    val saveError: String? = null,
    val imageDataUrl: String? = null,
) {
    fun toGroupFile(): RemoteGroupFile = RemoteGroupFile(
        kind = kind, name = name, sizeBytes = sizeBytes, url = url,
        imageDataUrl = imageDataUrl, fileId = fileId, source = source,
        containerKind = containerKind, containerId = containerId,
        messageId = messageId, mimeType = mimeType, sha256 = sha256,
        downloadable = downloadable, saveError = saveError,
    )
}

data class RemoteConfirmationOption(
    val label: String = "",
    val decision: String = "",
    val destructive: Boolean = false,
)

/**
 * Structured confirmation card from the Mac (relay.confirmations):
 * which account, which group/chat/job, what operation (summary) and
 * the card's own options. [cardId] binds kind+container+message+
 * approvalId so a stale card can never decide a newer one.
 */
data class RemoteConfirmation(
    val cardId: String = "",
    val kind: String = "group",
    val dispatchId: String? = null,
    val member: String = "",
    val group: String = "",
    val status: String = "waiting_confirmation",
    val sinceMs: Long = 0L,
    val expiresAtMs: Long = 0L,
    val expired: Boolean = false,
    val summary: String = "",
    val displayHint: String? = null,
    val options: List<RemoteConfirmationOption> = emptyList(),
    /**
     * 1.13.9: false for account-page DOM cards (kind=account). They
     * carry no protocol approvalId, so the phone only displays them
     * (source-labelled, buttons disabled); the decision must happen
     * on the Mac account page. Older Macs omit the field -> true.
     */
    val canDecideRemotely: Boolean = true,
    /** group | direct | memory | account_page ("" from older Macs). */
    val source: String = "",
)

/** Whether this card may be decided from the phone at all. */
fun remoteConfirmationCanDecide(card: RemoteConfirmation): Boolean =
    card.canDecideRemotely && card.kind != "account"

/** Why an account-page card cannot be decided here (shown, not silent). */
fun accountPageApprovalBlockedMessage(member: String, isEn: Boolean): String =
    if (isEn) {
        "Account-page card: display only on the phone, cannot be decided " +
            "here. Open the \"$member\" account page on the Mac to decide; " +
            "nothing is auto-approved."
    } else {
        "账号页确认卡：手机仅显示、不能代批。请回 Mac 打开「$member」" +
            "账号页面处理；不会自动批准。"
    }

/** One already-decided/resolved card (history). Mac records carry
 *  the result, time and source (mac | phone-relay | phone-lan);
 *  phone-local records cover manual ignores. [cardId] keys the
 *  merge: a real Mac result overwrites a manual-ignore entry. */
data class RemoteApprovalHistory(
    val cardId: String = "",
    val member: String = "",
    val group: String = "",
    val kind: String = "group",
    val decisionLabel: String = "",
    val atMs: Long = 0L,
    val result: String = "",
    val summary: String = "",
    val source: String = "",
)

/**
 * Why a card cannot be decided right now, or null when it can.
 * 1.13.1: the old UI merely disabled the buttons (tap = no reaction)
 * and swallowed the decide result, so a blocked/failed approval looked
 * exactly like "点通过不生效". Every blocked path now names itself and
 * the buttons stay tappable so the reason is shown as a toast.
 */
fun approvalBlockedReason(
    transport: String,
    connected: Boolean,
    reconnectAttempt: Int,
    approvalAllowed: Boolean?,
    expired: Boolean,
    isEn: Boolean,
    // 1.13.5 LAN approval: null = not probed yet (Mac still enforces
    // and returns a named error), false = this phone is not a bound
    // device on that Mac, true = LAN E2E session ready.
    lanApprovalReady: Boolean? = null,
): String? = when {
    transport == "lan" && lanApprovalReady == false -> if (isEn) {
        "LAN approval needs a bound device: on the Mac open 手机互联, " +
            "tap 添加设备 and pair once via the relay QR; after that LAN " +
            "direct can approve with end-to-end encryption + device signature. " +
            "Nothing is auto-approved."
    } else {
        "局域网审批需要已绑定设备：请先在 Mac「手机互联」点「添加设备」，用手机扫公网中继配对码完成一次绑定；" +
            "绑定后局域网直连即可审批（详情与决定端到端加密、设备密钥签名）。确认卡不会自动批准"
    }
    !connected -> if (isEn) {
        "Not connected to the Mac yet" +
            (if (reconnectAttempt > 0) " (reconnecting, attempt $reconnectAttempt)" else "") +
            " — the decision was not sent. Wait for reconnect, then tap again."
    } else {
        "尚未连上 Mac" +
            (if (reconnectAttempt > 0) "（自动重连第 $reconnectAttempt 次）" else "") +
            "，决定未发送。等连接恢复后再点一次；确认卡不会自动批准"
    }
    approvalAllowed == false -> if (isEn) {
        "Remote approval is off on the Mac. On the Mac open MuseMux, tap the phone icon (手机互联 · Muse Relay), then enable 允许已绑定手机审批确认卡 → 开启远程审批."
    } else {
        "Mac 未开启手机审批：请在 Mac 打开 MuseMux，点顶部手机图标「手机互联 · Muse Relay」，找到「允许已绑定手机审批确认卡」点「开启远程审批」，再回手机重试"
    }
    expired -> if (isEn) {
        "Remote approval window expired (60 min); handle it on the Mac — timeout never auto-approves."
    } else {
        "远程审批窗口已过期（60 分钟），请回 Mac 处理；超时不会自动批准"
    }
    else -> null
}

/** Human waiting duration for a pending card. */
fun approvalWaitingLabel(sinceMs: Long, nowMs: Long, isEn: Boolean): String {
    if (sinceMs <= 0L) return if (isEn) "Waiting" else "等待审批"
    val mins = ((nowMs - sinceMs).coerceAtLeast(0L)) / 60_000L
    return when {
        mins < 1 -> if (isEn) "Waiting <1 min" else "已等待不到 1 分钟"
        mins < 60 -> if (isEn) "Waiting $mins min" else "已等待 $mins 分钟"
        else -> {
            val h = mins / 60; val m = mins % 60
            if (isEn) "Waiting ${h}h ${m}m" else "已等待 $h 小时 $m 分钟"
        }
    }
}

/** Map Mac RPC error codes to actionable Chinese/English text. */
fun remoteRpcErrorMessage(error: String?): String {
    if (error.isNullOrBlank()) return "Mac 返回了未知错误"
    val code = error.substringBefore(':').trim()
    val detail = error.substringAfter(':', "").trim()
    val base = when (code) {
        "method_not_allowed" -> "该操作不允许远程执行"
        "invalid_params" -> "参数不合法"
        "not_found" -> "目标不存在（确认卡可能已被处理或失效，请下拉刷新）"
        "rate_limited" -> "请求过于频繁，请稍后再试"
        "host_busy" -> "Mac 正忙（该卡可能正在处理），请稍候刷新"
        "internal" -> "Mac 内部错误"
        "account_page_only" ->
            "账号页确认卡不能手机代批，请回 Mac 打开该账号页面处理；不会自动批准"
        "approval_not_allowed" ->
            "Mac 未开启手机审批：Mac 顶部手机图标「手机互联 · Muse Relay」→「允许已绑定手机审批确认卡」→「开启远程审批」"
        "bad_signature" -> "审批签名校验失败（设备身份与 Mac 登记不一致），已拒绝；请在 Mac 核对绑定设备，必要时重新配对"
        "card_expired" -> "确认卡已超过远程审批时限（60 分钟），请回 Mac 处理；超时不会自动批准"
        "clock_skew" -> "手机与 Mac 系统时间偏差超过 90 秒，请校准两边时间后重试"
        "device_revoked" -> "本机绑定已被 Mac 撤销或未登记，请重新配对"
        "replay_detected" -> "审批决定被判定为重放（nonce/帧序号已使用），已拒绝；请下拉刷新后重新点选"
        "lan_session_expired" -> "局域网审批加密会话已过期，正在重新握手，请稍后再点一次"
        else -> code
    }
    return if (detail.isNotEmpty() && !base.contains(detail.take(12))) {
        "$base（$detail）"
    } else {
        base
    }
}

fun remoteConfirmationKindLabel(kind: String, isEn: Boolean): String = when (kind) {
    "direct" -> if (isEn) "Direct chat" else "单聊"
    "memory" -> if (isEn) "Memory backup" else "记忆备份"
    "account" -> if (isEn) "Account page" else "账号页面"
    else -> if (isEn) "Group dispatch" else "群聊派活"
}


// ---- approval sync / history merge (1.13.5) --------------------------------
// Mac is the source of truth for pending cards. On every refresh
// (reconnect, pull-to-refresh, 15s poll, push event) the phone
// reconciles by pending-set difference: cards the Mac no longer
// lists as pending, cards past the remote window, and cards with a
// Mac history record all leave 待审批 and land in 已审批/历史 with
// result/time/source. Manually ignored cards stay out until a real
// Mac result for the same cardId overwrites the ignore entry.

/** History priority when several records share a cardId. */
fun approvalHistoryRank(result: String): Int = when (result) {
    "resumed", "waiting_again", "error", "accepted" -> 4
    "expired" -> 3
    "manual_ignored" -> 2
    else -> 1 // resolved / unknown
}

/**
 * Merge Mac + phone-local history, deduped by cardId (blank cardIds
 * from pre-1.13.5 Mac audits are kept as-is). A real decision beats
 * expired beats manual-ignore; newest wins ties. Sorted newest
 * first, capped.
 */
fun mergeApprovalHistory(
    macHistory: List<RemoteApprovalHistory>,
    localHistory: List<RemoteApprovalHistory>,
    cap: Int = 50,
): List<RemoteApprovalHistory> {
    val byCard = LinkedHashMap<String, RemoteApprovalHistory>()
    val unkeyed = mutableListOf<RemoteApprovalHistory>()
    for (entry in macHistory + localHistory) {
        if (entry.cardId.isBlank()) {
            unkeyed.add(entry)
            continue
        }
        val prior = byCard[entry.cardId]
        if (prior == null ||
            approvalHistoryRank(entry.result) > approvalHistoryRank(prior.result) ||
            (approvalHistoryRank(entry.result) == approvalHistoryRank(prior.result) &&
                entry.atMs > prior.atMs)
        ) {
            byCard[entry.cardId] = entry
        }
    }
    return (byCard.values + unkeyed)
        .sortedByDescending { it.atMs }
        .take(cap)
}

data class ConfirmationReconcileResult(
    /** Cards still shown in 待审批. */
    val visiblePending: List<RemoteConfirmation>,
    /** Merged history (Mac + local + synthesized expiries). */
    val history: List<RemoteApprovalHistory>,
    /** Card ids that left the pending set in this reconcile. */
    val resolvedCardIds: List<String>,
    /** Ignored ids that can be pruned (Mac real result arrived). */
    val prunedIgnoredIds: List<String>,
)

/**
 * Reconcile one Mac confirmations payload against local state.
 * [previousPending] is what the phone showed before this refresh;
 * cards that disappeared without a Mac history record are filed as
 * 已处理 (source Mac) so no ghost pending card is ever just dropped.
 */
fun reconcileConfirmations(
    macPending: List<RemoteConfirmation>,
    macHistory: List<RemoteApprovalHistory>,
    localHistory: List<RemoteApprovalHistory>,
    ignoredIds: Set<String>,
    previousPending: List<RemoteConfirmation>,
    nowMs: Long,
): ConfirmationReconcileResult {
    val macHistoryByCard = macHistory
        .filter { it.cardId.isNotBlank() }
        .associateBy { it.cardId }
    val decidedCardIds = macHistoryByCard
        .filterValues { approvalHistoryRank(it.result) >= 4 }
        .keys
    val visible = mutableListOf<RemoteConfirmation>()
    val synthesized = mutableListOf<RemoteApprovalHistory>()
    for (card in macPending) {
        val expired = card.expired ||
            (card.expiresAtMs > 0 && nowMs > card.expiresAtMs)
        when {
            card.cardId in decidedCardIds -> Unit // Mac already decided
            card.cardId in ignoredIds -> Unit // manually ignored here
            expired -> {
                if (card.cardId !in macHistoryByCard) {
                    synthesized.add(
                        RemoteApprovalHistory(
                            cardId = card.cardId,
                            member = card.member,
                            group = card.group,
                            kind = card.kind,
                            decisionLabel = "已过期",
                            atMs = if (card.expiresAtMs > 0) {
                                card.expiresAtMs
                            } else {
                                nowMs
                            },
                            result = "expired",
                            summary = card.summary,
                            source = "mac",
                        ),
                    )
                }
            }
            else -> visible.add(card)
        }
    }
    val visibleIds = visible.map { it.cardId }.toSet()
    val macPendingIds = macPending.map { it.cardId }.toSet()
    // Ghost cleanup: previously shown, now gone from the Mac pending
    // set, and no history record explains it -> file as 已处理.
    for (card in previousPending) {
        if (card.cardId in visibleIds || card.cardId in macPendingIds) continue
        if (card.cardId in macHistoryByCard || card.cardId in ignoredIds) continue
        if (localHistory.any { it.cardId == card.cardId }) continue
        synthesized.add(
            RemoteApprovalHistory(
                cardId = card.cardId,
                member = card.member,
                group = card.group,
                kind = card.kind,
                decisionLabel = "已处理",
                atMs = nowMs,
                result = "resolved",
                summary = card.summary,
                source = "mac",
            ),
        )
    }
    val resolved = previousPending
        .map { it.cardId }
        .filter { it !in visibleIds }
    return ConfirmationReconcileResult(
        visiblePending = visible,
        history = mergeApprovalHistory(macHistory, localHistory + synthesized),
        resolvedCardIds = resolved,
        prunedIgnoredIds = ignoredIds.filter { it in decidedCardIds },
    )
}

/** Source label for a history entry (Mac / 手机 / 手动忽略). */
fun approvalHistorySourceLabel(source: String, result: String, isEn: Boolean): String =
    when {
        result == "manual_ignored" || source == "manual" ->
            if (isEn) "Ignored on phone" else "手动忽略"
        source == "mac" -> if (isEn) "Mac" else "Mac 端"
        source == "phone-lan" -> if (isEn) "Phone · LAN" else "手机 · 局域网"
        source == "phone-relay" -> if (isEn) "Phone · relay" else "手机 · 中继"
        else -> if (isEn) "Phone" else "手机"
    }

data class RemoteHostInfo(
    val hostName: String = "",
    val appVersion: String = "",
    val protocol: Int = 2,
    val capabilities: List<String> = emptyList(),
    /** Mac-side opt-in for bound-device approval (default off there). */
    val remoteApprovalAllowed: Boolean = false,
)

// ---- remote-host UI DTOs (1.12.0: original Switcher shell, relay data) ----
// The phone renders the Mac's accounts/groups exactly like the local
// shell did, but every field below arrives over the bound-device relay
// (relay.snapshot / getChat / sendChat / getGroup / sendGroup …).
// Nothing here is read from local containers; local mode stays separate.

data class RemoteAccount(
    val id: String,
    val alias: String,
    val authState: String = "",
    val botState: String = "idle",
    val pinned: Boolean = false,
    val warm: Boolean = false,
    val email: String? = null,
    val avatarUrl: String? = null,
    val quotaText: String? = null,
    /** Remaining quota percent (Mac quotaPercent), null when unknown. */
    val quotaRemainingPercent: Int? = null,
)

data class RemoteChatMessage(
    val role: String, // "user" | "assistant"
    val content: String,
    val images: List<String> = emptyList(),
    /** Optimistic local echo not yet confirmed by a Mac read-back. */
    val pending: Boolean = false,
)

data class RemoteChatState(
    val accountId: String,
    val title: String = "Muse",
    val isGenerating: Boolean = false,
    val hasPendingApproval: Boolean = false,
    val messages: List<RemoteChatMessage> = emptyList(),
    val loading: Boolean = false,
    val error: String? = null,
    val updatedAtMs: Long = 0L,
)

data class RemoteThreadItem(
    val title: String,
    val href: String? = null,
    val preview: String = "",
    val active: Boolean = false,
    val unread: Boolean = false,
    val isSideChat: Boolean = false,
)

data class RemoteGroupChat(
    val id: String,
    val name: String,
    val memberNames: List<String> = emptyList(),
    val messageCount: Int = 0,
    val lastPreview: String = "",
    val workflowMode: String = "",
    val memoryIsolated: Boolean = false,
)

data class RemoteGroupFile(
    val kind: String = "",
    val name: String = "",
    val sizeBytes: Long = 0L,
    val url: String? = null,
    /** Small inline image (data: URL, Mac caps it) for direct preview. */
    val imageDataUrl: String? = null,
    // 1.13.11 download reference (Mac -> phone media chunks). The
    // phone never sees a Mac path; it pulls bytes by this reference
    // over the bound-device E2E channel.
    val fileId: String = "",
    /** artifact | attachment */
    val source: String = "",
    /** group | direct */
    val containerKind: String = "",
    val containerId: String = "",
    val messageId: String = "",
    val mimeType: String = "",
    val sha256: String? = null,
    val downloadable: Boolean = false,
    val saveError: String? = null,
) {
    val hasDownloadRef: Boolean
        get() = downloadable && fileId.isNotBlank() &&
            containerId.isNotBlank() && messageId.isNotBlank() &&
            source in setOf("artifact", "attachment")
    /** Stable per-file key for UI download state / cache. */
    val mediaKey: String
        get() = "$containerKind|$containerId|$messageId|$source|$fileId"
}

data class RemoteDirectChat(
    val id: String,
    val title: String,
    val memberName: String = "",
    val messageCount: Int = 0,
    val lastPreview: String = "",
    val memoryIsolated: Boolean = false,
)

/** Strip any directory part / control chars from a media file name
 *  before it touches MediaStore or the filesystem. */
fun sanitizeMediaFileName(raw: String, fallback: String = "musemux-file"): String {
    val base = raw.substringAfterLast('/').substringAfterLast('\\')
        .filter { it.code >= 32 && it != ':' && it != '*' && it != '?' &&
            it != '"' && it != '<' && it != '>' && it != '|' }
        .trim().trim('.')
    return base.take(120).ifBlank { fallback }
}

/** Resume point: whole chunks already on disk (a torn tail chunk is
 *  discarded and re-fetched). */
fun mediaResumeStartChunk(partBytes: Long, chunkBytes: Long, totalChunks: Int): Int {
    if (partBytes <= 0 || chunkBytes <= 0 || totalChunks <= 0) return 0
    return minOf((partBytes / chunkBytes).toInt(), totalChunks)
}

data class RemoteGroupMessage(
    val id: String,
    val role: String,
    val senderName: String = "",
    val content: String = "",
    val status: String = "",
    val createdAtMs: Long = 0L,
    val error: String? = null,
    val files: List<RemoteGroupFile> = emptyList(),
)

data class RemoteGroupDetail(
    val id: String,
    val name: String,
    val memberNames: List<String> = emptyList(),
    /** Mac group workflow: parallel / commander / review / a2a_relay. */
    val workflowMode: String = "parallel",
    val memoryIsolated: Boolean = false,
    /** group | direct (1.13.11: direct chats reuse this detail). */
    val containerKind: String = "group",
    val messages: List<RemoteGroupMessage> = emptyList(),
    val loading: Boolean = false,
    val error: String? = null,
    val updatedAtMs: Long = 0L,
) {
    val isBusy: Boolean
        get() = messages.any {
            it.role == "assistant" &&
                it.status in setOf("running", "waiting_approval", "queued", "sending")
        }
}

/**
 * Leading "@成员名 " in a group message targets that member only.
 * Longest member name wins so "@成员甲号" never matches member "成员甲".
 * Returns null for whole-group sends.
 */
fun remoteGroupTarget(text: String, memberNames: List<String>): String? {
    val trimmed = text.trim()
    return memberNames
        .filter { it.isNotBlank() }
        .sortedByDescending { it.length }
        .firstOrNull { name ->
            trimmed.startsWith("@$name ") || trimmed.startsWith("@$name\n") ||
                trimmed.startsWith("@$name\t") || trimmed == "@$name"
        }
}

// ---- group workflow （协作模式， Mac parity) ------------------------------------

/** Same four modes, same order and labels as the Mac group workflow bar. */
val GROUP_WORKFLOW_MODES: List<Pair<String, String>> = listOf(
    "parallel" to "并行",
    "commander" to "指挥官",
    "review" to "评审流",
    "a2a_relay" to "A2A接力",
)

fun groupWorkflowLabel(mode: String, isEn: Boolean): String = when (mode) {
    "commander" -> if (isEn) "Commander" else "指挥官"
    "review" -> if (isEn) "Review" else "评审流"
    "a2a_relay" -> if (isEn) "A2A Relay" else "A2A接力"
    else -> if (isEn) "Parallel" else "并行"
}

fun groupWorkflowDesc(mode: String, isEn: Boolean): String = when (mode) {
    "commander" -> if (isEn) {
        "1st dispatches tasks → specialists run in parallel → 1st synthesizes"
    } else {
        "第1位指挥官拆解派活 → 专家并行执行 → 指挥官汇总拍板"
    }
    "review" -> if (isEn) {
        "1st drafts → middle review → last synthesizes"
    } else {
        "第1位出初稿 → 中间成员交叉评审 → 末位综合定稿"
    }
    "a2a_relay" -> if (isEn) {
        "Members can @mention each other to relay"
    } else {
        "成员可在回复中 @其他成员 自动接力"
    }
    else -> if (isEn) {
        "All target members reply in parallel"
    } else {
        "所有目标成员并行响应"
    }
}

fun normalizeGroupWorkflow(mode: String?): String =
    GROUP_WORKFLOW_MODES.firstOrNull { it.first == mode }?.first ?: "parallel"

// ---- @ mention picker helpers -------------------------------------------------

/** An in-progress "@query" immediately before the cursor. */
data class MentionQuery(
    /** Index of the '@' (or fullwidth '＠') in the text. */
    val atIndex: Int,
    val query: String,
)

/**
 * Detect the @mention being typed at [cursor]. Works for the ASCII '@'
 * and the fullwidth '＠' Chinese IMEs often insert, and while an IME
 * composition is still open (the '@' is already in the text). Returns
 * null once a space/newline closes the mention or the '@' is part of
 * an email-like token.
 */
fun activeMentionQuery(text: String, cursor: Int): MentionQuery? {
    val end = cursor.coerceIn(0, text.length)
    var i = end - 1
    while (i >= 0) {
        val c = text[i]
        if (c == '@' || c == '＠') {
            if (i > 0 && text[i - 1].isLetterOrDigit() && text[i - 1].code < 128) {
                return null
            }
            val query = text.substring(i + 1, end)
            if (query.length > 24) return null
            return MentionQuery(atIndex = i, query = query)
        }
        if (c.isWhitespace()) return null
        i -= 1
    }
    return null
}

/** Replace the in-progress "@query" with "@name " ; returns text to cursor. */
fun applyMention(
    text: String,
    cursor: Int,
    mention: MentionQuery,
    name: String,
): Pair<String, Int> {
    val end = cursor.coerceIn(mention.atIndex, text.length)
    val inserted = "@$name "
    val next = text.substring(0, mention.atIndex) + inserted + text.substring(end)
    return next to (mention.atIndex + inserted.length)
}

/** Insert "@name " at the cursor (chip row, no in-progress query). */
fun insertMentionAt(text: String, cursor: Int, name: String): Pair<String, Int> {
    val at = cursor.coerceIn(0, text.length)
    val prefix = if (at > 0 && !text[at - 1].isWhitespace()) " " else ""
    val inserted = "$prefix@$name "
    val next = text.substring(0, at) + inserted + text.substring(at)
    return next to (at + inserted.length)
}

data class GroupTargets(
    val mentionAll: Boolean,
    val memberNames: List<String>,
)

/**
 * Resolve explicit dispatch targets from message text, mirroring the
 * Mac parseAtMentions: @全体成员/@全体/@所有人/@all targets everyone;
 * otherwise every @成员名 anywhere in the text (longest name wins).
 * Empty memberNames + mentionAll=false means whole group (default).
 */
fun remoteGroupTargets(text: String, memberNames: List<String>): GroupTargets {
    val sorted = memberNames.filter { it.isNotBlank() }
        .sortedByDescending { it.length }
    val found = mutableListOf<String>()
    var mentionAll = false
    var i = 0
    while (i < text.length) {
        val c = text[i]
        if (c != '@' && c != '＠') {
            i += 1
            continue
        }
        if (i > 0 && text[i - 1].isLetterOrDigit() && text[i - 1].code < 128) {
            i += 1
            continue
        }
        val after = text.substring(i + 1)
        val lowerAfter = after.lowercase()
        if (after.startsWith("全体成员") || after.startsWith("全体") ||
            after.startsWith("所有人") ||
            (lowerAfter.startsWith("all") &&
                (after.length == 3 || !after[3].isLetterOrDigit()))
        ) {
            mentionAll = true
            i += 1
            continue
        }
        val hit = sorted.firstOrNull { lowerAfter.startsWith(it.lowercase()) }
        if (hit != null) {
            if (hit !in found) found.add(hit)
            i += 1 + hit.length
        } else {
            i += 1
        }
    }
    return GroupTargets(mentionAll = mentionAll, memberNames = found)
}

/**
 * Batch A group creation: members are picked explicitly on the phone.
 * Trims, drops blanks and dedupes; the caller must reject an empty
 * result (至少 1 位） instead of letting the Mac default to everyone.
 */
fun normalizePickedGroupMembers(members: List<String>): List<String> =
    members.map { it.trim() }.filter { it.isNotEmpty() }.distinct()

// ---------------------------------------------------------------------------
// Remote attachments (phone -> Mac), channel-aware limits (1.13.10).
// LAN direct: no per-file/total size cap, max 10 files. Public
// relay: max 10 files, 50MB each, 100MB total. Limits mirror the
// Mac RemoteAttachmentCore exactly; the Mac re-validates everything
// against the channel the frame actually arrived on (never a client
// declaration), so these checks exist for fast, clear rejection
// before upload. Unknown transport defaults to relay (stricter).
// ---------------------------------------------------------------------------

enum class RemoteAttachmentChannel {
    LAN, RELAY;

    companion object {
        fun fromTransport(transport: String?): RemoteAttachmentChannel =
            if (transport == "lan") LAN else RELAY
    }
}

object RemoteAttachmentLimits {
    const val MAX_COUNT = 10
    const val RELAY_MAX_SINGLE_BYTES = 50L * 1024 * 1024
    const val RELAY_MAX_TOTAL_BYTES = 100L * 1024 * 1024
    const val CHUNK_BYTES = 192 * 1024
    /** Above this total the UI hints at transfer time/data use
     *  (non-blocking, both channels). */
    const val LARGE_FILE_HINT_BYTES = 25L * 1024 * 1024
    /** Images larger than this (or wider than 2048px) are compressed
     *  when the 大图压缩 toggle is on. */
    const val COMPRESS_THRESHOLD_BYTES = 1536L * 1024
    const val COMPRESS_MAX_DIMENSION = 2048

    /** Null = unlimited (LAN). */
    fun maxSingleBytes(channel: RemoteAttachmentChannel): Long? =
        if (channel == RemoteAttachmentChannel.LAN) null
        else RELAY_MAX_SINGLE_BYTES

    /** Null = unlimited (LAN). */
    fun maxTotalBytes(channel: RemoteAttachmentChannel): Long? =
        if (channel == RemoteAttachmentChannel.LAN) null
        else RELAY_MAX_TOTAL_BYTES
}

/** Extension -> canonical MIME allowlist (mirror of Mac). */
val REMOTE_ATTACHMENT_TYPES: Map<String, String> = mapOf(
    "png" to "image/png", "jpg" to "image/jpeg", "jpeg" to "image/jpeg",
    "webp" to "image/webp", "gif" to "image/gif",
    "pdf" to "application/pdf", "txt" to "text/plain",
    "md" to "text/markdown", "json" to "application/json",
    "csv" to "text/csv", "zip" to "application/zip",
    "mp4" to "video/mp4", "mov" to "video/quicktime",
    "webm" to "video/webm", "m4v" to "video/x-m4v",
    "mp3" to "audio/mpeg", "wav" to "audio/wav", "m4a" to "audio/mp4",
    "doc" to "application/msword",
    "docx" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
    "xls" to "application/vnd.ms-excel",
    "xlsx" to "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
    "ppt" to "application/vnd.ms-powerpoint",
    "pptx" to "application/vnd.openxmlformats-officedocument.presentationml.presentation",
)

fun remoteAttachmentExtension(name: String): String =
    name.substringAfterLast('.', "").lowercase()

fun remoteAttachmentMime(name: String): String? =
    REMOTE_ATTACHMENT_TYPES[remoteAttachmentExtension(name)]

fun remoteAttachmentKind(mimeType: String): String = when {
    mimeType.startsWith("image/") -> "image"
    mimeType.startsWith("video/") -> "video"
    else -> "file"
}

/** User-facing rejection reason, or null when the file may be added. */
fun remoteAttachmentRejection(
    name: String,
    sizeBytes: Long,
    existingCount: Int,
    existingTotalBytes: Long,
    isEn: Boolean = false,
    channel: RemoteAttachmentChannel = RemoteAttachmentChannel.RELAY,
): String? {
    if (existingCount >= RemoteAttachmentLimits.MAX_COUNT) {
        return if (isEn) "Max ${RemoteAttachmentLimits.MAX_COUNT} attachments per message"
        else "单条消息最多附带 ${RemoteAttachmentLimits.MAX_COUNT} 个附件"
    }
    if (remoteAttachmentMime(name) == null) {
        return if (isEn) {
            "Unsupported type (.${remoteAttachmentExtension(name)}): images, PDF, " +
                "text, Office docs, zip and common audio/video only"
        } else {
            "不支持的附件类型（.${remoteAttachmentExtension(name)}）：仅支持图片、PDF、" +
                "文本、Office 文档、zip、常见音视频；可执行文件/脚本/安装包一律拒绝"
        }
    }
    if (sizeBytes <= 0) {
        return if (isEn) "File is empty: $name" else "所选文件为空：$name"
    }
    val maxSingle = RemoteAttachmentLimits.maxSingleBytes(channel)
    if (maxSingle != null && sizeBytes > maxSingle) {
        return if (isEn) {
            "Over the relay 50MB per-file limit: $name " +
                "(compress large photos, or switch to LAN direct — no size limit)"
        } else {
            "附件超过中继单文件 50MB 上限：$name" +
                "（大图可开启「大图压缩」，或切到局域网直连发送，局域网不限制大小）"
        }
    }
    val maxTotal = RemoteAttachmentLimits.maxTotalBytes(channel)
    if (maxTotal != null &&
        (existingTotalBytes < 0 || sizeBytes > maxTotal - existingTotalBytes)
    ) {
        return if (isEn) {
            "Attachments exceed the relay 100MB total limit " +
                "(switch to LAN direct for large files — no size limit)"
        } else {
            "附件总大小超过中继 100MB 上限，请减少数量、压缩大图，" +
                "或切到局域网直连发送（局域网不限制大小）"
        }
    }
    return null
}

/** Whole-set rejection at send/upload time (channel may have
 *  switched since the files were picked). Null = may send. */
fun remoteAttachmentSetRejection(
    sizes: List<Long>,
    channel: RemoteAttachmentChannel,
    isEn: Boolean = false,
): String? {
    if (sizes.size > RemoteAttachmentLimits.MAX_COUNT) {
        return if (isEn) "Max ${RemoteAttachmentLimits.MAX_COUNT} attachments per message"
        else "单条消息最多附带 ${RemoteAttachmentLimits.MAX_COUNT} 个附件"
    }
    val maxSingle = RemoteAttachmentLimits.maxSingleBytes(channel)
    if (maxSingle != null && sizes.any { it > maxSingle }) {
        return if (isEn) {
            "An attachment exceeds the relay 50MB per-file limit " +
                "(switch to LAN direct — no size limit)"
        } else {
            "附件超过中继单文件 50MB 上限（请切到局域网直连发送，局域网不限制大小）"
        }
    }
    val maxTotal = RemoteAttachmentLimits.maxTotalBytes(channel)
    if (maxTotal != null) {
        var total = 0L
        for (size in sizes) {
            if (size < 0 || size > maxTotal - total) {
                return if (isEn) {
                    "Attachments exceed the relay 100MB total limit " +
                        "(switch to LAN direct — no size limit)"
                } else {
                    "附件总大小超过中继 100MB 上限（请切到局域网直连发送，局域网不限制大小）"
                }
            }
            total += size
        }
    }
    return null
}

/** Non-blocking large-file hint (transfer time / data use), or
 *  null for ordinary sizes. Shown on both channels; LAN wording
 *  makes clear size itself is not limited there. */
fun remoteLargeFileHint(
    totalBytes: Long,
    channel: RemoteAttachmentChannel,
    isEn: Boolean = false,
): String? {
    if (totalBytes <= RemoteAttachmentLimits.LARGE_FILE_HINT_BYTES) return null
    val mb = "%.0fMB".format(totalBytes / 1024.0 / 1024.0)
    return when {
        channel == RemoteAttachmentChannel.LAN && isEn ->
            "Large attachments ($mb): LAN direct has no size limit, " +
                "but transfer may take a while"
        channel == RemoteAttachmentChannel.LAN ->
            "附件较大（$mb）：局域网直连不限制大小，但传输可能耗时，请保持同一网络"
        isEn ->
            "Large attachments ($mb) over the relay may take a while " +
                "and use data; LAN direct has no size limit"
        else ->
            "附件较大（$mb）：经中继传输可能耗时并消耗流量；切到局域网直连不限制大小"
    }
}

fun remoteAttachmentChunkCount(sizeBytes: Long): Int =
    if (sizeBytes <= 0) 0
    else ((sizeBytes + RemoteAttachmentLimits.CHUNK_BYTES - 1) /
        RemoteAttachmentLimits.CHUNK_BYTES).toInt()

/** Whether an image should be compressed under the toggle. GIFs keep
 *  their animation; already-small images pass through untouched. */
fun remoteImageNeedsCompression(
    name: String,
    sizeBytes: Long,
    width: Int,
    height: Int,
    compressEnabled: Boolean,
): Boolean {
    if (!compressEnabled) return false
    if (remoteAttachmentExtension(name) == "gif") return false
    if (remoteAttachmentMime(name)?.startsWith("image/") != true) return false
    return sizeBytes > RemoteAttachmentLimits.COMPRESS_THRESHOLD_BYTES ||
        maxOf(width, height) > RemoteAttachmentLimits.COMPRESS_MAX_DIMENSION
}

/**
 * One prepared attachment draft: bytes already copied (and possibly
 * compressed) into app-private cache, ready for chunked upload.
 * [uploadId] and the composer's clientRequestId stay stable across
 * retries so the Mac can dedupe chunks and the final send.
 */
data class RemoteAttachmentDraft(
    val uploadId: String,
    val name: String,
    val mimeType: String,
    val kind: String,
    val sizeBytes: Long,
    val sha256: String,
    val localPath: String,
    val originalSizeBytes: Long = sizeBytes,
    val compressed: Boolean = false,
)

/** Upload progress for the composer tray. */
data class RemoteAttachmentProgress(
    val fileIndex: Int,
    val fileCount: Int,
    val fileName: String,
    val sentBytes: Long,
    val totalBytes: Long,
) {
    val fraction: Float
        get() = if (totalBytes <= 0) 0f
        else (sentBytes.toFloat() / totalBytes).coerceIn(0f, 1f)
}
