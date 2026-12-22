package org.museswitcher.android.group

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import org.museswitcher.android.data.GroupArtifact
import org.museswitcher.android.data.verifyArtifactBody
import java.io.File
import java.util.UUID

/**
 * Move sidecar-saved media into filesDir/artifacts with size+sha256
 * verification (Mac ProtocolChannel.storeArtifacts parity). Failures
 * become explicit saveError records, never silent drops. Raw URLs are
 * never stored (they may carry media grant tokens).
 */
object ArtifactStore {

    fun restrictDir(dir: File) {
        runCatching {
            dir.setReadable(false, false); dir.setReadable(true, true)
            dir.setWritable(false, false); dir.setWritable(true, true)
            dir.setExecutable(false, false); dir.setExecutable(true, true)
        }
    }

    fun restrictFile(file: File) {
        runCatching {
            file.setReadable(false, false); file.setReadable(true, true)
            file.setWritable(false, false); file.setWritable(true, true)
            file.setExecutable(false, false)
        }
    }

fun store(
    filesDir: File,
    msgId: String,
    media: List<JsonObject>,
    nowMs: Long,
): List<GroupArtifact> {
    if (media.isEmpty()) return emptyList()
    val artifactsDir = File(filesDir, "artifacts").apply { mkdirs() }
    restrictDir(artifactsDir)
    val out = mutableListOf<GroupArtifact>()
    for (item in media.take(4)) {
        val kind = item["kind"]?.jsonPrimitive?.contentOrNull ?: "image"
        val mime = item["mime_type"]?.jsonPrimitive?.contentOrNull
        val name = item["name"]?.jsonPrimitive?.contentOrNull
        val reportedSize = item["size_bytes_reported"]?.jsonPrimitive?.longOrNull
        val reportedSha = item["sha256"]?.jsonPrimitive?.contentOrNull
        val savedPath = item["saved_path"]?.jsonPrimitive?.contentOrNull
        val sidecarError = item["save_error"]?.jsonPrimitive?.contentOrNull
        if (savedPath.isNullOrEmpty() || !File(savedPath).isFile) {
            // Explicit failure record (Mac parity): never drop silently.
            out.add(
                GroupArtifact(
                    id = "art_" + UUID.randomUUID().toString().take(8),
                    kind = kind, url = null, localPath = null, dataUrl = null,
                    mimeType = mime, sizeBytes = reportedSize,
                    sha256 = reportedSha, createdAtMs = nowMs,
                    name = name,
                    saveError = sidecarError?.takeIf { it.isNotBlank() }
                        ?: "产物取回失败（sidecar 未落盘）",
                ),
            )
            continue
        }
        val src = File(savedPath)
        val ext = (name?.substringAfterLast('.', "")?.takeIf { it.isNotEmpty() }
            ?: src.extension.ifEmpty { "bin" })
            .replace(Regex("[^A-Za-z0-9]"), "")
            .ifEmpty { "bin" }
        val dest = File(artifactsDir, "$msgId-${out.size}.$ext")
        val moved = runCatching {
            if (dest.exists()) dest.delete()
            if (!src.renameTo(dest)) {
                src.copyTo(dest, overwrite = true)
                src.delete()
            }
            restrictFile(dest)
            true
        }.getOrDefault(false)
        if (!moved) {
            out.add(
                GroupArtifact(
                    id = "art_" + UUID.randomUUID().toString().take(8),
                    kind = kind, url = null, localPath = null, dataUrl = null,
                    mimeType = mime, sizeBytes = reportedSize,
                    sha256 = reportedSha, createdAtMs = nowMs,
                    name = name, saveError = "产物落盘失败（移动文件出错）",
                ),
            )
            continue
        }
        val bytes = runCatching { dest.readBytes() }.getOrNull()
        val sha = bytes?.let { CheckpointStore.sha256Hex(it) } ?: reportedSha
        val saveError = if (bytes == null) {
            "产物落盘后无法读取"
        } else {
            verifyArtifactBody(
                actualSize = bytes.size.toLong(),
                actualSha256 = sha ?: "",
                reportedSize = reportedSize,
                reportedSha256 = reportedSha,
            )
        }
        var dataUrl: String? = null
        if (saveError == null && bytes != null && bytes.size <= 1_500_000 &&
            (mime ?: "").startsWith("image/")
        ) {
            dataUrl = "data:${mime ?: "image/png"};base64," +
                java.util.Base64.getEncoder().encodeToString(bytes)
        }
        out.add(
            GroupArtifact(
                id = "art_" + UUID.randomUUID().toString().take(8),
                kind = kind,
                url = null,
                localPath = if (saveError == null) dest.absolutePath else null,
                dataUrl = dataUrl,
                mimeType = mime,
                sizeBytes = bytes?.size?.toLong() ?: reportedSize,
                sha256 = sha,
                createdAtMs = nowMs,
                name = name,
                saveError = saveError,
            ),
        )
    }
    // Cap artifact storage: keep newest 200 files (Mac parity).
    runCatching {
        val files = artifactsDir.listFiles()?.filter { it.isFile }
            ?.sortedByDescending { it.lastModified() }.orEmpty()
        files.drop(200).forEach { it.delete() }
    }
    return out
}

}
