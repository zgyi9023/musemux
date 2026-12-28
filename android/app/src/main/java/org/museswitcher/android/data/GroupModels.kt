package org.museswitcher.android.data

import kotlinx.serialization.Serializable

/**
 * Group-chat data model (milestone B). Field names and value vocabularies
 * mirror the Mac model exactly (src/shared/types.ts +
 * macos/Sources/Models.swift) so milestone-C sync can move these records
 * between devices without translation:
 *  - MemberKey {kind: "muse"|"api"|"cli", id}
 *  - GroupChatRecord / GroupChatMessage / GroupArtifact /
 *    GroupApprovalRecord / GroupProtocolSession / GroupContextDelivery /
 *    GroupThreadBinding with the same camelCase keys.
 *
 * Android-only additions are additive fields with defaults, so old
 * persisted configs and Mac backups decode unchanged (ignoreUnknownKeys +
 * defaults), and Mac decoders ignore the extra keys:
 *  - AccountRecord.protocolEnabled, AppSettings.protocolGroupEnabled
 *  - PersistedAppState.groupChats / activeGroupId / protocolCircuits
 *
 * Only "muse" members are dispatchable on Android in milestone B;
 * "api"/"cli" members imported from a Mac backup are preserved in the
 * record (and shown as unavailable) rather than dropped, so a later
 * milestone / round-trip sync does not lose them.
 */

@Serializable
data class MemberKey(
    val kind: String, // "muse" | "api" | "cli"
    val id: String,
) {
    val keyId: String get() = "$kind:$id"

    companion object {
        fun muse(accountId: String) = MemberKey(kind = "muse", id = accountId)
    }
}

@Serializable
data class GroupChatAttachment(
    val id: String,
    /** P1: image | video | file (absent = image, legacy). */
    val kind: String? = "image",
    val mimeType: String = "image/png",
    /** Inline data URL for small images; "" for large/local files. */
    val dataUrl: String = "",
    val name: String? = null,
    val sizeBytes: Long? = null,
    /** P1: device-local path for large files (never synced as-is). */
    val localPath: String? = null,
    /** P1: sha256 of the file body, verified on save/upload. */
    val sha256: String? = null,
) {
    val effectiveKind: String
        get() = kind?.takeIf { it.isNotEmpty() }
            ?: if (mimeType.startsWith("video/")) "video"
            else if (mimeType.startsWith("image/")) "image" else "file"

    /** True when this attachment cannot go through the DOM channel. */
    val needsProtocol: Boolean
        get() = localPath != null || effectiveKind != "image" ||
            (sizeBytes ?: 0) > 2L * 1024 * 1024 || !dataUrl.startsWith("data:image/")
}

@Serializable
data class GroupQuoteRef(
    val messageId: String,
    val senderName: String = "",
    val snippet: String = "",
)

@Serializable
data class GroupSharedSkill(
    val id: String,
    val name: String = "",
    val description: String = "",
    val content: String = "",
    val enabled: Boolean = true,
    val globalSkillId: String? = null,
)

@Serializable
data class GroupMemberRole(
    val member: MemberKey,
    val role: String = "",
)

@Serializable
data class GroupThreadBinding(
    val member: MemberKey,
    val threadUrl: String = "",
    val updatedAtMs: Long = 0L,
)

@Serializable
data class GroupArtifact(
    val id: String,
    val kind: String = "image",
    val url: String? = null,
    val localPath: String? = null,
    val dataUrl: String? = null,
    val mimeType: String? = null,
    val sizeBytes: Long? = null,
    val sha256: String? = null,
    val createdAtMs: Long = 0L,
    /** P1: original file name reported by the member/sidecar. */
    val name: String? = null,
    /** P1: explicit failure when the body could not be saved/verified. */
    val saveError: String? = null,
)

@Serializable
data class GroupApprovalOption(
    val label: String = "",
    val decision: String = "",
    val destructive: Boolean? = null,
)

/** Whole approval object persisted on a suspended protocol turn. */
@Serializable
data class GroupApprovalRecord(
    val provider: String = "",
    val approvalId: String = "",
    val conversationId: String? = null,
    val dispatchId: String? = null,
    val displayHint: String? = null,
    val messageRevision: Long? = null,
    val allowAlwaysScope: String? = null,
    val inputMode: String? = null,
    val inputPlaceholder: String? = null,
    val summary: String = "",
    val options: List<GroupApprovalOption> = emptyList(),
    /** Protocol session the approval belongs to (resume handle). */
    val sessionId: String? = null,
    val receivedAtMs: Long? = null,
)

