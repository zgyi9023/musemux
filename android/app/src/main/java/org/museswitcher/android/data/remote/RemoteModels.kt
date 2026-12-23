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
)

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
)

fun remoteConfirmationKindLabel(kind: String, isEn: Boolean): String = when (kind) {
    "direct" -> if (isEn) "Direct chat" else "单聊"
    "memory" -> if (isEn) "Memory backup" else "记忆备份"
    else -> if (isEn) "Group dispatch" else "群聊派活"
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
)

data class RemoteGroupFile(
    val kind: String = "",
    val name: String = "",
    val sizeBytes: Long = 0L,
    val url: String? = null,
    /** Small inline image (data: URL, Mac caps it) for direct preview. */
    val imageDataUrl: String? = null,
)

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
 * Longest member name wins so "@小一号" never matches member "小一".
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
