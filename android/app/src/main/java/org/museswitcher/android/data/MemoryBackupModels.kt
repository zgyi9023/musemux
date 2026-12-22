package org.museswitcher.android.data

import kotlinx.serialization.Serializable

/**
 * Memory backup (记忆备份) wire + persistence model.
 *
 * Field names are byte-identical with the Mac implementation; this record
 * is BOTH the locally persisted entry (PersistedAppState.memoryBackups)
 * and the incremental-sync payload (kind="memoryBackup",
 * recordId="memoryBackup:<id>"), so the two can never drift.
 *
 * The snapshot plaintext is NEVER persisted or synced: only
 * [encryptedSnapshot] (base64 of iv||ciphertext||tag, AES-256-GCM under a
 * PBKDF2-HMAC-SHA256 600k key derived from the sync/backup passphrase,
 * per-record random [kdfSalt]) plus metadata. [sha256] is the snapshot
 * integrity hash (see MemorySnapshot), [sizeBytes] the plaintext snapshot
 * UTF-8 size, [sectionCount] the number of non-empty sections.
 */
@Serializable
data class MemoryBackupRecord(
    val id: String,
    val accountId: String,
    val accountAlias: String = "",
    val createdAtMs: Long = 0L,
    val deviceId: String = "",
    val sectionCount: Int = 0,
    val sizeBytes: Long = 0L,
    val sha256: String = "",
    val encryptedSnapshot: String = "",
    val kdfSalt: String = "",
    val formatVersion: Int = 1,
)

/**
 * A backup/restore turn suspended on a protocol confirmation card.
 * Persisted so the user can decide after an app restart; contains NO
 * snapshot plaintext and NO passphrase. Restore jobs are fully resumable
 * (chunks re-derive from the encrypted record once the passphrase is
 * re-entered); backup jobs are resumable only while no snapshot part has
 * been collected yet ([collectedPartCount] == 0), because collected parts
 * are plaintext and live in memory only.
 */
@Serializable
data class MemoryBackupPendingJob(
    val jobId: String,
    val kind: String, // "backup" | "restore"
    val accountId: String, // backup: source account; restore: target account
    val accountAlias: String = "",
    val backupId: String? = null, // restore only
    val mode: String = "merge", // restore: "merge" | "overwrite"
    val title: String = "", // dedicated session title
    val approval: GroupApprovalRecord = GroupApprovalRecord(),
    /** Restore: next chunk index to send. Backup: unused. */
    val nextPartIndex: Int = 0,
    /** Restore: "chunks" | "quiz". Backup: "collect". */
    val phase: String = "collect",
    val collectedPartCount: Int = 0,
    val createdAtMs: Long = 0L,
)

const val MEMORY_BACKUP_KIND = "memoryBackup"
const val MEMORY_BACKUP_FORMAT_VERSION = 1

fun memoryBackupRecordId(backupId: String): String = "$MEMORY_BACKUP_KIND:$backupId"

/** Dedicated protocol/DOM session title for one account's memory backup. */
fun memoryBackupSessionTitle(accountAlias: String): String =
    "Switcher记忆备份·$accountAlias"
