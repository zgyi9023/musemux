package org.museswitcher.android.data

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNames

val MuseJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    prettyPrint = false
    coerceInputValues = true
}

@Serializable
data class QuotaInfo(
    val usedPercent: Int? = null,
    val remainingPercent: Int? = null,
    val resetText: String? = null,
    val planName: String? = null,
    val extraRemainingPercent: Int? = null,
    val updatedAtMs: Long = 0L,
)

@Serializable
data class AccountRecord(
    val id: String,
    val alias: String,
    val email: String? = null,
    val note: String = "",
    val tags: List<String> = emptyList(),
    val pinned: Boolean = false,
    val timezone: String? = null,
    val proxyUrl: String? = null,
    val avatarColor: String = "#0064E0",
    val createdAtMs: Long = System.currentTimeMillis(),
    val authState: String = "unknown", // "authenticated" | "ok" | "logged_out" | "unknown"
    val botState: String = "idle", // "idle" | "working" | "needs_auth"
    val quota: QuotaInfo? = null,
    val cookieExpiryMs: Long? = null,
    /** Group dispatch via protocol sidecar for this account (default on, Mac parity). */
    val protocolEnabled: Boolean = true,
    /** Memory backup (device-local scheduling state, not synced). */
    val memoryBackupEnabled: Boolean = true,
    val lastMemoryBackupAtMs: Long = 0L,
    /** "" | "running" | "ok" | "waiting_approval" | "needs_auth" | "error:<msg>" */
    val lastMemoryBackupStatus: String = "",
) {
    /** Stable, filesystem-safe AndroidX WebView ProfileStore key */
    fun profileName(): String {
        val clean = id.replace(Regex("[^a-zA-Z0-9_-]"), "_")
        return "muse_acc_$clean"
    }
}

@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class QuickPromptRecord(
    val id: String,
    val label: String,
    @JsonNames("text") val content: String = "",
)

val DEFAULT_QUICK_PROMPTS = listOf(
    QuickPromptRecord(
        id = "qp-summary",
        label = "总结要点 / Summarize",
        content = "请把以上内容提炼成 3-5 条核心结论和下一步行动项。",
    ),
    QuickPromptRecord(
        id = "qp-polish",
        label = "润色表达 / Polish",
        content = "请帮我把下面这段文字改写得更清晰、自然、简洁：",
    ),
    QuickPromptRecord(
        id = "qp-translate",
        label = "中英互译 / Translate",
        content = "请将以下内容自然地道地翻译成英文（若为英文则译为简体中文）：",
    ),
    QuickPromptRecord(
        id = "qp-review",
        label = "代码审查 / Code Review",
        content = "请以资深工程师视角审查以下方案或代码，只列出高优先级风险和最小改动建议：",
    ),
)

@Serializable
data class CookieSpec(
    val name: String,
    val value: String,
    val domain: String = ".muse.ai",
    val path: String = "/",
    val secure: Boolean = true,
    val httpOnly: Boolean = false,
    val sameSite: String? = null,
    val expirationDate: Double? = null,
    val hostOnly: Boolean? = null,
    val session: Boolean? = null,
)

@Serializable
data class BackupSummary(
    val accountCount: Int = 0,
    val cookieAccountCount: Int = 0,
    val groupCount: Int = 0,
    val skillCount: Int = 0,
    val pluginCount: Int = 0,
)

@Serializable
data class BackupEnvelope(
    val format: String = BackupCrypto.BACKUP_FORMAT,
    val version: Int = 1,
    val kdf: String = "pbkdf2-sha256",
    val iterations: Int = BackupCrypto.PBKDF2_ITERATIONS,
    val cipher: String = "AES-256-GCM",
    val salt: String,
    val iv: String,
    val tag: String,
    val ciphertext: String,
    val exportedAtMs: Long = System.currentTimeMillis(),
    val summary: BackupSummary = BackupSummary(),
)

/**
 * Mirrors desktop BackupPayload (camelCase). Desktop-only collections
 * (groupChats / externalAgents / skills / plugins) are preserved as raw JSON
 * elements when present or ignored safely on Android.
 */
@Serializable
data class BackupPayload(
    val version: Int = 1,
    val exportedAtMs: Long = System.currentTimeMillis(),
    val accounts: List<BackupAccountDto> = emptyList(),
    val accountCookies: Map<String, List<CookieSpec>> = emptyMap(),
    val quickPrompts: List<QuickPromptRecord> = emptyList(),
    val groupChats: List<JsonElement> = emptyList(),
    val externalAgents: List<JsonElement> = emptyList(),
    // P1 direct chats (additive; older readers ignore unknown keys).
    val directChats: List<JsonElement> = emptyList(),
    val museCodeProviders: List<JsonElement> = emptyList(),
    val skills: List<JsonElement> = emptyList(),
    val plugins: List<JsonElement> = emptyList(),
    val siteAdapterOverrides: List<JsonElement> = emptyList(),
)

