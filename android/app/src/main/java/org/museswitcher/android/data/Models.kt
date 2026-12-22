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
    val autoCheckUpdates: Boolean = false,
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
) {
    fun notesFor(isEn: Boolean): String =
        if (isEn) releaseNotesEn.ifBlank { releaseNotesZh } else releaseNotesZh.ifBlank { releaseNotesEn }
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
