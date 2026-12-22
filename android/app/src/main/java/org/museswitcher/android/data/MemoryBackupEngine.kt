package org.museswitcher.android.data

/**
 * Memory-backup scheduling, retention, and the fixed instruction
 * templates sent to an account. Pure logic (JVM-testable); transport
 * lives in group/MemoryBackupRunner, persistence in MainActivity.
 */
object MemoryBackupEngine {

    /** AppSettings.memoryBackupInterval -> period, null = off. */
    fun intervalMs(interval: String): Long? = when (interval) {
        "6h" -> 6L * 3600 * 1000
        "daily" -> 24L * 3600 * 1000
        "weekly" -> 7L * 24 * 3600 * 1000
        else -> null // "off" and anything unknown
    }

    /**
     * Accounts due for a scheduled backup at [nowMs]: interval on,
     * per-account switch on, not logged out, and never backed up or the
     * interval has elapsed since the last attempt. This is also the
     * launch catch-up rule (overdue accounts run once the app is in the
     * foreground with the passphrase armed in memory).
     */
    fun dueAccounts(
        state: PersistedAppState,
        nowMs: Long,
        runningAccountIds: Set<String> = emptySet(),
    ): List<AccountRecord> {
        val period = intervalMs(state.settings.memoryBackupInterval) ?: return emptyList()
        return state.accounts.filter { acc ->
            acc.memoryBackupEnabled &&
                acc.authState != "logged_out" &&
                acc.id !in runningAccountIds &&
                (acc.lastMemoryBackupAtMs <= 0L ||
                    nowMs - acc.lastMemoryBackupAtMs >= period)
        }
    }

    /**
     * Retention: keep the newest [keep] backups per account, drop the
     * rest. Dropped records vanish from derivePayloads, so the next sync
     * propagates them as tombstones. Returns (kept, removed).
     */
    fun prune(
        backups: List<MemoryBackupRecord>,
        keep: Int,
    ): Pair<List<MemoryBackupRecord>, List<MemoryBackupRecord>> {
        val limit = keep.coerceIn(1, 50)
        val kept = mutableListOf<MemoryBackupRecord>()
        val removed = mutableListOf<MemoryBackupRecord>()
        for ((_, group) in backups.groupBy { it.accountId }) {
            val sorted = group.sortedByDescending { it.createdAtMs }
            kept += sorted.take(limit)
            removed += sorted.drop(limit)
        }
        return kept.sortedByDescending { it.createdAtMs } to removed
    }

    /** Apply retention to a whole state (after insert / sync apply). */
    fun applyRetention(state: PersistedAppState): PersistedAppState {
        if (state.memoryBackups.isEmpty()) return state
        val (kept, removed) = prune(state.memoryBackups, state.settings.memoryBackupKeep)
        return if (removed.isEmpty()) state else state.copy(memoryBackups = kept)
    }

    // ---------- fixed instruction templates ----------

    /**
     * Backup instruction: the account reads its own memory files and
     * outputs the v1 snapshot verbatim. Credential ban and parted output
     * are part of the fixed template (Mac parity).
     */
    fun backupPrompt(): String = """
【Muse Switcher 记忆备份】请只读地读取你自己的记忆文件，把内容按下面固定格式完整输出，不要改写、不要摘要、不要解释、不要写任何文件。

读取来源（逐段对应）：
- MEMORY：~/MEMORY.md
- USER：~/USER.md
- IDENTITY：~/IDENTITY.md
- SOUL：~/SOUL.md
- TOPICS：~/memory/topics/ 下全部文件（每文件以「## 文件名」开头拼接）
- PEOPLE：~/memory/people/INDEX.md 及其中各人物页要点
- GROUPS：~/memory/groups/INDEX.md 及其中各群组页要点
- GOALS：你的目标清单（Goals）
- NOTES：~/memory/ 下最近的日常笔记要点

输出格式（严格照此，段名与顺序固定，共 9 段）：
${MemorySnapshot.START_MARKER}
<<<SECTION:MEMORY>>>
（该段原文内容）
<<<SECTION:USER>>>
（该段原文内容）
<<<SECTION:IDENTITY>>>
<<<SECTION:SOUL>>>
<<<SECTION:TOPICS>>>
<<<SECTION:PEOPLE>>>
<<<SECTION:GROUPS>>>
<<<SECTION:GOALS>>>
<<<SECTION:NOTES>>>
<<<END-SNAPSHOT sha256=<哈希>>

规则：
1. 每段输出对应来源的原文；来源不存在或为空时，该段内容只写「${MemorySnapshot.EMPTY_SECTION}」。
2. 严禁输出任何凭据：密码、Cookie、token、接码/登录链接、密钥、验证码一律以 ${MemorySnapshot.REDACTED} 替代，原位置保留。
3. 哈希算法：对每段按顺序拼接「段名 + 换行 + 段内容 + 换行」（段内容去掉首尾空行），整体 UTF-8 计算 SHA-256，十六进制小写填入 END 行。
4. 尽量一次回复输出完整快照。若内容太长一次输出不完，把整个快照文本切成 n 片：本次只输出第一片，开头第一行写 <<<SNAPSHOT-PART 1/n>>>，之后我会逐片让你继续；每片只输出该片原文，不要重复、不要解释。
""".trimIndent()