@Serializable
data class BackupAccountDto(
    val id: String,
    val alias: String,
    val email: String? = null,
    val note: String = "",
    val tags: List<String> = emptyList(),
    val pinned: Boolean = false,
    val timezone: String? = null,
    val proxyUrl: String? = null,
    val createdAtMs: Long = System.currentTimeMillis(),
    val authState: String = "unknown",
)

/**
 * External member config (Mac ExternalAgentRecord, field-identical).
 * Device-local: config/API key never enter incremental sync; a direct
 * chat whose member is not configured here dangles explicitly in the UI.
 * CLI members cannot run on Android (shown unavailable, never faked).
 */
@Serializable
data class ExternalAgentRecord(
    val id: String,
    val kind: String = "openai_api", // "openai_api" | "local_cli"
    val name: String = "",
    val baseUrl: String = "",
    val apiKey: String = "",
    val model: String = "",
    /** P1 CLI model presets for the selector. */
    val modelPresets: List<String> = emptyList(),
    val command: String = "",
    val args: List<String> = emptyList(),
    val workdir: String? = null,
    val createdAtMs: Long = 0L,
)

@Serializable
data class WebDavConfig(
    val url: String = "",
    val username: String = "",
    val password: String = "",
    val filename: String = "muse-switcher-sync.musebackup",
)

@Serializable
data class AppSettings(
    val autoApproveEnabled: Boolean = false,
    val autoApprovePreferAlways: Boolean = true,
    val autoApproveAllTools: Boolean = false,
    val maxWarmWebViews: Int = 4,
    val desktopUserAgent: Boolean = false,
    val darkMode: String = "system", // "system" | "light" | "dark"
    val language: String = "system", // "system" | "zh-CN" | "en-US"
    val notificationsEnabled: Boolean = true,
    /** Approval alerts have their own switch + channel (batch A 7+8),
     *  independent of task-completion notifications above. */
    val approvalNotificationsEnabled: Boolean = true,
    // 1.13.2: update checks default ON for fresh installs (at most
    // once a day, cached). Stored choices are never overridden.
    val autoCheckUpdates: Boolean = true,
    val quickPrompts: List<QuickPromptRecord> = DEFAULT_QUICK_PROMPTS,
    val webDav: WebDavConfig = WebDavConfig(),
    /** Group dispatch prefers the protocol sidecar, DOM as fallback (Mac parity). */
    val protocolGroupEnabled: Boolean = true,
    /** Milestone C: also sync artifact file bodies (by sha256, capped). */
    val artifactSyncEnabled: Boolean = false,
    /**
     * Milestone D: periodic incremental auto-sync. Default OFF, manual
     * opt-in per device; never synced itself. Passphrase is memory-only,
     * so after a restart one manual sync re-arms auto-sync.
     */
    val autoSyncEnabled: Boolean = false,
    /** Memory backup schedule: "off" | "6h" | "daily" | "weekly" (device-local). */
    val memoryBackupInterval: String = "daily",
    /** Memory backups kept per account; older ones pruned (sync tombstone). */
    val memoryBackupKeep: Int = 10,
    /** P1: per-file artifact sync cap in bytes. Default 25MB. */
    val artifactSyncMaxFileBytes: Long = 25L * 1024 * 1024,
    /** P1: total artifact sync cap in bytes. Default 200MB. */
    val artifactSyncMaxTotalBytes: Long = 200L * 1024 * 1024,
    /** P1: dispatch avoids accounts at/above this weekly used %. Default 90. */
    val quotaAvoidThresholdPercent: Int = 90,
    /** P1 archive retention: keep messages newer than N days. Default 90. */
    val groupArchiveKeepDays: Int = 90,
    /** P1 archive retention: always keep newest N per group. Default 500. */
    val groupArchiveKeepMessagesPerGroup: Int = 500,
)

@Serializable
data class DesktopBackupCollections(
    val groupChats: List<JsonElement> = emptyList(),
    val externalAgents: List<JsonElement> = emptyList(),
    val museCodeProviders: List<JsonElement> = emptyList(),
    val skills: List<JsonElement> = emptyList(),
    val plugins: List<JsonElement> = emptyList(),
    val siteAdapterOverrides: List<JsonElement> = emptyList(),
)

