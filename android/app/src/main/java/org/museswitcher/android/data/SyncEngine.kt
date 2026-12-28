package org.museswitcher.android.data

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID

/**
 * Milestone C incremental sync engine (Android side; Mac mirror in
 * macos/Sources/SyncEngine.swift).
 *
 * Transport: user-owned WebDAV directory `muse-switcher-sync-v2/` holding
 * an encrypted manifest + one encrypted shard per record, so changing one
 * message uploads one small shard + the manifest, never the whole backup
 * (the legacy whole-package `.musebackup` push/pull is untouched).
 * Relay plaintext sync is not used. WebDAV address/account/password and
 * the sync passphrase are entered in-app only, never logged.
 *
 * Crypto: AES-256-GCM, PBKDF2-HMAC-SHA256 600k iterations, passphrase
 * >= 12 chars. One key derivation per session (salt lives in the manifest
 * envelope header; every shard has a fresh IV). Wrong passphrase fails on
 * the manifest before anything local is touched or overwritten.
 *
 * Merge: per-record LWW by (syncUpdatedAtMs, syncDeviceId, syncSeq);
 * messages dedupe by id; deletions propagate as tombstones (pruned after
 * 90 days); when both sides changed a record since the last sync the
 * losing payload is kept as a conflict copy + log entry, never dropped.
 *
 * Never synced: cookies / login state / auth & quota state / protocol
 * circuits / context-delivery cursors / WebDAV & Relay credentials /
 * auto-approve. Each device logs in by itself.
 */
object SyncEngine {

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    fun shardName(recordId: String): String = sha256Hex(recordId.toByteArray(Charsets.UTF_8)) + ".musesync"

    /**
     * Canonical payload JSON (sorted keys, null object values dropped,
     * minimal escaping) so the same logical record hashes identically on
     * Mac and Android; otherwise every cross-device sync would re-upload
     * unchanged records. Swift mirror: SyncEngine.canonicalJson.
     */
    fun canonicalJson(json: String): String {
        val el = runCatching { MuseJson.parseToJsonElement(json) }.getOrNull() ?: return json
        val sb = StringBuilder()
        writeCanonical(el, sb)
        return sb.toString()
    }

    private fun writeCanonical(el: JsonElement, sb: StringBuilder) {
        when (el) {
            is JsonObject -> {
                sb.append('{')
                var first = true
                for ((k, v) in el.entries.sortedBy { it.key }) {
                    if (v is JsonNull) continue
                    if (!first) sb.append(',')
                    first = false
                    writeCanonicalString(k, sb)
                    sb.append(':')
                    writeCanonical(v, sb)
                }
                sb.append('}')
            }
            is JsonArray -> {
                sb.append('[')
                el.forEachIndexed { i, v ->
                    if (i > 0) sb.append(',')
                    writeCanonical(v, sb)
                }
                sb.append(']')
            }
            is JsonPrimitive -> {
                if (el.isString) writeCanonicalString(el.content, sb) else sb.append(el.content)
            }
            else -> sb.append("null")
        }
    }

