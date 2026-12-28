package org.museswitcher.android.data

/**
 * P1 pure logic, mirrored from src/shared/{p1-media,brief,quota,
 * group-search,model-selector,artifact-sync}.ts (Mac Swift mirrors the
 * same semantics). JVM-testable; no Android dependencies.
 */

// ---- p1-media ----

const val ATTACH_INLINE_MAX_BYTES = 2L * 1024 * 1024
/** Phone-local attachments (1.13.10): count cap retained, but no
 *  per-file or total size cap. The official page/platform may
 *  still reject oversized files; that error is surfaced as-is. */
const val ATTACH_MAX_COUNT = 4
const val ARTIFACT_BODY_MAX_BYTES = 64L * 1024 * 1024

fun classifyAttachmentKind(mimeType: String, name: String? = null): String {
    val mime = mimeType.lowercase()
    if (mime.startsWith("image/")) return "image"
    if (mime.startsWith("video/")) return "video"
    val ext = (name ?: "").lowercase().substringAfterLast('.', "")
    if (ext in setOf("mp4", "mov", "webm", "mkv", "m4v")) return "video"
    if (ext in setOf("png", "jpg", "jpeg", "webp", "gif")) return "image"
    return "file"
}

fun mimeForFileName(name: String): String {
    val ext = name.lowercase().substringAfterLast('.', "")
    return mapOf(
        "png" to "image/png", "jpg" to "image/jpeg", "jpeg" to "image/jpeg",
        "webp" to "image/webp", "gif" to "image/gif", "mp4" to "video/mp4",
        "mov" to "video/quicktime", "webm" to "video/webm",
        "mkv" to "video/x-matroska", "m4v" to "video/x-m4v",
        "mp3" to "audio/mpeg", "wav" to "audio/wav", "pdf" to "application/pdf",
        "txt" to "text/plain", "md" to "text/markdown",
        "json" to "application/json", "zip" to "application/zip",
        "csv" to "text/csv",
    )[ext] ?: "application/octet-stream"
}

fun validateAttachmentSet(atts: List<GroupChatAttachment>): String? {
    if (atts.size > ATTACH_MAX_COUNT) return "单条消息最多附带 $ATTACH_MAX_COUNT 个附件"
    // No size cap for phone-local attachments (see ATTACH_MAX_COUNT).
    return null
}

/**
 * Verify a saved artifact body against sidecar-reported metadata.
 * Explicit error string, or null when size+hash match (absent reported
 * values are not failures).
 */
fun verifyArtifactBody(
    actualSize: Long,
    actualSha256: String,
    reportedSize: Long? = null,
    reportedSha256: String? = null,
): String? {
    if (actualSize <= 0) return "产物文件为空，保存失败"
    if (actualSize > ARTIFACT_BODY_MAX_BYTES) return "产物超过 64MB 上限，未保存"
    if (reportedSize != null && reportedSize > 0 && reportedSize != actualSize) {
        return "产物大小校验失败（报告 ${reportedSize}B，实际 ${actualSize}B）"
    }
    if (!reportedSha256.isNullOrEmpty() && actualSha256.isNotEmpty() &&
        !reportedSha256.equals(actualSha256, ignoreCase = true)
    ) {
        return "产物哈希校验失败，文件可能损坏"
    }
    return null
}

fun artifactKindLabel(kind: String): String = when (kind) {
    "video" -> "视频"
    "image" -> "图片"
    else -> "文件"
}

// ---- brief ----

fun nextBriefVersion(current: GroupBrief?): Int = (current?.version ?: 0) + 1

/** Lines added/changed in [next] relative to [prev] (order preserved). */
fun briefChangedLines(prev: String, next: String): List<String> {
    val prevSet = prev.split("\n").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
    return next.split("\n").map { it.trimEnd() }
        .filter { it.trim().isNotEmpty() && it.trim() !in prevSet }
}

data class BriefDelivery(val segment: String, val version: Int)

/**
 * What to deliver to a member who last acknowledged [ackVersion]:
 * up to date = nothing; one version behind with prevText = changed
 * lines only; otherwise full brief.
 */
