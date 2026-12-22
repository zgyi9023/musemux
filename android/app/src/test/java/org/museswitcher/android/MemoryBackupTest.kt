package org.museswitcher.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.museswitcher.android.data.AccountRecord
import org.museswitcher.android.data.AppSettings
import org.museswitcher.android.data.MemoryBackupCrypto
import org.museswitcher.android.data.MemoryBackupEngine
import org.museswitcher.android.data.MemoryBackupRecord
import org.museswitcher.android.data.MemorySnapshot
import org.museswitcher.android.data.MuseJson
import org.museswitcher.android.data.PersistedAppState
import org.museswitcher.android.data.SyncEngine
import org.museswitcher.android.data.SyncRecord
import org.museswitcher.android.data.SyncState

/**
 * Memory-backup acceptance (JVM): snapshot format/integrity, part
 * reassembly, credential redaction, encryption with no plaintext at
 * rest, retention pruning, schedule catch-up, restore chunking, quiz
 * judging, sync record round-trip + tombstone, old-config defaults.
 */
class MemoryBackupTest {
    private val pass = "test-passphrase-123"
    private val secretMarker = "绝密记忆标记XYZ"

    private fun sampleSections(): Map<String, String> = mapOf(
        "MEMORY" to "用户在做 示例项目 项目，$secretMarker。\n偏好直接实用的回复。",
        "USER" to "名字 zhang，时区 Asia/Shanghai。",
        "IDENTITY" to "名字 Muse。",
        "SOUL" to MemorySnapshot.EMPTY_SECTION,
        "TOPICS" to "## example-project\n示例项目包名固定。",
        "PEOPLE" to MemorySnapshot.EMPTY_SECTION,
        "GROUPS" to MemorySnapshot.EMPTY_SECTION,
        "GOALS" to "把 示例项目 做到可收费。",
        "NOTES" to MemorySnapshot.EMPTY_SECTION,
    )

    @Test
    fun snapshotBuildParseRoundTrip() {
        val text = MemorySnapshot.build(sampleSections())
        val parsed = MemorySnapshot.parse(text)
        assertEquals(sampleSections()["MEMORY"], parsed.sections["MEMORY"])
        assertEquals(5, parsed.sectionCount)
        assertEquals(
            MemorySnapshot.hashSections(sampleSections()), parsed.sha256,
        )
        // Preview is desensitized: names + counts only.
        val preview = parsed.preview()
        assertEquals(9, preview.size)
        assertEquals(0, preview.first { it.first == "SOUL" }.second)
        assertTrue(preview.first { it.first == "MEMORY" }.second > 0)
    }

    @Test
    fun snapshotHashTamperRejected() {
        val text = MemorySnapshot.build(sampleSections())
            .replace(secretMarker, "被改动的内容")
        try {
            MemorySnapshot.parse(text)
            fail("tampered snapshot must be rejected")
        } catch (e: IllegalArgumentException) {
            assertFalse(e.message.orEmpty().contains(secretMarker))
        }
    }