@Serializable
data class GroupProtocolSession(
    val member: MemberKey,
    val sessionId: String = "",
    val title: String = "",
    val updatedAtMs: Long = 0L,
)

@Serializable
data class GroupContextDelivery(
    val member: MemberKey,
    val deliveredMessageIds: List<String> = emptyList(),
    val fingerprint: String = "",
    val updatedAtMs: Long = 0L,
    /** P1: last team-brief version delivered to this member. */
    val briefVersion: Int = 0,
)

/** P1 team shared brief, versioned per group. */
@Serializable
data class GroupBrief(
    val version: Int,
    val text: String,
    /** Previous version text, for changed-segment delivery. */
    val prevText: String? = null,
    val updatedAtMs: Long = 0L,
    val updatedBy: String? = null,
)

@Serializable
data class GroupBriefAck(
    val member: MemberKey,
    val version: Int,
    val updatedAtMs: Long = 0L,
)

/** P1 per-member model choice inside a group (item 7). */
@Serializable
data class GroupMemberModel(
    val member: MemberKey,
    val model: String,
    val updatedAtMs: Long = 0L,
)

@Serializable
data class GroupChatMessage(
    val id: String,
    val role: String = "assistant", // "user" | "assistant"
    val sender: MemberKey? = null,
    val senderName: String = "",
    val content: String = "",
    val createdAtMs: Long = 0L,
    // "queued" | "sending" | "streaming" | "waiting_approval" | "done" |
    // "stopped" | "needs_auth" | "error"
    val status: String = "done",
    val targets: List<MemberKey> = emptyList(),
    val error: String? = null,
    val stageLabel: String? = null,
    val hopDepth: Int? = null,
    val autoRoutedChannel: String? = null,
    val attachments: List<GroupChatAttachment>? = null,
    val quote: GroupQuoteRef? = null,
    val artifacts: List<GroupArtifact>? = null,
    /** Dispatch channel that produced / is producing this reply. */
    val channel: String? = null, // "protocol" | "dom"
    /** Present while a protocol turn is suspended on a confirmation card. */
    val protocolApproval: GroupApprovalRecord? = null,
    /** P1: actual model that produced this reply (Muse = "默认模型"). */
    val model: String? = null,
)

/** P1 direct (1:1) chat with one member; messages reuse GroupChatMessage. */
@Serializable
data class DirectChatRecord(
    val id: String,
    val member: MemberKey,
    val title: String = "",
    val createdAtMs: Long = 0L,
    val updatedAtMs: Long = 0L,
    /** Remembered model for this conversation (API/CLI; Muse = default). */
    val model: String? = null,
    val messages: List<GroupChatMessage> = emptyList(),
    /** 1.13.8 per-chat isolation switches (see Mac Models.swift). */
    val syncToOtherDevices: Boolean = true,
    val memoryIsolated: Boolean = false,
    val remoteCopyDeletePending: Boolean = false,
    val isolationEpoch: Int = 0,
)

@Serializable
data class GroupChatRecord(
    val id: String,
    val name: String = "",
    val members: List<MemberKey> = emptyList(),
    val createdAtMs: Long = 0L,
    val messages: List<GroupChatMessage> = emptyList(),
    val sharedContext: String = "",
    val sharedSkills: List<GroupSharedSkill> = emptyList(),
    val memberRoles: List<GroupMemberRole> = emptyList(),
    // "parallel" | "review" | "a2a_relay" | "commander"
    val workflowMode: String = "parallel",
    val maxRelayHops: Int = 2,
    val threadBindings: List<GroupThreadBinding> = emptyList(),
    val contextDelivery: List<GroupContextDelivery> = emptyList(),
    val protocolSessions: List<GroupProtocolSession> = emptyList(),
    val protocolTopicEpoch: Int = 0,
    /** P1 team shared brief + per-member acknowledged versions. */
    val brief: GroupBrief? = null,
    val briefAcks: List<GroupBriefAck> = emptyList(),
    /** P1 per-member model choice in this group (item 7). */
    val memberModels: List<GroupMemberModel> = emptyList(),
    /** 1.13.8 per-chat isolation switches (see Mac Models.swift). */
    val syncToOtherDevices: Boolean = true,
    val memoryIsolated: Boolean = false,
    val remoteCopyDeletePending: Boolean = false,
)

/**
 * Per-account protocol circuit-breaker state (Android-persisted; Mac keeps
 * the same shape in memory — see src/shared/protocol-channel.ts
 * CircuitState). Device-local: milestone C should not sync this.
 */
@Serializable
data class ProtocolCircuitState(
    val consecutivePreSubmitFailures: Int = 0,
    val openUntilMs: Long = 0L,
)