fun briefDeliveryFor(brief: GroupBrief?, ackVersion: Int): BriefDelivery {
    if (brief == null || brief.text.isBlank()) return BriefDelivery("", ackVersion)
    if (ackVersion >= brief.version) return BriefDelivery("", brief.version)
    if (ackVersion == brief.version - 1 && brief.prevText != null) {
        val changed = briefChangedLines(brief.prevText, brief.text)
        return if (changed.isNotEmpty()) {
            BriefDelivery(
                "[团队共享简报 v${brief.version} 变更段]\n${changed.joinToString("\n")}",
                brief.version,
            )
        } else {
            BriefDelivery(
                "[团队共享简报 v${brief.version}]（本版仅删减内容，以最新版为准）\n${brief.text}",
                brief.version,
            )
        }
    }
    return BriefDelivery("[团队共享简报 v${brief.version}]\n${brief.text}", brief.version)
}

/** Edit a brief: bumps version, keeps prevText for changed-segment delivery. */
fun editedBrief(
    current: GroupBrief?,
    newText: String,
    updatedBy: String?,
    nowMs: Long,
): GroupBrief = GroupBrief(
    version = nextBriefVersion(current),
    text = newText,
    prevText = current?.text,
    updatedAtMs = nowMs,
    updatedBy = updatedBy,
)

// ---- quota ----

const val QUOTA_DEFAULT_AVOID_THRESHOLD_PERCENT = 90
const val QUOTA_STALE_WARN_MS = 6L * 3600_000
const val QUOTA_STALE_DANGER_MS = 24L * 3600_000

/** Weekly used % from Android QuotaInfo (null = unknown). */
fun quotaUsedPercent(quota: QuotaInfo?): Int? {
    val q = quota ?: return null
    q.usedPercent?.let { return it.coerceIn(0, 100) }
    q.remainingPercent?.let { return (100 - it).coerceIn(0, 100) }
    return null
}

/** True when dispatch should avoid this account (nearly exhausted). */
fun shouldAvoidQuota(account: AccountRecord, thresholdPercent: Int): Boolean {
    val used = quotaUsedPercent(account.quota) ?: return false
    if (used >= 100) return true
    val threshold = thresholdPercent.coerceIn(1, 100)
    return used >= threshold
}

data class QuotaStaleness(val level: String, val ageMs: Long?, val label: String)

fun quotaStaleness(updatedAtMs: Long, nowMs: Long): QuotaStaleness {
    if (updatedAtMs <= 0) return QuotaStaleness("unknown", null, "额度更新时间未知")
    val ageMs = maxOf(0L, nowMs - updatedAtMs)
    val mins = ageMs / 60_000
    val label = when {
        mins < 1 -> "刚刚更新"
        mins < 60 -> "$mins 分钟前更新"
        mins < 24 * 60 -> "${mins / 60} 小时前更新"
        else -> "${mins / 1440} 天前更新"
    }
    return when {
        ageMs > QUOTA_STALE_DANGER_MS ->
            QuotaStaleness("very_stale", ageMs, "$label（数据可能已过期）")
        ageMs > QUOTA_STALE_WARN_MS ->
            QuotaStaleness("stale", ageMs, "$label（偏旧）")
        else -> QuotaStaleness("fresh", ageMs, label)
    }
}

// ---- group search / export / archive ----

data class GroupSearchHit(
    val groupId: String,
    val groupName: String,
    val messageId: String,
    val senderName: String,
    val createdAtMs: Long,
    val snippet: String,
)

fun searchGroupMessages(
    groups: List<GroupChatRecord>,
    query: String,
    limit: Int = 100,
): List<GroupSearchHit> {
    val q = query.trim().lowercase()
    if (q.isEmpty()) return emptyList()
    val hits = mutableListOf<GroupSearchHit>()
    for (g in groups) {
        for (m in g.messages) {
            val hay = "${m.senderName}\n${m.content}".lowercase()
            val idx = hay.indexOf(q)
            if (idx < 0) continue
            val start = maxOf(0, idx - 40)
            val flat = m.content.replace(Regex("\\s+"), " ")
            hits += GroupSearchHit(
                groupId = g.id, groupName = g.name, messageId = m.id,
                senderName = m.senderName, createdAtMs = m.createdAtMs,
                snippet = flat.substring(start.coerceAtMost(flat.length))
                    .take(140),
            )
            if (hits.size >= limit) return hits
        }
    }
    return hits.sortedByDescending { it.createdAtMs }
}