    @Test
    fun snapshotMissingEndRejected() {
        val text = MemorySnapshot.build(sampleSections())
            .substringBefore("<<<END-SNAPSHOT")
        try {
            MemorySnapshot.parse(text)
            fail("incomplete snapshot must be rejected")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test
    fun partsReassembleOutOfOrderAndDuplicates() {
        val text = MemorySnapshot.build(sampleSections())
        val third = text.length / 3
        val chunks = listOf(
            text.substring(0, third),
            text.substring(third, third * 2),
            text.substring(third * 2),
        )
        val replies = listOf(
            "<<<SNAPSHOT-PART 3/3>>>\n" + chunks[2],
            "<<<SNAPSHOT-PART 1/3>>>\n" + chunks[0],
            "<<<SNAPSHOT-PART 2/3>>>\n" + chunks[1],
            "<<<SNAPSHOT-PART 1/3>>>\n" + chunks[0], // duplicate, identical
        )
        assertEquals(text, MemorySnapshot.reassemble(replies))
        assertTrue(MemorySnapshot.isComplete(replies))
    }

    @Test
    fun partsIncompleteOrConflictingRejected() {
        val text = MemorySnapshot.build(sampleSections())
        val half = text.length / 2
        val incomplete = listOf("<<<SNAPSHOT-PART 1/2>>>\n" + text.substring(0, half))
        try {
            MemorySnapshot.reassemble(incomplete)
            fail("missing part must be rejected")
        } catch (_: IllegalArgumentException) {
        }
        val conflicting = listOf(
            "<<<SNAPSHOT-PART 1/2>>>\nAAA",
            "<<<SNAPSHOT-PART 1/2>>>\nBBB",
            "<<<SNAPSHOT-PART 2/2>>>\nCCC",
        )
        try {
            MemorySnapshot.reassemble(conflicting)
            fail("conflicting duplicate must be rejected")
        } catch (_: IllegalArgumentException) {
        }
        assertFalse(MemorySnapshot.isComplete(incomplete))
    }

    @Test
    fun credentialRedaction() {
        val sections = sampleSections() + (
            "NOTES" to "password: hunter2secret\n" +
                "链接 https://example.com/x?token=abc123def&ok=1\n" +
                "普通 token 额度说明保留"
            )
        val redacted = MemorySnapshot.redactCredentials(sections)
        val notes = redacted.getValue("NOTES")
        assertFalse(notes.contains("hunter2secret"))
        assertFalse(notes.contains("abc123def"))
        assertTrue(notes.contains(MemorySnapshot.REDACTED))
        assertTrue(notes.contains("普通 token 额度说明保留"))
    }

    @Test
    fun encryptionRoundTripAndNoPlaintextAtRest() {
        val text = MemorySnapshot.build(sampleSections())
        val record = MemoryBackupCrypto.encryptSnapshot(
            id = "b1", accountId = "acc1", accountAlias = "成员A",
            deviceId = "android-test", createdAtMs = 1000L,
            snapshotText = text, passphrase = pass,
        )
        assertEquals(1, record.formatVersion)
        assertEquals(5, record.sectionCount)
        assertEquals(text.toByteArray(Charsets.UTF_8).size.toLong(), record.sizeBytes)
        assertFalse(record.encryptedSnapshot.contains(secretMarker))

        val decrypted = MemoryBackupCrypto.decryptSnapshot(record, pass)
        assertEquals(text, decrypted)

        // Persisted state JSON must contain neither plaintext nor passphrase.
        val state = PersistedAppState(memoryBackups = listOf(record))
        val json = MuseJson.encodeToString(PersistedAppState.serializer(), state)
        assertFalse(json.contains(secretMarker))
        assertFalse(json.contains(pass))
        assertFalse(json.contains("示例项目 项目"))

        try {
            MemoryBackupCrypto.decryptSnapshot(record, "wrong-passphrase-456")
            fail("wrong passphrase must fail")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test
    fun retentionPrunesOldestPerAccount() {
        fun rec(id: String, acc: String, at: Long) = MemoryBackupRecord(
            id = id, accountId = acc, createdAtMs = at,
        )
        val backups = listOf(
            rec("a1", "accA", 100), rec("a2", "accA", 200), rec("a3", "accA", 300),
            rec("b1", "accB", 100),
        )
        val (kept, removed) = MemoryBackupEngine.prune(backups, keep = 2)
        assertEquals(setOf("a3", "a2", "b1"), kept.map { it.id }.toSet())
        assertEquals(listOf("a1"), removed.map { it.id })
    }

    @Test
    fun scheduleDueAndCatchUp() {
        val now = 10L * 24 * 3600 * 1000
        fun acc(id: String, last: Long, enabled: Boolean = true, auth: String = "ok") =
            AccountRecord(
                id = id, alias = id, authState = auth,
                memoryBackupEnabled = enabled, lastMemoryBackupAtMs = last,
            )
        val state = PersistedAppState(
            settings = AppSettings(memoryBackupInterval = "daily"),
            accounts = listOf(
                acc("never", 0),
                acc("overdue", now - 25L * 3600 * 1000),
                acc("fresh", now - 3600 * 1000),
                acc("disabled", 0, enabled = false),
                acc("loggedOut", 0, auth = "logged_out"),
                acc("running", 0),
            ),
        )
        val due = MemoryBackupEngine.dueAccounts(state, now, setOf("running"))
        assertEquals(listOf("never", "overdue"), due.map { it.id })

        val off = state.copy(
            settings = AppSettings(memoryBackupInterval = "off"),
        )
        assertTrue(MemoryBackupEngine.dueAccounts(off, now).isEmpty())
        assertEquals(6L * 3600 * 1000, MemoryBackupEngine.intervalMs("6h"))
        assertEquals(7L * 24 * 3600 * 1000, MemoryBackupEngine.intervalMs("weekly"))
        assertEquals(null, MemoryBackupEngine.intervalMs("off"))
    }

    @Test
    fun restoreChunksBoundedAndReassemble() {
        val longSection = (1..2000).joinToString("\n") { "第 $it 行记忆内容，包含 示例项目 与额度。" }
        val text = MemorySnapshot.build(sampleSections() + ("MEMORY" to longSection))
        val chunks = MemorySnapshot.chunkText(text, 6000)
        assertTrue(chunks.size > 1)
        assertTrue(chunks.all { it.length <= 6000 })
        assertEquals(text, chunks.joinToString(""))

        val prompts = MemoryBackupEngine.restorePrompts(text, "merge")
        assertEquals(chunks.size, prompts.size)
        assertTrue(prompts.last().contains("<<<RESTORE-DONE>>>"))
        assertTrue(prompts.last().contains("合并模式"))
        val overwrite = MemoryBackupEngine.restorePrompts(text, "overwrite")
        assertTrue(overwrite.last().contains("覆盖模式"))
    }

    @Test
    fun quizKeywordsAndJudging() {
        val keywords = MemorySnapshot.quizKeywords(sampleSections())
        assertEquals(3, keywords.size)
        val fullReply = keywords.joinToString("；") { "记得 $it 相关内容" }
        val (verdict, hits) = MemorySnapshot.judgeQuiz(keywords, fullReply)
        assertEquals(MemorySnapshot.QuizVerdict.SUCCESS, verdict)
        assertEquals(3, hits)
        val (partial, _) = MemorySnapshot.judgeQuiz(keywords, "只记得 ${keywords[0]}")
        assertEquals(MemorySnapshot.QuizVerdict.PARTIAL, partial)
        val (failed, _) = MemorySnapshot.judgeQuiz(keywords, "完全不记得")
        assertEquals(MemorySnapshot.QuizVerdict.FAILED, failed)
        val (skipped, _) = MemorySnapshot.judgeQuiz(emptyList(), "x")
        assertEquals(MemorySnapshot.QuizVerdict.SKIPPED, skipped)
    }

    @Test
    fun backupPromptTemplateIsFixed() {
        val prompt = MemoryBackupEngine.backupPrompt()
        assertTrue(prompt.contains(MemorySnapshot.START_MARKER))
        for (name in MemorySnapshot.SECTION_NAMES) {
            assertTrue(prompt.contains("<<<SECTION:$name>>>"))
        }
        assertTrue(prompt.contains("~/MEMORY.md"))
        assertTrue(prompt.contains("~/memory/topics/"))
        assertTrue(prompt.contains(MemorySnapshot.REDACTED))
        assertTrue(prompt.contains("<<<SNAPSHOT-PART 1/n>>>"))
        assertTrue(
            MemoryBackupEngine.backupContinuePrompt(2, 3)
                .contains("<<<SNAPSHOT-PART 2/3>>>"),
        )
    }

    @Test
    fun syncDeriveApplyAndTombstone() {
        val text = MemorySnapshot.build(sampleSections())
        val record = MemoryBackupCrypto.encryptSnapshot(
            id = "b1", accountId = "acc1", accountAlias = "成员A",
            deviceId = "android-test", createdAtMs = 1000L,
            snapshotText = text, passphrase = pass,
        )
        val state = PersistedAppState(
            accounts = listOf(AccountRecord(id = "acc1", alias = "成员A")),
            memoryBackups = listOf(record),
            syncState = SyncState(deviceId = "android-test"),
        )
        val payloads = SyncEngine.derivePayloads(state, null)
        val (kind, payloadJson) = payloads.getValue("memoryBackup:b1")
        assertEquals("memoryBackup", kind)
        assertFalse(payloadJson.contains(secretMarker))
        // Spec field names present.
        for (field in listOf(
            "\"id\"", "\"accountId\"", "\"accountAlias\"", "\"createdAtMs\"",
            "\"deviceId\"", "\"sectionCount\"", "\"sizeBytes\"", "\"sha256\"",
            "\"encryptedSnapshot\"", "\"kdfSalt\"", "\"formatVersion\"",
        )) {
            assertTrue("missing $field", payloadJson.contains(field))
        }

        // Apply to a fresh device state.
        val incoming = SyncRecord(
            recordId = "memoryBackup:b1", kind = "memoryBackup",
            syncUpdatedAtMs = 2000, syncDeviceId = "mac-test", syncSeq = 1,
            payloadJson = payloadJson,
            payloadSha256 = SyncEngine.sha256Hex(payloadJson.toByteArray(Charsets.UTF_8)),
        )
        val applied = SyncEngine.applyRecords(PersistedAppState(), listOf(incoming), null)
        assertEquals(listOf("b1"), applied.memoryBackups.map { it.id })
        // Cross-device restore: same passphrase decrypts.
        assertEquals(
            text,
            MemoryBackupCrypto.decryptSnapshot(applied.memoryBackups.single(), pass),
        )

        // Tombstone removes it.
        val tombstone = incoming.copy(deleted = true, payloadJson = "", payloadSha256 = "")
        val afterDelete = SyncEngine.applyRecords(applied, listOf(tombstone), null)
        assertTrue(afterDelete.memoryBackups.isEmpty())

        // Vanished local record stamps as tombstone (prune/delete propagation).
        val known = SyncState(
            deviceId = "android-test",
            known = mapOf(
                "memoryBackup:b1" to org.museswitcher.android.data.SyncKnownEntry(
                    payloadSha256 = incoming.payloadSha256,
                    syncUpdatedAtMs = 2000, syncDeviceId = "android-test", syncSeq = 1,
                ),
            ),
        )
        val (records, _) = SyncEngine.stampLocal(
            SyncEngine.derivePayloads(PersistedAppState(), null), known, 3000,
        )
        val stamped = records.first { it.recordId == "memoryBackup:b1" }
        assertTrue(stamped.deleted)
        assertEquals("memoryBackup", stamped.kind)
    }

    @Test
    fun oldConfigDecodesWithDefaults() {
        val oldJson = """{"accounts":[{"id":"a1","alias":"成员A"}],"settings":{}}"""
        val state = MuseJson.decodeFromString(PersistedAppState.serializer(), oldJson)
        assertEquals("daily", state.settings.memoryBackupInterval)
        assertEquals(10, state.settings.memoryBackupKeep)
        assertTrue(state.accounts.single().memoryBackupEnabled)
        assertEquals(0L, state.accounts.single().lastMemoryBackupAtMs)
        assertTrue(state.memoryBackups.isEmpty())
        assertTrue(state.memoryBackupPendingJobs.isEmpty())
    }
}
