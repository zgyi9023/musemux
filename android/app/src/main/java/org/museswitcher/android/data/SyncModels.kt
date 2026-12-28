package org.museswitcher.android.data

import kotlinx.serialization.Serializable

/**
 * Milestone C: Mac <-> Android incremental sync wire model.
 *
 * The same JSON shapes are implemented in macos/Sources/SyncEngine.swift;
 * keep field names byte-identical on both sides.
 *
 * Scope: account metadata (never cookies / login state), group member
 * config + thread/protocol session bindings, group messages, a settings
 * subset, and artifact metadata (artifact bodies only when the user opts
 * in). Credentials are never synced: each device logs in by itself.
 */

const val SYNC_FORMAT = "muse-switcher-sync-v2"
const val SYNC_PBKDF2_ITERATIONS = 600_000
const val SYNC_MIN_PASSPHRASE = 12
const val SYNC_REMOTE_DIR = "muse-switcher-sync-v2"
const val SYNC_MANIFEST_NAME = "manifest.musesync"
const val SYNC_TOMBSTONE_TTL_MS = 90L * 24 * 3600 * 1000
const val SYNC_ARTIFACT_MAX_BYTES = 64L * 1024 * 1024
const val SYNC_ARTIFACT_TOTAL_MAX_BYTES = 200L * 1024 * 1024
// P1: artifact bodies sync as 512KB encrypted chunk shards
// (artifactChunk:<sha256>:<index>); artifact:<sha256> is metadata only.
const val SYNC_ARTIFACT_CHUNK_BYTES = 512 * 1024
const val SYNC_SHARD_MAX_BYTES = 32 * 1024 * 1024

@Serializable
data class SyncRecord(
    val recordId: String, // "account:<id>" | "group:<id>" | "message:<gid>:<mid>" | "directChat:<id>" | "directMessage:<cid>:<mid>" | "settings:global" | "artifact:<sha256>" | "artifactChunk:<sha256>:<index>"
    val kind: String, // "account" | "group" | "message" | "directChat" | "directMessage" | "settings" | "artifact" | "artifactChunk"
    val syncUpdatedAtMs: Long,
    val syncDeviceId: String,
    val syncSeq: Long,
    val deleted: Boolean = false,
    /** Canonical payload JSON (empty for tombstones). */
    val payloadJson: String = "",
    val payloadSha256: String = "",
)

@Serializable
data class SyncManifestEntry(
    val recordId: String,
    val kind: String,
    val shard: String, // file name under shards/
    val syncUpdatedAtMs: Long,
    val syncDeviceId: String,
    val syncSeq: Long,
    val deleted: Boolean = false,
    val payloadSha256: String = "",
    val sizeBytes: Long = 0,
)

@Serializable
data class SyncManifest(
    val version: Int = 2,
    val updatedAtMs: Long = 0,
    val entries: List<SyncManifestEntry> = emptyList(),
)

/** Manual export/import bundle (single encrypted file, same envelope). */
@Serializable
data class SyncPackage(
    val version: Int = 2,
    val exportedAtMs: Long = 0,
    val deviceId: String = "",
    val records: List<SyncRecord> = emptyList(),
)

@Serializable
data class SyncKnownEntry(
    val payloadSha256: String = "",
    val syncUpdatedAtMs: Long = 0,
    val syncDeviceId: String = "",
    val syncSeq: Long = 0,
    val deleted: Boolean = false,
)

/** Losing side of a record-level LWW conflict; kept so nothing is lost. */
@Serializable
data class SyncConflictCopy(
    val recordId: String,
    val keptDeviceId: String = "",
    val discardedDeviceId: String = "",
    val discardedPayloadJson: String = "",
    val discardedDeleted: Boolean = false,
    val atMs: Long = 0,
)

/** Device-local sync bookkeeping (never synced itself). */
@Serializable
data class SyncState(
    val deviceId: String = "",
    val seq: Long = 0,
    val lastSyncAtMs: Long = 0,
    val lastStatus: String = "", // "" | "ok" | "error"
    val lastError: String = "",
    val lastSummary: String = "",
    val known: Map<String, SyncKnownEntry> = emptyMap(),
    val conflicts: List<SyncConflictCopy> = emptyList(),
    val log: List<String> = emptyList(),
)

data class SyncResult(
    val pushedShards: Int,
    val pulledShards: Int,
    val appliedRecords: Int,
    val conflictCount: Int,
    val uploadedBytes: Long,
    val downloadedBytes: Long,
    val summary: String,
)