    private fun writeCanonicalString(value: String, sb: StringBuilder) {
        sb.append('"')
        for (ch in value) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                else -> if (ch.code < 0x20) sb.append("\\u%04x".format(ch.code)) else sb.append(ch)
            }
        }
        sb.append('"')
    }

    /** 0..4 strength score for UI hint; sync requires length >= 12. */
    fun passphraseStrength(pass: String): Int {
        if (pass.length < SYNC_MIN_PASSPHRASE) return 0
        var score = 1
        if (pass.length >= 16) score++
        val classes = listOf(
            pass.any { it.isLowerCase() }, pass.any { it.isUpperCase() },
            pass.any { it.isDigit() }, pass.any { !it.isLetterOrDigit() },
        ).count { it }
        if (classes >= 3) score++
        if (classes == 4 && pass.length >= 20) score++
        return score.coerceAtMost(4)
    }

    fun requireSyncPassphrase(pass: String) {
        require(pass.trim().length >= SYNC_MIN_PASSPHRASE) {
            "同步口令至少 $SYNC_MIN_PASSPHRASE 位（新同步包 PBKDF2 600k 迭代；旧 .musebackup 导入仍按原口令）"
        }
    }

    fun ensureDeviceId(state: SyncState): SyncState =
        if (state.deviceId.isNotBlank()) state
        else state.copy(deviceId = "android-" + UUID.randomUUID().toString().take(8))

    // ---------- derive local records from app state ----------

    /**
     * Omit empty P1 group fields so pre-P1 records stay canonical
     * no-ops when re-derived (Mac SyncGroupPayload.encode parity).
     */
    private fun groupPayloadJson(gp: SyncGroupPayload): String {
        val el = MuseJson.parseToJsonElement(
            MuseJson.encodeToString(SyncGroupPayload.serializer(), gp),
        ) as JsonObject
        val filtered = el.filterKeys { k ->
            !(k == "briefAcks" && gp.briefAcks.isEmpty()) &&
                !(k == "memberModels" && gp.memberModels.isEmpty()) &&
                !(k == "memoryIsolated" && !gp.memoryIsolated)
        }
        return canonicalJson(JsonObject(filtered).toString())
    }

    private fun directPayloadJson(dp: SyncDirectChatPayload): String {
        val el = MuseJson.parseToJsonElement(
            MuseJson.encodeToString(SyncDirectChatPayload.serializer(), dp),
        ) as JsonObject
        val filtered = el.filterKeys { k ->
            !(k == "memoryIsolated" && !dp.memoryIsolated)
        }
        return canonicalJson(JsonObject(filtered).toString())
    }

    /** Frozen record prefixes for local-only chats (1.13.8). */
    fun frozenRecordPrefixes(state: PersistedAppState): List<String> {
        val out = mutableListOf<String>()
        for (g in state.groupChats) {
            if (!g.syncToOtherDevices && !g.remoteCopyDeletePending) {
                out += "group:${g.id}"; out += "message:${g.id}:"
            }
        }
        for (c in state.directChats) {
            if (!c.syncToOtherDevices && !c.remoteCopyDeletePending) {
                out += "directChat:${c.id}"; out += "directMessage:${c.id}:"
            }
        }
        return out
    }

    /** recordId -> (kind, payloadJson). Artifact bodies only when opted in. */
    fun derivePayloads(state: PersistedAppState, filesDir: File?): Map<String, Pair<String, String>> {
        val out = LinkedHashMap<String, Pair<String, String>>()
        state.accounts.forEachIndexed { idx, acc ->
            val p = SyncAccountPayload(
                id = acc.id, alias = acc.alias, email = acc.email, note = acc.note,
                tags = acc.tags, pinned = acc.pinned, timezone = acc.timezone,
                proxyUrl = acc.proxyUrl, createdAtMs = acc.createdAtMs,
                protocolEnabled = acc.protocolEnabled, order = idx,
            )
            out["account:${acc.id}"] = "account" to canonicalJson(MuseJson.encodeToString(SyncAccountPayload.serializer(), p))
        }
        var artifactTotal = 0L
        val artifactBodies = LinkedHashMap<String, Pair<SyncArtifactPayload, ByteArray>>()
        val maxFile = minOf(
            state.settings.artifactSyncMaxFileBytes.takeIf { it > 0 }
                ?: ARTIFACT_SYNC_DEFAULT_MAX_FILE_BYTES,
            SYNC_ARTIFACT_MAX_BYTES,
        )
        val maxTotal = state.settings.artifactSyncMaxTotalBytes.takeIf { it > 0 }
            ?: ARTIFACT_SYNC_DEFAULT_MAX_TOTAL_BYTES
        fun collectArtifactBody(sha: String?, mime: String?, localPath: String?, dataUrl: String?) {
            if (!state.settings.artifactSyncEnabled || sha.isNullOrBlank()) return
            if (artifactBodies.containsKey(sha)) return
            val bytes: ByteArray? = when {
                !localPath.isNullOrBlank() && File(localPath).isFile ->
                    runCatching { File(localPath).readBytes() }.getOrNull()
                !dataUrl.isNullOrBlank() && dataUrl.contains(",") ->
                    runCatching { Base64.getDecoder().decode(dataUrl.substringAfter(",")) }.getOrNull()
                filesDir != null && File(filesDir, "sync-artifacts/$sha").isFile ->
                    runCatching { File(filesDir, "sync-artifacts/$sha").readBytes() }.getOrNull()
                else -> null
            }
            if (bytes == null || bytes.isEmpty() || bytes.size > maxFile) return
            if (sha256Hex(bytes) != sha) return
            if (artifactTotal + bytes.size > maxTotal) return
            artifactTotal += bytes.size
            val plan = planArtifactChunks(sha, bytes.size.toLong())
            artifactBodies[sha] = SyncArtifactPayload(
                sha256 = sha, mimeType = mime, sizeBytes = bytes.size.toLong(),
                dataBase64 = "", chunkCount = plan.chunkCount,
                chunkBytes = SYNC_ARTIFACT_CHUNK_BYTES,
            ) to bytes
        }
        fun messagePayload(containerId: String, m: GroupChatMessage): SyncMessagePayload {
            val atts = (m.attachments ?: emptyList()).map { att ->
                var sha = att.sha256
                if (sha == null && att.dataUrl.contains(",")) {
                    sha = runCatching {
                        sha256Hex(Base64.getDecoder().decode(att.dataUrl.substringAfter(",")))
                    }.getOrNull()
                }
                collectArtifactBody(sha, att.mimeType, att.localPath, att.dataUrl)
                SyncAttachmentMeta(
                    id = att.id, name = att.name, mimeType = att.mimeType,
                    sizeBytes = att.sizeBytes, sha256 = sha, kind = att.effectiveKind,
                )
            }
            val arts = (m.artifacts ?: emptyList()).map { art ->
                collectArtifactBody(art.sha256, art.mimeType, art.localPath, art.dataUrl)
                SyncArtifactMeta(
                    id = art.id, kind = art.kind, url = art.url, mimeType = art.mimeType,
                    sizeBytes = art.sizeBytes, sha256 = art.sha256,
                    createdAtMs = art.createdAtMs, name = art.name,
                    saveError = art.saveError,
                )
            }
            val inFlight = m.status in setOf("queued", "sending", "streaming", "waiting_approval")
            return SyncMessagePayload(
                groupId = containerId, id = m.id, role = m.role, sender = m.sender,
                senderName = m.senderName, content = m.content, createdAtMs = m.createdAtMs,
                status = if (inFlight) "error" else m.status,
                targets = m.targets,
                error = if (inFlight) "在其他设备执行中/待授权，未同步执行状态" else m.error,
                channel = m.channel, attachments = atts, quote = m.quote,
                artifacts = arts, model = m.model,
            )
        }
        for (g in state.groupChats.filter { it.syncToOtherDevices }) {
            val gp = SyncGroupPayload(
                id = g.id, name = g.name, members = g.members, createdAtMs = g.createdAtMs,
                sharedContext = g.sharedContext, sharedSkills = g.sharedSkills,
                memberRoles = g.memberRoles, workflowMode = g.workflowMode,
                maxRelayHops = g.maxRelayHops, threadBindings = g.threadBindings,
                protocolSessions = g.protocolSessions, protocolTopicEpoch = g.protocolTopicEpoch,
                brief = g.brief, briefAcks = g.briefAcks, memberModels = g.memberModels,
                memoryIsolated = g.memoryIsolated,
            )
            out["group:${g.id}"] = "group" to groupPayloadJson(gp)
            for (m in g.messages) {
                out["message:${g.id}:${m.id}"] = "message" to canonicalJson(
                    MuseJson.encodeToString(
                        SyncMessagePayload.serializer(), messagePayload(g.id, m),
                    ),
                )
            }
        }
        for (chat in state.directChats.filter { it.syncToOtherDevices }) {
            val dp = SyncDirectChatPayload(
                id = chat.id, member = chat.member, title = chat.title,
                createdAtMs = chat.createdAtMs, updatedAtMs = chat.updatedAtMs,
                model = chat.model, memoryIsolated = chat.memoryIsolated,
            )
            out["directChat:${chat.id}"] = "directChat" to directPayloadJson(dp)
            for (m in chat.messages) {
                out["directMessage:${chat.id}:${m.id}"] = "directMessage" to canonicalJson(
                    MuseJson.encodeToString(
                        SyncMessagePayload.serializer(), messagePayload(chat.id, m),
                    ),
                )
            }
        }
        for (b in state.memoryBackups) {
            out[memoryBackupRecordId(b.id)] = MEMORY_BACKUP_KIND to
                canonicalJson(MuseJson.encodeToString(MemoryBackupRecord.serializer(), b))
        }
        val sp = SyncSettingsPayload(
            theme = state.settings.darkMode,
            protocolGroupEnabled = state.settings.protocolGroupEnabled,
            notificationsEnabled = state.settings.notificationsEnabled,
            quickPrompts = state.settings.quickPrompts,
        )
        out["settings:global"] = "settings" to canonicalJson(MuseJson.encodeToString(SyncSettingsPayload.serializer(), sp))
        for ((sha, entry) in artifactBodies) {
            val (meta, data) = entry
            out["artifact:$sha"] = "artifact" to canonicalJson(
                MuseJson.encodeToString(SyncArtifactPayload.serializer(), meta),
            )
            // Hash dedupe: one chunk set per body, shared by every reference.
            for (index in 0 until meta.chunkCount) {
                val from = index * SYNC_ARTIFACT_CHUNK_BYTES
                val to = minOf(from + SYNC_ARTIFACT_CHUNK_BYTES, data.size)
                val chunk = data.copyOfRange(from, to)
                val payload = SyncArtifactChunkPayload(
                    sha256 = sha, index = index, chunkCount = meta.chunkCount,
                    sizeBytes = data.size.toLong(),
                    chunkSha256 = sha256Hex(chunk),
                    dataBase64 = Base64.getEncoder().encodeToString(chunk),
                )
                out[artifactChunkRecordId(sha, index)] = "artifactChunk" to canonicalJson(
                    MuseJson.encodeToString(SyncArtifactChunkPayload.serializer(), payload),
                )
            }
        }
        return out
    }

    /**
     * Stamp derived payloads against last-synced `known`: unchanged records
     * keep their stamp, changed/new records get (now, deviceId, seq++),
     * vanished known records become tombstones. Returns records + the
     * sync state with the advanced seq (known is only updated after a
     * successful sync).
     */
    fun stampLocal(
        payloads: Map<String, Pair<String, String>>,
        sync: SyncState,
        nowMs: Long,
        frozenPrefixes: List<String> = emptyList(),
    ): Pair<List<SyncRecord>, SyncState> {
        var seq = sync.seq
        val records = mutableListOf<SyncRecord>()
        for ((recordId, kindPayload) in payloads) {
            val (kind, payloadJson) = kindPayload
            val sha = sha256Hex(payloadJson.toByteArray(Charsets.UTF_8))
            val known = sync.known[recordId]
            if (known != null && !known.deleted && known.payloadSha256 == sha) {
                records += SyncRecord(
                    recordId, kind, known.syncUpdatedAtMs, known.syncDeviceId, known.syncSeq,
                    deleted = false, payloadJson = payloadJson, payloadSha256 = sha,
                )
            } else {
                seq++
                records += SyncRecord(
                    recordId, kind, nowMs, sync.deviceId, seq,
                    deleted = false, payloadJson = payloadJson, payloadSha256 = sha,
                )
            }
        }
        for ((recordId, known) in sync.known) {
            if (payloads.containsKey(recordId)) continue
            // Local-only chats: keep the remote copy untouched.
            if (frozenPrefixes.any { recordId == it || recordId.startsWith(it) }) {
                records += SyncRecord(
                    recordId, kindOf(recordId), known.syncUpdatedAtMs, known.syncDeviceId, known.syncSeq,
                    deleted = known.deleted, payloadJson = "", payloadSha256 = known.payloadSha256,
                )
                continue
            }
            // Artifact bodies are opt-in: turning the switch off (or a body
            // being unavailable locally) must not delete them remotely.
            if (recordId.startsWith("artifact:") || recordId.startsWith("artifactChunk:")) {
                records += SyncRecord(
                    recordId, kindOf(recordId), known.syncUpdatedAtMs, known.syncDeviceId, known.syncSeq,
                    deleted = known.deleted, payloadJson = "", payloadSha256 = known.payloadSha256,
                )
                continue
            }
            if (known.deleted) {
                if (nowMs - known.syncUpdatedAtMs <= SYNC_TOMBSTONE_TTL_MS) {
                    records += SyncRecord(
                        recordId, kindOf(recordId), known.syncUpdatedAtMs, known.syncDeviceId,
                        known.syncSeq, deleted = true, payloadJson = "", payloadSha256 = "",
                    )
                }
                // else: tombstone pruned (cleanup)
            } else {
                seq++
                records += SyncRecord(
                    recordId, kindOf(recordId), nowMs, sync.deviceId, seq,
                    deleted = true, payloadJson = "", payloadSha256 = "",
                )
            }
        }
        return records to sync.copy(seq = seq)
    }

    fun kindOf(recordId: String): String = recordId.substringBefore(':').ifBlank { "unknown" }

    // ---------- merge ----------

    data class MergeOutcome(
        val winners: Map<String, SyncRecord>,
        val toApply: List<SyncRecord>,   // remote winners differing from local
        val toPush: List<SyncRecord>,    // local winners differing from remote
        val conflicts: List<SyncConflictCopy>,
    )

    private fun compareStamp(a: SyncRecord, b: SyncRecord): Int {
        if (a.syncUpdatedAtMs != b.syncUpdatedAtMs) return a.syncUpdatedAtMs.compareTo(b.syncUpdatedAtMs)
        val d = a.syncDeviceId.compareTo(b.syncDeviceId)
        if (d != 0) return d
        if (a.syncSeq != b.syncSeq) return a.syncSeq.compareTo(b.syncSeq)
        return a.payloadSha256.compareTo(b.payloadSha256)
    }

    fun merge(
        local: List<SyncRecord>,
        remote: List<SyncRecord>,
        sync: SyncState,
        nowMs: Long,
    ): MergeOutcome {
        val localById = local.associateBy { it.recordId }
        val remoteById = remote.associateBy { it.recordId }
        val winners = LinkedHashMap<String, SyncRecord>()
        val toApply = mutableListOf<SyncRecord>()
        val toPush = mutableListOf<SyncRecord>()
        val conflicts = mutableListOf<SyncConflictCopy>()
        for (recordId in (localById.keys + remoteById.keys)) {
            val l = localById[recordId]
            val r = remoteById[recordId]
            // A local artifact placeholder (body not held locally) never
            // wins over / deletes the remote body.
            val localIsPlaceholder = l != null && l.payloadJson.isEmpty() && !l.deleted
            when {
                l == null && r != null -> { winners[recordId] = r; toApply += r }
                r == null && l != null -> {
                    winners[recordId] = l
                    if (!localIsPlaceholder) toPush += l
                }
                l != null && r != null -> {
                    if (l.payloadSha256 == r.payloadSha256 && l.deleted == r.deleted) {
                        winners[recordId] = if (compareStamp(l, r) >= 0) l else r
                    } else if (localIsPlaceholder) {
                        winners[recordId] = r
                    } else {
                        val known = sync.known[recordId]
                        val localDirty = known == null || known.payloadSha256 != l.payloadSha256 || known.deleted != l.deleted
                        val remoteChanged = known == null || known.payloadSha256 != r.payloadSha256 || known.deleted != r.deleted
                        // First pairing (no baseline): the side that synced
                        // first is the baseline; the local differing copy
                        // is kept as a conflict copy below, never dropped.
                        val winner = if (known == null) r else if (compareStamp(l, r) >= 0) l else r
                        val loser = if (winner === l) r else l
                        winners[recordId] = winner
                        if (localDirty && remoteChanged) {
                            conflicts += SyncConflictCopy(
                                recordId = recordId,
                                keptDeviceId = winner.syncDeviceId,
                                discardedDeviceId = loser.syncDeviceId,
                                discardedPayloadJson = loser.payloadJson,
                                discardedDeleted = loser.deleted,
                                atMs = nowMs,
                            )
                        }
                        if (winner === r) toApply += r else toPush += l
                    }
                }
            }
        }
        return MergeOutcome(winners, toApply, toPush, conflicts)
    }

    // ---------- apply remote winners to app state ----------

    fun applyRecords(
        state: PersistedAppState,
        records: List<SyncRecord>,
        filesDir: File?,
    ): PersistedAppState = applyRecordsWithWarnings(state, records, filesDir).first

    /**
     * P1: artifact bodies reassemble from chunk shards with metadata
     * consistency checks; problems surface as warnings, never silent.
     */
    fun applyRecordsWithWarnings(
        state: PersistedAppState,
        records: List<SyncRecord>,
        filesDir: File?,
    ): Pair<PersistedAppState, List<String>> {
        val warnings = mutableListOf<String>()
        var accounts = state.accounts
        var groups = state.groupChats
        var directChats = state.directChats
        var activeDirectChatId = state.activeDirectChatId
        var settings = state.settings
        var memoryBackups = state.memoryBackups
        fun writeBody(sha: String, data: ByteArray) {
            if (filesDir == null) return
            val dir = File(filesDir, "sync-artifacts").apply { mkdirs() }
            File(dir, sha).writeBytes(data)
        }
        // Legacy inline bodies + metadata records.
        val artifactMetas = mutableMapOf<String, SyncArtifactPayload>()
        for (rec in records.filter { it.kind == "artifact" && !it.deleted }) {
            val body = runCatching {
                MuseJson.decodeFromString(SyncArtifactPayload.serializer(), rec.payloadJson)
            }.getOrNull()
            if (body == null) {
                warnings += "产物元数据损坏，已跳过一条"
                continue
            }
            artifactMetas[body.sha256] = body
            if (body.dataBase64.isNotEmpty()) {
                val bytes = runCatching { Base64.getDecoder().decode(body.dataBase64) }.getOrNull()
                if (bytes == null || bytes.size > SYNC_ARTIFACT_MAX_BYTES ||
                    sha256Hex(bytes) != body.sha256
                ) {
                    warnings += "产物本体校验失败（旧格式），已跳过"
                    continue
                }
                writeBody(body.sha256, bytes)
            }
        }
        // Chunk shards: cache parts, reassemble when complete.
        if (filesDir != null) {
            val chunkDir = File(filesDir, "sync-artifacts/artifact-chunks")
            val touchedShas = mutableSetOf<String>()
            for (rec in records.filter { it.kind == "artifactChunk" && !it.deleted }) {
                val chunk = runCatching {
                    MuseJson.decodeFromString(
                        SyncArtifactChunkPayload.serializer(), rec.payloadJson,
                    )
                }.getOrNull()
                val data = chunk?.let {
                    runCatching { Base64.getDecoder().decode(it.dataBase64) }.getOrNull()
                }
                if (chunk == null || data == null || chunk.index < 0 ||
                    chunk.chunkCount <= 0 || chunk.index >= chunk.chunkCount ||
                    data.size > SYNC_ARTIFACT_CHUNK_BYTES ||
                    sha256Hex(data) != chunk.chunkSha256
                ) {
                    warnings += "产物分片校验失败，已跳过一片"
                    continue
                }
                chunkDir.mkdirs()
                File(chunkDir, "${chunk.sha256}-${chunk.index}.part").writeBytes(data)
                File(chunkDir, "${chunk.sha256}.meta").writeText(
                    "{\"chunkCount\":${chunk.chunkCount},\"sizeBytes\":${chunk.sizeBytes}}",
                )
                touchedShas += chunk.sha256
            }
            for (sha in touchedShas) {
                var chunkCount = artifactMetas[sha]?.chunkCount ?: 0
                var sizeBytes = artifactMetas[sha]?.sizeBytes ?: 0L
                if (chunkCount == 0) {
                    val metaFile = File(chunkDir, "$sha.meta")
                    val obj = runCatching {
                        MuseJson.parseToJsonElement(metaFile.readText()) as JsonObject
                    }.getOrNull()
                    chunkCount = (obj?.get("chunkCount") as? JsonPrimitive)
                        ?.content?.toIntOrNull() ?: 0
                    sizeBytes = (obj?.get("sizeBytes") as? JsonPrimitive)
                        ?.content?.toLongOrNull() ?: 0L
                }
                if (chunkCount <= 0) continue
                val parts = (0 until chunkCount).map { File(chunkDir, "$sha-$it.part") }
                if (parts.any { !it.isFile }) {
                    warnings += "产物分片不完整，待下次同步补齐（${sha.take(8)}…）"
                    continue
                }
                val assembled = parts.fold(ByteArray(0)) { acc, f -> acc + f.readBytes() }
                val consistency = verifyChunkSet(
                    sha256 = sha,
                    sizeBytes = if (sizeBytes > 0) sizeBytes else assembled.size.toLong(),
                    chunkCount = chunkCount,
                    chunks = parts.mapIndexed { i, f ->
                        ChunkMetaRef(i, f.length(), chunkCount)
                    },
                    reassembledSha256 = sha256Hex(assembled),
                )
                if (consistency != null || assembled.size > SYNC_ARTIFACT_MAX_BYTES) {
                    warnings += consistency ?: "产物超过大小上限，已拒绝重组"
                    continue
                }
                writeBody(sha, assembled)
                parts.forEach { it.delete() }
                File(chunkDir, "$sha.meta").delete()
            }
        }
        fun artifactDataUrl(sha: String?, mime: String?): String? {
            if (sha.isNullOrBlank() || filesDir == null) return null
            val f = File(filesDir, "sync-artifacts/$sha")
            if (!f.isFile || f.length() > 1_500_000) return null
            return "data:${mime ?: "image/png"};base64," +
                Base64.getEncoder().encodeToString(f.readBytes())
        }
        fun artifactLocalPath(sha: String?): String? {
            if (sha.isNullOrBlank() || filesDir == null) return null
            val f = File(filesDir, "sync-artifacts/$sha")
            return if (f.isFile) f.absolutePath else null
        }
        fun buildSyncedMessage(
            p: SyncMessagePayload,
            existing: GroupChatMessage?,
        ): GroupChatMessage {
            val atts = p.attachments.map { att ->
                val old = existing?.attachments?.firstOrNull { it.id == att.id }
                GroupChatAttachment(
                    id = att.id,
                    kind = att.kind ?: old?.kind,
                    mimeType = att.mimeType,
                    dataUrl = artifactDataUrl(att.sha256, att.mimeType)
                        ?: old?.dataUrl ?: "",
                    name = att.name ?: old?.name,
                    sizeBytes = att.sizeBytes ?: old?.sizeBytes,
                    localPath = artifactLocalPath(att.sha256) ?: old?.localPath,
                    sha256 = att.sha256 ?: old?.sha256,
                )
            }
            val arts = p.artifacts.map { art ->
                val old = existing?.artifacts?.firstOrNull { it.id == art.id }
                var localPath = artifactLocalPath(art.sha256) ?: old?.localPath
                var saveError = art.saveError ?: old?.saveError
                // Metadata consistency: synced body size must match meta.
                val lp = localPath
                val metaSize = art.sizeBytes
                if (lp != null && metaSize != null && metaSize > 0) {
                    val actual = File(lp).takeIf { it.isFile }?.length()
                    if (actual != null && actual != metaSize) {
                        saveError =
                            "同步产物大小与元数据不一致（元数据 ${metaSize}B，实际 ${actual}B）"
                        localPath = null
                    }
                }
                GroupArtifact(
                    id = art.id, kind = art.kind, url = art.url,
                    localPath = localPath,
                    dataUrl = artifactDataUrl(art.sha256, art.mimeType) ?: old?.dataUrl,
                    mimeType = art.mimeType,
                    sizeBytes = art.sizeBytes ?: old?.sizeBytes,
                    sha256 = art.sha256, createdAtMs = art.createdAtMs,
                    name = art.name ?: old?.name, saveError = saveError,
                )
            }
            return GroupChatMessage(
                id = p.id, role = p.role, sender = p.sender,
                senderName = p.senderName, content = p.content,
                createdAtMs = p.createdAtMs, status = p.status,
                targets = p.targets, error = p.error, channel = p.channel,
                attachments = atts.ifEmpty { existing?.attachments },
                quote = p.quote,
                artifacts = arts.ifEmpty { existing?.artifacts },
                model = p.model ?: existing?.model,
            )
        }
        val accountOrder = mutableMapOf<String, Int>()
        // Groups/direct chats before messages so messages land somewhere real.
        val ordered = records.sortedBy {
            when (it.kind) {
                "account" -> 0; "group" -> 1; "directChat" -> 1; "settings" -> 2
                "message" -> 3; "directMessage" -> 3; MEMORY_BACKUP_KIND -> 4
                else -> 5
            }
        }
        val localOnlyGroupIds = groups.filter { !it.syncToOtherDevices }.map { it.id }.toSet()
        val localOnlyDirectIds = directChats.filter { !it.syncToOtherDevices }.map { it.id }.toSet()
        for (rec in ordered) {
            val recParts = rec.recordId.split(":", limit = 3)
            if ((rec.kind == "group" || rec.kind == "message") &&
                recParts.size >= 2 && recParts[1] in localOnlyGroupIds
            ) continue
            if ((rec.kind == "directChat" || rec.kind == "directMessage") &&
                recParts.size >= 2 && recParts[1] in localOnlyDirectIds
            ) continue
            when (rec.kind) {
                "account" -> {
                    val id = rec.recordId.removePrefix("account:")
                    if (rec.deleted) {
                        accounts = accounts.filterNot { it.id == id }
                    } else {
                        val p = runCatching {
                            MuseJson.decodeFromString(SyncAccountPayload.serializer(), rec.payloadJson)
                        }.getOrNull() ?: continue
                        accountOrder[p.id] = p.order
                        val existing = accounts.firstOrNull { it.id == p.id }
                        accounts = if (existing == null) {
                            accounts + AccountRecord(
                                id = p.id, alias = p.alias, email = p.email, note = p.note,
                                tags = p.tags, pinned = p.pinned, timezone = p.timezone,
                                proxyUrl = p.proxyUrl, createdAtMs = p.createdAtMs,
                                // Login state never syncs: log in on this device.
                                authState = "unknown", protocolEnabled = p.protocolEnabled,
                            )
                        } else {
                            accounts.map {
                                if (it.id != p.id) it else it.copy(
                                    alias = p.alias, email = p.email, note = p.note, tags = p.tags,
                                    pinned = p.pinned, timezone = p.timezone, proxyUrl = p.proxyUrl,
                                    createdAtMs = p.createdAtMs, protocolEnabled = p.protocolEnabled,
                                )
                            }
                        }
                    }
                }
                "group" -> {
                    val id = rec.recordId.removePrefix("group:")
                    if (rec.deleted) {
                        groups = groups.filterNot { it.id == id }
                    } else {
                        val p = runCatching {
                            MuseJson.decodeFromString(SyncGroupPayload.serializer(), rec.payloadJson)
                        }.getOrNull() ?: continue
                        val existing = groups.firstOrNull { it.id == p.id }
                        val merged = GroupChatRecord(
                            id = p.id, name = p.name, members = p.members, createdAtMs = p.createdAtMs,
                            messages = existing?.messages ?: emptyList(),
                            sharedContext = p.sharedContext, sharedSkills = p.sharedSkills,
                            memberRoles = p.memberRoles, workflowMode = p.workflowMode,
                            maxRelayHops = p.maxRelayHops, threadBindings = p.threadBindings,
                            // Context-delivery cursors are device-local.
                            contextDelivery = existing?.contextDelivery ?: emptyList(),
                            protocolSessions = p.protocolSessions,
                            protocolTopicEpoch = p.protocolTopicEpoch,
                            brief = p.brief ?: existing?.brief,
                            briefAcks = p.briefAcks.ifEmpty { existing?.briefAcks ?: emptyList() },
                            memberModels = p.memberModels.ifEmpty {
                                existing?.memberModels ?: emptyList()
                            },
                            memoryIsolated = p.memoryIsolated,
                            syncToOtherDevices = existing?.syncToOtherDevices ?: true,
                            remoteCopyDeletePending = existing?.remoteCopyDeletePending ?: false,
                        )
                        groups = if (existing == null) groups + merged
                        else groups.map { if (it.id == p.id) merged else it }
                    }
                }
                "message" -> {
                    val parts = rec.recordId.split(":", limit = 3)
                    if (parts.size < 3) continue
                    val groupId = parts[1]; val messageId = parts[2]
                    if (rec.deleted) {
                        groups = groups.map { g ->
                            if (g.id != groupId) g
                            else g.copy(messages = g.messages.filterNot { it.id == messageId })
                        }
                    } else {
                        val p = runCatching {
                            MuseJson.decodeFromString(SyncMessagePayload.serializer(), rec.payloadJson)
                        }.getOrNull() ?: continue
                        if (groups.none { it.id == groupId }) {
                            groups = groups + GroupChatRecord(
                                id = groupId, name = groupId, createdAtMs = p.createdAtMs,
                            )
                        }
                        groups = groups.map { g ->
                            if (g.id != groupId) g else {
                                val existing = g.messages.firstOrNull { it.id == messageId }
                                val msg = buildSyncedMessage(p, existing)
                                val msgs = if (existing == null) g.messages + msg
                                else g.messages.map { if (it.id == messageId) msg else it }
                                g.copy(messages = msgs.sortedBy { it.createdAtMs })
                            }
                        }
                    }
                }
                "directChat" -> {
                    val id = rec.recordId.removePrefix("directChat:")
                    if (rec.deleted) {
                        directChats = directChats.filterNot { it.id == id }
                        if (activeDirectChatId == id) activeDirectChatId = null
                    } else {
                        val p = runCatching {
                            MuseJson.decodeFromString(
                                SyncDirectChatPayload.serializer(), rec.payloadJson,
                            )
                        }.getOrNull() ?: continue
                        val existing = directChats.firstOrNull { it.id == p.id }
                        directChats = if (existing == null) {
                            directChats + DirectChatRecord(
                                id = p.id, member = p.member, title = p.title,
                                createdAtMs = p.createdAtMs, updatedAtMs = p.updatedAtMs,
                                model = p.model, messages = emptyList(),
                                memoryIsolated = p.memoryIsolated,
                            )
                        } else {
                            directChats.map {
                                if (it.id != p.id) it else it.copy(
                                    member = p.member, title = p.title,
                                    updatedAtMs = p.updatedAtMs,
                                    model = p.model ?: it.model,
                                    memoryIsolated = p.memoryIsolated,
                                )
                            }
                        }
                    }
                }
                "directMessage" -> {
                    val parts = rec.recordId.split(":", limit = 3)
                    if (parts.size < 3) continue
                    val chatId = parts[1]; val messageId = parts[2]
                    if (rec.deleted) {
                        directChats = directChats.map { c ->
                            if (c.id != chatId) c
                            else c.copy(messages = c.messages.filterNot { it.id == messageId })
                        }
                    } else {
                        val p = runCatching {
                            MuseJson.decodeFromString(SyncMessagePayload.serializer(), rec.payloadJson)
                        }.getOrNull() ?: continue
                        directChats = directChats.map { c ->
                            if (c.id != chatId) c else {
                                val existing = c.messages.firstOrNull { it.id == messageId }
                                val msg = buildSyncedMessage(p, existing)
                                val msgs = if (existing == null) c.messages + msg
                                else c.messages.map { if (it.id == messageId) msg else it }
                                c.copy(messages = msgs.sortedBy { it.createdAtMs })
                            }
                        }
                    }
                }
                MEMORY_BACKUP_KIND -> {
                    val id = rec.recordId.removePrefix("$MEMORY_BACKUP_KIND:")
                    if (rec.deleted) {
                        memoryBackups = memoryBackups.filterNot { it.id == id }
                    } else {
                        val b = runCatching {
                            MuseJson.decodeFromString(MemoryBackupRecord.serializer(), rec.payloadJson)
                        }.getOrNull() ?: continue
                        // Encrypted snapshot only; plaintext never travels.
                        memoryBackups = if (memoryBackups.any { it.id == b.id }) {
                            memoryBackups.map { if (it.id == b.id) b else it }
                        } else {
                            memoryBackups + b
                        }
                    }
                }
                "settings" -> {
                    if (!rec.deleted) {
                        val p = runCatching {
                            MuseJson.decodeFromString(SyncSettingsPayload.serializer(), rec.payloadJson)
                        }.getOrNull() ?: continue
                        settings = settings.copy(
                            darkMode = p.theme,
                            protocolGroupEnabled = p.protocolGroupEnabled,
                            notificationsEnabled = p.notificationsEnabled,
                            quickPrompts = if (p.quickPrompts.isNotEmpty()) p.quickPrompts else settings.quickPrompts,
                        )
                    }
                }
            }
        }
        if (accountOrder.isNotEmpty()) {
            accounts = accounts.sortedBy { accountOrder[it.id] ?: Int.MAX_VALUE }
        }
        val activeAccountId = state.activeAccountId?.takeIf { id -> accounts.any { it.id == id } }
            ?: accounts.firstOrNull()?.id
        val activeGroupId = state.activeGroupId?.takeIf { id -> groups.any { it.id == id } }
        // Retention after apply: over-keep records drop locally and
        // tombstone on the next sync round.
        val (keptBackups, _) = MemoryBackupEngine.prune(
            memoryBackups, settings.memoryBackupKeep,
        )
        return state.copy(
            accounts = accounts, groupChats = groups, settings = settings,
            activeAccountId = activeAccountId, activeGroupId = activeGroupId,
            memoryBackups = keptBackups,
            directChats = directChats,
            activeDirectChatId = activeDirectChatId?.takeIf { id ->
                directChats.any { it.id == id }
            },
        ) to warnings
    }

    // ---------- session crypto ----------

    class SessionCipher(passphrase: String, val salt: ByteArray, val iterations: Int) {
        private val key: ByteArray = BackupCrypto.deriveKeyBytes(passphrase.trim(), salt, iterations)
        fun encryptJson(json: String): ByteArray =
            BackupCrypto.encryptWithKey(json.toByteArray(Charsets.UTF_8), key, salt, iterations, SYNC_FORMAT)
                .toByteArray(Charsets.UTF_8)
        fun decryptToJson(raw: ByteArray): String {
            val env = BackupCrypto.parseEnvelopeHeader(raw)
            require(env.format == SYNC_FORMAT) { "不支持的同步文件格式：${env.format}" }
            require(env.iterations in BackupCrypto.MIN_ITERATIONS..BackupCrypto.MAX_ITERATIONS) {
                "同步文件迭代次数超出安全允许范围"
            }
            return BackupCrypto.decryptWithKey(env, key).toString(Charsets.UTF_8)
        }
    }

    // ---------- WebDAV sync ----------

    /** Upload one shard/manifest with bounded retry (transient WebDAV). */
    private suspend fun putWithRetry(cfg: WebDavConfig, path: String, body: ByteArray) {
        var lastError: Exception? = null
        repeat(3) { attempt ->
            try {
                WebDavSync.syncPut(cfg, path, body)
                return
            } catch (e: Exception) {
                lastError = e
                if (attempt < 2) kotlinx.coroutines.delay(500L * (attempt + 1))
            }
        }
        throw lastError ?: IllegalStateException("WebDAV 上传失败")
    }

    /**
     * One bidirectional sync round. [persist] is called with the merged app
     * state (remote winners applied + updated sync bookkeeping) only after
     * the manifest and every needed shard decrypted successfully; a wrong
     * passphrase therefore changes nothing locally and overwrites nothing
     * remotely. [forceReset] re-keys the remote directory (recovery when
     * the passphrase was changed/lost) and pushes the full local set.
     */
    suspend fun syncViaWebDav(
        state: PersistedAppState,
        cfg: WebDavConfig,
        passphrase: String,
        filesDir: File?,
        forceReset: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
        persist: (PersistedAppState) -> Unit,
    ): SyncResult {
        requireSyncPassphrase(passphrase)
        var sync = ensureDeviceId(state.syncState)
        val payloads = derivePayloads(state, filesDir)
        val (localRecords, stampedSync) = stampLocal(payloads, sync, nowMs, frozenRecordPrefixes(state))
        sync = stampedSync
        val manifestPath = "$SYNC_REMOTE_DIR/$SYNC_MANIFEST_NAME"
        var downloaded = 0L
        var uploaded = 0L

        val remoteManifestRaw = if (forceReset) null else WebDavSync.syncGet(cfg, manifestPath)
        val cipher: SessionCipher
        val remoteManifest: SyncManifest
        if (remoteManifestRaw == null) {
            cipher = SessionCipher(passphrase, BackupCrypto.newSalt(), SYNC_PBKDF2_ITERATIONS)
            remoteManifest = SyncManifest(version = 2, updatedAtMs = 0, entries = emptyList())
        } else {
            downloaded += remoteManifestRaw.size
            val header = BackupCrypto.parseEnvelopeHeader(remoteManifestRaw)
            require(header.format == SYNC_FORMAT) { "远端同步文件格式不支持：${header.format}" }
            val salt = runCatching { Base64.getDecoder().decode(header.salt) }.getOrNull()
                ?: throw IllegalArgumentException("远端同步文件损坏（salt 无效），本地数据未改动")
            cipher = SessionCipher(passphrase, salt, header.iterations)
            // Throws on wrong passphrase: nothing applied, nothing pushed.
            val manifestJson = cipher.decryptToJson(remoteManifestRaw)
            remoteManifest = MuseJson.decodeFromString(SyncManifest.serializer(), manifestJson)
        }

        val localById = localRecords.associateBy { it.recordId }
        val remoteRecords = mutableListOf<SyncRecord>()
        var pulledShards = 0
        for (entry in remoteManifest.entries) {
            val local = localById[entry.recordId]
            if (local != null && local.payloadSha256 == entry.payloadSha256 && local.deleted == entry.deleted) {
                // Identical payload already local; synthesize the remote
                // record from the manifest entry without downloading.
                remoteRecords += SyncRecord(
                    entry.recordId, entry.kind, entry.syncUpdatedAtMs, entry.syncDeviceId,
                    entry.syncSeq, entry.deleted, local.payloadJson, entry.payloadSha256,
                )
                continue
            }
            val raw = WebDavSync.syncGet(cfg, "$SYNC_REMOTE_DIR/shards/${entry.shard}", SYNC_SHARD_MAX_BYTES)
                ?: throw IllegalStateException("远端同步分片缺失（${entry.kind}），已中止且本地未改动")
            downloaded += raw.size
            pulledShards++
            val recJson = cipher.decryptToJson(raw)
            val rec = MuseJson.decodeFromString(SyncRecord.serializer(), recJson)
            require(rec.recordId == entry.recordId) { "远端同步分片与清单不一致，已中止" }
            if (!rec.deleted && rec.payloadJson.isNotEmpty()) {
                require(sha256Hex(rec.payloadJson.toByteArray(Charsets.UTF_8)) == rec.payloadSha256) {
                    "远端同步分片校验失败，已中止且本地未改动"
                }
            }
            remoteRecords += rec
        }

        val outcome = merge(localRecords, remoteRecords, sync, nowMs)
        val (appliedState, applyWarnings) =
            applyRecordsWithWarnings(state, outcome.toApply, filesDir)
        var nextState = appliedState

        // Upload local winners (only changed shards), manifest last.
        if (outcome.toPush.isNotEmpty() || remoteManifestRaw == null) {
            WebDavSync.syncMkcol(cfg, SYNC_REMOTE_DIR)
            WebDavSync.syncMkcol(cfg, "$SYNC_REMOTE_DIR/shards")
        }
        val entrySizes = remoteManifest.entries.associate { it.recordId to it.sizeBytes }.toMutableMap()
        for (rec in outcome.toPush) {
            val body = cipher.encryptJson(canonicalJson(MuseJson.encodeToString(SyncRecord.serializer(), rec)))
            putWithRetry(cfg, "$SYNC_REMOTE_DIR/shards/${shardName(rec.recordId)}", body)
            uploaded += body.size
            entrySizes[rec.recordId] = body.size.toLong()
        }
        val newManifest = SyncManifest(
            version = 2, updatedAtMs = nowMs,
            entries = outcome.winners.values
                .filterNot { it.payloadJson.isEmpty() && !it.deleted && entrySizes[it.recordId] == null }
                .map { rec ->
                    SyncManifestEntry(
                        recordId = rec.recordId, kind = rec.kind, shard = shardName(rec.recordId),
                        syncUpdatedAtMs = rec.syncUpdatedAtMs, syncDeviceId = rec.syncDeviceId,
                        syncSeq = rec.syncSeq, deleted = rec.deleted,
                        payloadSha256 = rec.payloadSha256, sizeBytes = entrySizes[rec.recordId] ?: 0,
                    )
                }.sortedBy { it.recordId },
        )
        val manifestBody = cipher.encryptJson(canonicalJson(MuseJson.encodeToString(SyncManifest.serializer(), newManifest)))
        putWithRetry(cfg, manifestPath, manifestBody)
        uploaded += manifestBody.size

        val summary = "同步完成：上传 ${outcome.toPush.size} 条、下载 $pulledShards 条、" +
            "应用 ${outcome.toApply.size} 条" +
            (if (outcome.conflicts.isNotEmpty()) "、冲突 ${outcome.conflicts.size} 条（副本已保留）" else "") +
            (if (applyWarnings.isNotEmpty()) "；警告：${applyWarnings.joinToString("；")}" else "")
        val newSync = sync.copy(
            lastSyncAtMs = nowMs, lastStatus = "ok", lastError = "", lastSummary = summary,
            known = outcome.winners.mapValues { (_, rec) ->
                SyncKnownEntry(rec.payloadSha256, rec.syncUpdatedAtMs, rec.syncDeviceId, rec.syncSeq, rec.deleted)
            },
            conflicts = (sync.conflicts + outcome.conflicts).takeLast(50),
            log = (sync.log + "${nowMs} $summary ↑${uploaded}B ↓${downloaded}B").takeLast(50),
        )
        nextState = nextState.copy(syncState = newSync)
        persist(nextState)
        return SyncResult(
            pushedShards = outcome.toPush.size, pulledShards = pulledShards,
            appliedRecords = outcome.toApply.size, conflictCount = outcome.conflicts.size,
            uploadedBytes = uploaded, downloadedBytes = downloaded, summary = summary,
        )
    }

    // ---------- manual package export / import ----------

    fun exportPackage(state: PersistedAppState, passphrase: String, filesDir: File?): ByteArray {
        requireSyncPassphrase(passphrase)
        val sync = ensureDeviceId(state.syncState)
        val (records, _) = stampLocal(derivePayloads(state, filesDir), sync, System.currentTimeMillis(), frozenRecordPrefixes(state))
        val pkg = SyncPackage(
            version = 2, exportedAtMs = System.currentTimeMillis(), deviceId = sync.deviceId,
            records = records.filterNot { it.payloadJson.isEmpty() && !it.deleted },
        )
        val cipher = SessionCipher(passphrase, BackupCrypto.newSalt(), SYNC_PBKDF2_ITERATIONS)
        return cipher.encryptJson(canonicalJson(MuseJson.encodeToString(SyncPackage.serializer(), pkg)))
    }

    fun importPackage(
        state: PersistedAppState,
        raw: ByteArray,
        passphrase: String,
        filesDir: File?,
        nowMs: Long = System.currentTimeMillis(),
    ): Pair<PersistedAppState, SyncResult> {
        requireSyncPassphrase(passphrase)
        val header = BackupCrypto.parseEnvelopeHeader(raw)
        require(header.format == SYNC_FORMAT) {
            "这不是增量同步包（.musesync）；旧 .musebackup 请用「导入 .musebackup」"
        }
        val salt = Base64.getDecoder().decode(header.salt)
        val cipher = SessionCipher(passphrase, salt, header.iterations)
        val pkg = MuseJson.decodeFromString(SyncPackage.serializer(), cipher.decryptToJson(raw))
        var sync = ensureDeviceId(state.syncState)
        val (localRecords, stamped) = stampLocal(derivePayloads(state, filesDir), sync, nowMs, frozenRecordPrefixes(state))
        sync = stamped
        val outcome = merge(localRecords, pkg.records, sync, nowMs)
        val (appliedState, applyWarnings) =
            applyRecordsWithWarnings(state, outcome.toApply, filesDir)
        var nextState = appliedState
        val summary = "同步包导入：应用 ${outcome.toApply.size} 条" +
            (if (outcome.conflicts.isNotEmpty()) "、冲突 ${outcome.conflicts.size} 条（副本已保留）" else "") +
            (if (applyWarnings.isNotEmpty()) "；警告：${applyWarnings.joinToString("；")}" else "")
        val newSync = sync.copy(
            lastSyncAtMs = nowMs, lastStatus = "ok", lastError = "", lastSummary = summary,
            known = outcome.winners.mapValues { (_, rec) ->
                SyncKnownEntry(rec.payloadSha256, rec.syncUpdatedAtMs, rec.syncDeviceId, rec.syncSeq, rec.deleted)
            },
            conflicts = (sync.conflicts + outcome.conflicts).takeLast(50),
            log = (sync.log + "$nowMs $summary（手动包）").takeLast(50),
        )
        nextState = nextState.copy(syncState = newSync)
        return nextState to SyncResult(
            pushedShards = 0, pulledShards = pkg.records.size,
            appliedRecords = outcome.toApply.size, conflictCount = outcome.conflicts.size,
            uploadedBytes = 0, downloadedBytes = raw.size.toLong(), summary = summary,
        )
    }
}