private fun jsonEscape(s: String): String = buildString {
    append('"')
    for (ch in s) {
        when (ch) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (ch.code < 0x20) append("\\u%04x".format(ch.code)) else append(ch)
        }
    }
    append('"')
}

private fun jsonStrOrNull(s: String?): String = s?.let { jsonEscape(it) } ?: "null"

/** Exports never include inline data URLs, local paths, or credentials. */
fun exportGroupJson(group: GroupChatRecord, exportedAtMs: Long): String {
    val sb = StringBuilder()
    sb.append("{\n  \"format\": \"muse-switcher-group-export-v1\",\n")
    sb.append("  \"exportedAtMs\": $exportedAtMs,\n")
    sb.append("  \"group\": {\"id\": ${jsonEscape(group.id)}, \"name\": ${jsonEscape(group.name)}, ")
    sb.append("\"createdAtMs\": ${group.createdAtMs}, \"workflowMode\": ${jsonEscape(group.workflowMode)}, ")
    sb.append(
        "\"brief\": " + (group.brief?.let {
            "{\"version\": ${it.version}, \"text\": ${jsonEscape(it.text)}, " +
                "\"updatedAtMs\": ${it.updatedAtMs}}"
        } ?: "null") + "},\n",
    )
    sb.append("  \"messages\": [\n")
    group.messages.forEachIndexed { i, m ->
        sb.append("    {\"id\": ${jsonEscape(m.id)}, \"role\": ${jsonEscape(m.role)}, ")
        sb.append("\"senderName\": ${jsonEscape(m.senderName)}, ")
        sb.append("\"content\": ${jsonEscape(m.content)}, \"createdAtMs\": ${m.createdAtMs}, ")
        sb.append("\"status\": ${jsonEscape(m.status)}, \"channel\": ${jsonStrOrNull(m.channel)}, ")
        sb.append("\"model\": ${jsonStrOrNull(m.model)}, \"error\": ${jsonStrOrNull(m.error)}, ")
        sb.append("\"attachments\": [")
        sb.append((m.attachments ?: emptyList()).joinToString(", ") { a ->
            "{\"id\": ${jsonEscape(a.id)}, \"kind\": ${jsonEscape(a.effectiveKind)}, " +
                "\"name\": ${jsonStrOrNull(a.name)}, \"mimeType\": ${jsonEscape(a.mimeType)}, " +
                "\"sizeBytes\": ${a.sizeBytes ?: "null"}, \"sha256\": ${jsonStrOrNull(a.sha256)}}"
        })
        sb.append("], \"artifacts\": [")
        sb.append((m.artifacts ?: emptyList()).joinToString(", ") { a ->
            "{\"id\": ${jsonEscape(a.id)}, \"kind\": ${jsonEscape(a.kind)}, " +
                "\"name\": ${jsonStrOrNull(a.name)}, \"mimeType\": ${jsonStrOrNull(a.mimeType)}, " +
                "\"sizeBytes\": ${a.sizeBytes ?: "null"}, \"sha256\": ${jsonStrOrNull(a.sha256)}, " +
                "\"saveError\": ${jsonStrOrNull(a.saveError)}, \"createdAtMs\": ${a.createdAtMs}}"
        })
        sb.append("]}")
        if (i < group.messages.size - 1) sb.append(",")
        sb.append("\n")
    }
    sb.append("  ]\n}")
    return sb.toString()
}