// ---- Payload DTOs (identical keys on Mac) ----

@Serializable
data class SyncAccountPayload(
    val id: String,
    val alias: String = "",
    val email: String? = null,
    val note: String = "",
    val tags: List<String> = emptyList(),
    val pinned: Boolean = false,
    val timezone: String? = null,
    val proxyUrl: String? = null,
    val createdAtMs: Long = 0,
    val protocolEnabled: Boolean = true,
    val order: Int = 0,
)

@Serializable
data class SyncGroupPayload(
    val id: String,
    val name: String = "",
    val members: List<MemberKey> = emptyList(),
    val createdAtMs: Long = 0,
    val sharedContext: String = "",
    val sharedSkills: List<GroupSharedSkill> = emptyList(),
    val memberRoles: List<GroupMemberRole> = emptyList(),
    val workflowMode: String = "parallel",
    val maxRelayHops: Int = 2,
    val threadBindings: List<GroupThreadBinding> = emptyList(),
    val protocolSessions: List<GroupProtocolSession> = emptyList(),
    val protocolTopicEpoch: Int = 0,
    // P1: team brief + acks + per-member model choice sync with the group.
    // Empty values are omitted on encode (see SyncEngine) so pre-P1
    // records stay canonical no-ops.
    val brief: GroupBrief? = null,
    val briefAcks: List<GroupBriefAck> = emptyList(),
    val memberModels: List<GroupMemberModel> = emptyList(),
    /** 1.13.8: isolation state of a synced chat (omitted when false). */
    val memoryIsolated: Boolean = false,
)

@Serializable
data class SyncAttachmentMeta(
    val id: String,
    val name: String? = null,
    val mimeType: String = "image/png",
    val sizeBytes: Long? = null,
    /** Body travels as artifact:<sha256> only when artifact sync is on. */
    val sha256: String? = null,
    // P1: "image" | "video" | "file"
    val kind: String? = null,
)

@Serializable
data class SyncArtifactMeta(
    val id: String,
    val kind: String = "image",
    val url: String? = null,
    val mimeType: String? = null,
    val sizeBytes: Long? = null,
    val sha256: String? = null,
    val createdAtMs: Long = 0,
    // P1
    val name: String? = null,
    val saveError: String? = null,
)

@Serializable
data class SyncMessagePayload(
    val groupId: String,
    val id: String,
    val role: String = "assistant",
    val sender: MemberKey? = null,
    val senderName: String = "",
    val content: String = "",
    val createdAtMs: Long = 0,
    val status: String = "done",
    val targets: List<MemberKey> = emptyList(),
    val error: String? = null,
    val channel: String? = null,
    val attachments: List<SyncAttachmentMeta> = emptyList(),
    val quote: GroupQuoteRef? = null,
    val artifacts: List<SyncArtifactMeta> = emptyList(),
    // P1 actual model label
    val model: String? = null,
)

/**
 * P1 direct chat header. External agent config/API key never syncs;
 * member may dangle on a device without that agent (explicit error UI).
 */
@Serializable
data class SyncDirectChatPayload(
    val id: String,
    val member: MemberKey,
    val title: String = "",
    val createdAtMs: Long = 0,
    val updatedAtMs: Long = 0,
    val model: String? = null,
    /** 1.13.8: isolation state of a synced chat (omitted when false). */
    val memoryIsolated: Boolean = false,
)

@Serializable
data class SyncSettingsPayload(
    val theme: String = "system",
    val protocolGroupEnabled: Boolean = true,
    val notificationsEnabled: Boolean = true,
    val quickPrompts: List<QuickPromptRecord> = emptyList(),
)

@Serializable
data class SyncArtifactPayload(
    val sha256: String,
    val mimeType: String? = null,
    val sizeBytes: Long = 0,
    // Legacy inline body (pre-P1). New records leave this empty and carry
    // chunkCount/chunkBytes; bodies live in artifactChunk records.
    val dataBase64: String = "",
    val chunkCount: Int = 0,
    val chunkBytes: Int = 0,
)

@Serializable
data class SyncArtifactChunkPayload(
    val sha256: String,
    val index: Int,
    val chunkCount: Int,
    /** Whole-body size in bytes (Mac wire shape). */
    val sizeBytes: Long = 0,
    val chunkSha256: String = "",
    val dataBase64: String = "",
)