@Serializable
data class PersistedAppState(
    val activeAccountId: String? = null,
    val accounts: List<AccountRecord> = emptyList(),
    val settings: AppSettings = AppSettings(),
    val desktopCollections: DesktopBackupCollections = DesktopBackupCollections(),
    // Milestone B (additive; old configs decode with defaults):
    /** Typed group chats; source of truth once non-empty. */
    val groupChats: List<GroupChatRecord> = emptyList(),
    val activeGroupId: String? = null,
    /** Per-account protocol circuit state, keyed by account id (device-local). */
    val protocolCircuits: Map<String, ProtocolCircuitState> = emptyMap(),
    /** Milestone C incremental-sync bookkeeping (device-local, never synced). */
    val syncState: SyncState = SyncState(),
    /** Memory backups: encrypted snapshots only, never plaintext. Synced
     *  as kind="memoryBackup" records; old configs decode with defaults. */
    val memoryBackups: List<MemoryBackupRecord> = emptyList(),
    /** Backup/restore turns suspended on a confirmation card. */
    val memoryBackupPendingJobs: List<MemoryBackupPendingJob> = emptyList(),
    /** Last restore outcome line for the UI (device-local, no content). */
    val memoryRestoreLastResult: String = "",
    // P1 (additive; old configs decode with defaults):
    /** Direct (1:1) chats; synced as directChat/directMessage records. */
    val directChats: List<DirectChatRecord> = emptyList(),
    val activeDirectChatId: String? = null,
    /** External API/CLI member config, device-local, never synced. */
    val externalAgents: List<ExternalAgentRecord> = emptyList(),
    // Remote control (bound-device mode, additive; old configs decode
    // with defaults). Device-local only, never synced: the relay token
    // is Keystore-wrapped ciphertext, identity private key never leaves
    // Android Keystore, and the room symmetric key is never held here.
    val remotePairing: RemotePairingRecord? = null,
    /** LAN direct pairing (Mac 局域网直连 QR), kept separate so scanning
     *  a LAN code never overwrites the bound relay pairing. Token is
     *  Keystore-wrapped like the relay token. Device-local, never synced. */
    val remoteLanPairing: RemoteLanPairingRecord? = null,
    /** Last used remote transport: "relay" (default) or "lan". */
    val remoteTransport: String = "relay",
    /** Dispatches queued while the Mac is offline; flushed on reconnect
     *  with their original clientRequestId (idempotent on the Mac). */
    val remoteQueue: List<RemoteQueuedDispatch> = emptyList(),
    /** Local dispatch history (newest first, capped) for status/replies. */
    val remoteDispatches: List<RemoteDispatchRecord> = emptyList(),
    /** Keep the remote session alive in background via foreground service. */
    val remoteKeepAlive: Boolean = false,
    /** Confirmation card ids already surfaced (notification dedupe). */
    val notifiedConfirmationIds: List<String> = emptyList(),
    /** 1.13.5: cards the user manually ignored on this phone. They
     *  stay out of 待审批 across refresh/reconnect until the Mac
     *  syncs a real result for the same cardId, which overwrites
     *  the manual-ignore history entry. Device-local, never synced,
     *  and ignoring never sends a decision to the Mac. */
    val ignoredConfirmationIds: List<String> = emptyList(),
    /** 1.13.5: phone-local approval history (manual ignores and
     *  cards that vanished from the Mac pending set without a Mac
     *  history record). Merged with Mac history by cardId. */
    val localApprovalHistory: List<LocalApprovalHistoryRecord> = emptyList(),
    /** Keep-alive guide: user chose 不再提醒 (reopenable from settings). */
    val keepAliveGuideDismissed: Boolean = false,
    /** Keep-alive guide snoozed until this time after 跳过. */
    val keepAliveGuideSnoozedUntilMs: Long = 0L,
    /** 1.13.7 login-state synced from the Mac (LAN E2E only).
     *  Cookies are Keystore-wrapped ciphertext; device-local, never
     *  synced via WebDAV/backup. */
    val syncedLogins: List<SyncedLoginRecord> = emptyList(),
    /** 1.13.7 phone-local login-sync audit (time/account/source). */
    val loginSyncAudit: List<LoginSyncAuditRecord> = emptyList(),
)

/** One account whose login state was synced from the Mac. */
@Serializable
data class SyncedLoginRecord(
    /** Local account id on this phone. */
    val accountId: String,
    /** Account id on the Mac (logout commands address this). */
    val macAccountId: String,
    val alias: String,
    val syncedAtMs: Long = 0L,
    val cookieCount: Int = 0,
    /** Keystore-wrapped cookie JSON (AES-256-GCM ct||tag, base64). */
    val wrappedCookies: String = "",
    val wrapIv: String = "",
    val hostName: String = "",
)