fun exportGroupMarkdown(group: GroupChatRecord): String {
    val lines = mutableListOf("# ${group.name}", "")
    group.brief?.takeIf { it.text.isNotBlank() }?.let { brief ->
        lines += "> 团队共享简报 v${brief.version}"
        lines += ">"
        lines += "> " + brief.text.replace("\n", "\n> ")
        lines += ""
    }
    for (m in group.messages) {
        val time = java.time.Instant.ofEpochMilli(m.createdAtMs).toString()
        lines += "## ${m.senderName} · $time" + (m.model?.let { " · $it" } ?: "")
        lines += ""
        if (m.content.isNotEmpty()) {
            lines += m.content
            lines += ""
        }
        for (a in m.attachments ?: emptyList()) {
            lines += "- 附件：${a.name ?: a.effectiveKind}（${a.mimeType}，${a.sizeBytes ?: "?"}B）"
        }
        for (a in m.artifacts ?: emptyList()) {
            lines += "- 产物：${a.name ?: a.kind}（${a.mimeType ?: a.kind}，${a.sizeBytes ?: "?"}B" +
                (a.saveError?.let { "，失败：$it" } ?: "") + "）"
        }
        if (!m.error.isNullOrEmpty()) {
            lines += "> 错误：${m.error}"
            lines += ""
        }
    }
    return lines.joinToString("\n")
}

/**
 * Retention: pruned only when BOTH older than keepDays AND beyond the
 * newest keepCount (safer of the two). <=0 disables that rule.
 */
fun prunePlan(
    messages: List<GroupChatMessage>,
    keepDays: Int,
    keepCount: Int,
    nowMs: Long,
): Pair<List<String>, List<String>> {
    val sorted = messages.sortedBy { it.createdAtMs }
    val cutoff = if (keepDays > 0) nowMs - keepDays.toLong() * 24 * 3600_000 else Long.MIN_VALUE
    val keepFromIndex = if (keepCount > 0) maxOf(0, sorted.size - keepCount) else 0
    val keepIds = mutableListOf<String>()
    val pruneIds = mutableListOf<String>()
    sorted.forEachIndexed { i, m ->
        val oldEnough = keepDays > 0 && m.createdAtMs < cutoff
        val beyondCount = keepCount > 0 && i < keepFromIndex
        val prune = when {
            keepDays > 0 && keepCount > 0 -> oldEnough && beyondCount
            keepDays > 0 -> oldEnough
            keepCount > 0 -> beyondCount
            else -> false
        }
        (if (prune) pruneIds else keepIds) += m.id
    }
    return keepIds to pruneIds
}

// ---- model selector ----

const val MUSE_DEFAULT_MODEL_LABEL = "默认模型"

data class EffectiveModel(val model: String, val selectable: Boolean, val note: String)

/**
 * Muse protocol has no model field, so Muse accounts always resolve to
 * the default model, never faked. kind: "muse" | "api" | "cli".
 */
fun resolveEffectiveModel(
    kind: String,
    chosen: String? = null,
    configModel: String? = null,
    cliArgs: List<String> = emptyList(),
): EffectiveModel {
    val chosenClean = (chosen ?: "").trim()
    val config = (configModel ?: "").trim()
    return when (kind) {
        "muse" -> EffectiveModel(MUSE_DEFAULT_MODEL_LABEL, false, "协议通道不支持指定模型")
        "api" -> EffectiveModel(chosenClean.ifEmpty { config }, true, "")
        else -> {
            val hasPlaceholder = cliArgs.any { it.contains("{model}") }
            if (!hasPlaceholder) {
                EffectiveModel(
                    config.ifEmpty { "CLI 配置模型" }, false,
                    "CLI 参数无 {model} 占位，实际模型为配置值",
                )
            } else {
                EffectiveModel(chosenClean.ifEmpty { config }, true, "")
            }
        }
    }
}

/** Parse an OpenAI-compatible /models response body into sorted ids. */
fun parseModelsResponse(jsonText: String): List<String> {
    val root = runCatching { MuseJson.parseToJsonElement(jsonText) }.getOrNull()
        as? kotlinx.serialization.json.JsonObject ?: return emptyList()
    val data = root["data"] as? kotlinx.serialization.json.JsonArray ?: return emptyList()
    val ids = data.mapNotNull { el ->
        ((el as? kotlinx.serialization.json.JsonObject)?.get("id")
            as? kotlinx.serialization.json.JsonPrimitive)
            ?.takeIf { it.isString }?.content?.takeIf { it.isNotEmpty() }
    }
    return ids.distinct().sorted()
}

