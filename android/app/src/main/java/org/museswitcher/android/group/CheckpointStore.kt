package org.museswitcher.android.group

import kotlinx.serialization.Serializable
import org.museswitcher.android.data.MuseJson
import java.io.File
import java.security.MessageDigest

/**
 * Submitted-unconfirmed checkpoint persistence for crash reconciliation
 * (Mac parity: macos/Sources/ProtocolChannel.swift writeProtocolCheckpoint).
 *
 * Files live in the app-private filesDir/protocol-checkpoints/ (Android
 * sandbox = 0600-equivalent; owner-only flags are also set explicitly).
 * Contents are ids + prompt SHA-256 only — never credentials, never
 * message text.
 */
class CheckpointStore(private val baseDir: File) {

    @Serializable
    data class CheckpointRecord(
        val msgId: String,
        val groupId: String,
        val accountId: String,
        val title: String,
        val nodeId: String? = null,
        val sessionId: String? = null,
        val promptSha256: String = "",
        val state: String = "submitted-unconfirmed",
        val submittedAtMs: Long = 0L,
    )

    private fun dir(): File = File(baseDir, "protocol-checkpoints").apply {
        if (!exists()) mkdirs()
        setReadable(false, false); setReadable(true, true)
        setWritable(false, false); setWritable(true, true)
        setExecutable(false, false); setExecutable(true, true)
    }

    private fun fileFor(msgId: String): File {
        val safe = msgId.replace(Regex("[^A-Za-z0-9_-]"), "_")
        return File(dir(), "$safe.json")
    }

    fun write(
        msgId: String,
        groupId: String,
        accountId: String,
        title: String,
        nodeId: String?,
        sessionId: String?,
        prompt: String,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        val record = CheckpointRecord(
            msgId = msgId,
            groupId = groupId,
            accountId = accountId,
            title = title,
            nodeId = nodeId,
            sessionId = sessionId,
            promptSha256 = sha256Hex(prompt),
            submittedAtMs = nowMs,
        )
        val target = fileFor(msgId)
        val tmp = File(dir(), "${target.name}.tmp")
        tmp.writeText(
            MuseJson.encodeToString(CheckpointRecord.serializer(), record),
            Charsets.UTF_8,
        )
        tmp.setReadable(false, false); tmp.setReadable(true, true)
        tmp.setWritable(false, false); tmp.setWritable(true, true)
        if (!tmp.renameTo(target)) {
            target.writeText(tmp.readText(Charsets.UTF_8), Charsets.UTF_8)
            tmp.delete()
        }
        target.setReadable(false, false); target.setReadable(true, true)
        target.setWritable(false, false); target.setWritable(true, true)
    }

    fun delete(msgId: String) {
        runCatching { fileFor(msgId).delete() }
    }

    fun list(): List<CheckpointRecord> {
        val files = dir().listFiles { f -> f.isFile && f.name.endsWith(".json") }
            ?: return emptyList()
        return files.mapNotNull { f ->
            runCatching {
                MuseJson.decodeFromString(
                    CheckpointRecord.serializer(),
                    f.readText(Charsets.UTF_8),
                )
            }.getOrNull()
        }.sortedBy { it.submittedAtMs }
    }

    companion object {
        fun sha256Hex(text: String): String =
            MessageDigest.getInstance("SHA-256")
                .digest(text.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }

        fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256")
                .digest(bytes)
                .joinToString("") { "%02x".format(it) }

        /** Streaming hash for large attachments (never loads the
         *  whole file into memory). */
        fun sha256Hex(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    digest.update(buffer, 0, n)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