    /** Continuation prompt for part [nextIndex] of [total]. */
    fun backupContinuePrompt(nextIndex: Int, total: Int): String =
        "请继续输出记忆快照的下一分片：开头第一行写 <<<SNAPSHOT-PART $nextIndex/$total>>>，" +
            "然后紧接着输出该片原文。不要重复已输出的内容，不要解释，不要改写。"

    private val SECTION_TARGETS = """
- MEMORY -> ~/MEMORY.md
- USER -> ~/USER.md
- IDENTITY -> ~/IDENTITY.md
- SOUL -> ~/SOUL.md
- TOPICS -> ~/memory/topics/（按「## 文件名」拆回各主题文件）
- PEOPLE -> ~/memory/people/INDEX.md 及各人物页
- GROUPS -> ~/memory/groups/INDEX.md 及各群组页
- GOALS -> 目标清单
- NOTES -> ~/memory/ 日常笔记
""".trimIndent()

    /**
     * Restore chunk prompts: chunk payloads are <= 6000 chars each. All
     * but the last only ask for an ack; the last carries the write
     * instruction (merge vs overwrite) and the done marker.
     */
    fun restorePrompts(snapshotText: String, mode: String): List<String> {
        val chunks = MemorySnapshot.chunkText(snapshotText, 6000)
        val total = chunks.size
        val modeRule = if (mode == "overwrite") {
            "覆盖模式：以快照内容为准，整体覆盖对应文件；快照中为「${MemorySnapshot.EMPTY_SECTION}」的段不要动现有文件。"
        } else {
            "合并模式：把快照内容与现有记忆合并，相同条目去重，冲突时保留较新/更具体的版本，不要丢失现有独有内容；快照中为「${MemorySnapshot.EMPTY_SECTION}」的段不要动现有文件。"
        }
        return chunks.mapIndexed { i, chunk ->
            val n = i + 1
            if (n < total) {
                """
【Muse Switcher 记忆恢复 $n/$total】下面是一份记忆快照的第 $n 片（共 $total 片）。先不要写文件，只回复「已收到 $n/$total」，等全部收齐后我会让你写入。
-----快照分片开始-----
$chunk
-----快照分片结束-----
""".trimIndent()
            } else {
                """
【Muse Switcher 记忆恢复 $n/$total】下面是记忆快照的最后一片。收齐后请把完整快照按段写入你的记忆文件：
$SECTION_TARGETS
$modeRule
不要把快照里的 ${MemorySnapshot.REDACTED} 写成真实凭据（它本来就不是）。写入完成后只回复一行 <<<RESTORE-DONE>>> 加一句简短说明写了哪些段。
-----快照分片开始-----
$chunk
-----快照分片结束-----
""".trimIndent()
            }
        }
    }

    /** Post-restore spot-check: recall from memory, no file reading. */
    fun quizPrompt(keywords: List<String>): String {
        val questions = keywords.mapIndexed { i, kw ->
            "${i + 1}. 关于「$kw」，你记得什么？"
        }.joinToString("\n")
        return """
【记忆恢复抽查】请只根据你当前已经记住的内容回答，不要读取任何文件，不要搜索。逐题简短回答，确实不记得就直说不记得：
$questions
""".trimIndent()
    }
}