fun modelsEndpoint(baseUrl: String): String {
    val clean = baseUrl.trim().trimEnd('/')
    return when {
        clean.endsWith("/chat/completions") ->
            clean.removeSuffix("/chat/completions") + "/models"
        clean.endsWith("/models") -> clean
        else -> clean + "/models"
    }
}

fun chatCompletionsEndpoint(baseUrl: String): String {
    val clean = baseUrl.trim().trimEnd('/')
    return if (clean.endsWith("/chat/completions")) clean else "$clean/chat/completions"
}

// ---- artifact chunk sync ----

const val ARTIFACT_CHUNK_BYTES = 512 * 1024
const val ARTIFACT_SYNC_DEFAULT_MAX_FILE_BYTES = 25L * 1024 * 1024
const val ARTIFACT_SYNC_DEFAULT_MAX_TOTAL_BYTES = 200L * 1024 * 1024

data class ArtifactChunkPlan(
    val sha256: String,
    val sizeBytes: Long,
    val chunkCount: Int,
    val chunkBytes: Int,
)

fun planArtifactChunks(sha256: String, sizeBytes: Long): ArtifactChunkPlan {
    val chunkCount = maxOf(1, ((sizeBytes + ARTIFACT_CHUNK_BYTES - 1) / ARTIFACT_CHUNK_BYTES).toInt())
    return ArtifactChunkPlan(sha256, sizeBytes, chunkCount, ARTIFACT_CHUNK_BYTES)
}

fun artifactChunkRecordId(sha256: String, index: Int): String =
    "artifactChunk:$sha256:$index"

fun parseArtifactChunkRecordId(recordId: String): Pair<String, Int>? {
    val parts = recordId.split(":")
    if (parts.size != 3 || parts[0] != "artifactChunk" || parts[1].isEmpty()) return null
    val index = parts[2].toIntOrNull() ?: return null
    if (index < 0) return null
    return parts[1] to index
}

data class ArtifactBodyRef(val sha256: String, val sizeBytes: Long)

/** Select bodies to sync under caps, deduped by sha256, stable order. */
fun selectArtifactBodies(
    bodies: List<ArtifactBodyRef>,
    maxFileBytes: Long,
    maxTotalBytes: Long,
): Pair<List<ArtifactBodyRef>, List<Pair<String, String>>> {
    val seen = mutableSetOf<String>()
    val selected = mutableListOf<ArtifactBodyRef>()
    val skipped = mutableListOf<Pair<String, String>>()
    var total = 0L
    for (b in bodies) {
        if (b.sha256.isEmpty() || !seen.add(b.sha256)) continue
        when {
            b.sizeBytes <= 0 -> skipped += b.sha256 to "empty"
            b.sizeBytes > maxFileBytes -> skipped += b.sha256 to "over-file-cap"
            total + b.sizeBytes > maxTotalBytes -> skipped += b.sha256 to "over-total-cap"
            else -> {
                total += b.sizeBytes
                selected += b
            }
        }
    }
    return selected to skipped
}

data class ChunkMetaRef(val index: Int, val sizeBytes: Long, val chunkCount: Int)

/** Metadata consistency check; null = consistent. */
fun verifyChunkSet(
    sha256: String,
    sizeBytes: Long,
    chunkCount: Int,
    chunks: List<ChunkMetaRef>,
    reassembledSha256: String? = null,
): String? {
    if (chunkCount <= 0) return "产物分片数无效"
    val byIndex = mutableMapOf<Int, ChunkMetaRef>()
    for (c in chunks) {
        if (c.chunkCount != chunkCount) return "产物分片元数据不一致（chunkCount）"
        if (c.index < 0 || c.index >= chunkCount) return "产物分片序号越界"
        byIndex[c.index] = c
    }
    if (byIndex.size != chunkCount) return "产物分片不完整（${byIndex.size}/$chunkCount）"
    // ChunkMetaRef.sizeBytes is the actual chunk byte count here.
    if (byIndex.values.sumOf { it.sizeBytes } != sizeBytes) {
        return "产物分片大小与元数据不一致"
    }
    if (!reassembledSha256.isNullOrEmpty() &&
        !reassembledSha256.equals(sha256, ignoreCase = true)
    ) {
        return "产物重组后哈希校验失败"
    }
    return null
}