@Serializable
data class LoginSyncAuditRecord(
    val atMs: Long = 0L,
    /** received | cleared_local | logout_by_mac */
    val action: String = "",
    val alias: String = "",
    val source: String = "",
)

/**
 * Bound-device pairing with one Mac host (docs/remote-relay.md §5).
 * [wrappedToken] is AES-256-GCM ciphertext (standard base64, ct||tag)
 * under a non-exportable Android Keystore wrap key; [wrapIv] its IV.
 * hostIdPub is the pinned host identity public key (SPKI DER, base64url).
 */
@Serializable
data class RemotePairingRecord(
    val relayUrl: String,
    val roomId: String,
    val hostDeviceId: String,
    val hostIdPub: String,
    val hostName: String = "",
    val wrappedToken: String,
    val wrapIv: String,
    val pairedAtMs: Long = 0L,
    val lastConnectedAtMs: Long = 0L,
)

@Serializable
data class RemoteLanPairingRecord(
    /** e.g. http://192.168.1.10:17420 (private/.local host only). */
    val hostUrl: String,
    val hostName: String = "",
    val wrappedToken: String,
    val wrapIv: String,
    val pairedAtMs: Long = 0L,
    val lastConnectedAtMs: Long = 0L,
)

@Serializable
data class LocalApprovalHistoryRecord(
    val cardId: String = "",
    val member: String = "",
    val group: String = "",
    val kind: String = "group",
    val decisionLabel: String = "",
    val atMs: Long = 0L,
    /** manual_ignored | resolved | expired */
    val result: String = "",
    val summary: String = "",
    /** mac | phone-relay | phone-lan | manual */
    val source: String = "manual",
)

@Serializable
data class RemoteQueuedDispatch(
    val clientRequestId: String,
    val text: String,
    val group: String? = null,
    val member: String? = null,
    val queuedAtMs: Long = 0L,
)

@Serializable
data class RemoteDispatchReplyRecord(
    val sender: String = "",
    val status: String = "",
    val content: String = "",
    val error: String? = null,
    val fileNames: List<String> = emptyList(),
)

@Serializable
data class RemoteDispatchRecord(
    val dispatchId: String,
    val clientRequestId: String = "",
    val text: String = "",
    val group: String = "",
    val member: String = "",
    /** running | waiting_confirmation | done | error | queued */
    val status: String = "running",
    val nudges: Int = 0,
    val createdAtMs: Long = 0L,
    val updatedAtMs: Long = 0L,
    val replies: List<RemoteDispatchReplyRecord> = emptyList(),
)

data class ReleaseUpdateInfo(
    val tagName: String,
    val version: String,
    val releaseNotesZh: String,
    val releaseNotesEn: String,
    val htmlUrl: String,
    val apkDownloadUrl: String?,
    val apkSha256: String?,
    val apkSha256Url: String?,
    val apkSizeBytes: Long = 0L,
    val hasUpdate: Boolean,
    val checkedAtMs: Long = 0L,
    /** 1.13.12: true when resolved via the releases/latest redirect
     *  fallback (GitHub API rate-limited / unreachable). Asset URLs
     *  are then built from the fixed release naming convention and
     *  the .sha256 file is fetched at download time (mandatory). */
    val viaFallback: Boolean = false,
) {
    fun notesFor(isEn: Boolean): String =
        if (isEn) releaseNotesEn.ifBlank { releaseNotesZh } else releaseNotesZh.ifBlank { releaseNotesEn }

    /** Accurate status line: never a downgrade prompt when the
     *  installed build is ahead of the public release. */
    fun statusMessage(currentVersion: String, isEn: Boolean): String {
        val base = when {
        hasUpdate -> if (isEn) "New version $tagName available"
            else "发现新版本 $tagName"
        WebDavSync.compareSemver(version, currentVersion) < 0 ->
            if (isEn) "Current v$currentVersion is ahead of the public latest $tagName — up to date, no downgrade"
            else "当前 v$currentVersion 高于公开最新 $tagName，已是最新，不会降级"
        else -> if (isEn) "Up to date ($tagName)"
            else "当前已是最新版本（$tagName）"
        }
        return if (viaFallback) {
            base + if (isEn) " (confirmed via fallback channel)" else "（经备用通道确认）"
        } else base
    }
}

@Serializable
internal data class GitHubReleaseDto(
    @SerialName("tag_name") val tagName: String = "",
    val body: String = "",
    @SerialName("html_url") val htmlUrl: String = "",
    val assets: List<GitHubAssetDto> = emptyList(),
)

@Serializable
internal data class GitHubAssetDto(
    val name: String = "",
    val size: Long = 0L,
    val digest: String? = null,
    @SerialName("browser_download_url") val browserDownloadUrl: String = "",
)
