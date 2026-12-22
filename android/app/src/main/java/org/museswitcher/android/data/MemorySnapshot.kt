package org.museswitcher.android.data

import java.security.MessageDigest

/**
 * Memory snapshot plaintext format v1 (shared with Mac, byte-identical):
 *
 * ```
 * <<<SWITCHER-MEMORY-SNAPSHOT v1>>>
 * <<<SECTION:MEMORY>>>
 * <content>
 * <<<SECTION:USER>>>
 * <content>
 * ...
 * <<<END-SNAPSHOT sha256=<hex>>>
 * ```
 *
 * Sections are the fixed [SECTION_NAMES] in canonical order; an empty
 * section's content is exactly `（无）`. The integrity hash is SHA-256 over
 * the UTF-8 bytes of, for each section present in canonical order,
 * `name + "\n" + content + "\n"` concatenated, where content is
 * normalized by stripping leading/trailing '\n' only.
 *
 * Long snapshots travel in parts: each reply carries one
 * `<<<SNAPSHOT-PART i/n>>>` header followed by a raw chunk of the
 * snapshot text. Reassembly tolerates out-of-order and duplicate parts,
 * rejects conflicting duplicates and incomplete sets.
 */
object MemorySnapshot {
    const val START_MARKER = "<<<SWITCHER-MEMORY-SNAPSHOT v1>>>"
    const val EMPTY_SECTION = "（无）"
    const val REDACTED = "[已省略凭据]"
    const val MAX_PARTS = 16

    val SECTION_NAMES = listOf(
        "MEMORY", "USER", "IDENTITY", "SOUL", "TOPICS",
        "PEOPLE", "GROUPS", "GOALS", "NOTES",
    )

    private val SECTION_RE = Regex("""<<<SECTION:([A-Z_]+)>>>""")
    private val END_RE = Regex("""<<<END-SNAPSHOT sha256=([0-9a-fA-F]{64})>>>""")
    private val PART_RE = Regex("""<<<SNAPSHOT-PART (\d+)/(\d+)>>>""")

    data class Parsed(
        /** All canonical sections; missing ones filled with （无）. */
        val sections: Map<String, String>,
        val sha256: String,
    ) {
        val sectionCount: Int
            get() = sections.values.count { it.isNotBlank() && it != EMPTY_SECTION }

        /** Desensitized preview: section name -> character count only. */
        fun preview(): List<Pair<String, Int>> =
            SECTION_NAMES.map { name ->
                val c = sections[name].orEmpty()
                name to if (c == EMPTY_SECTION) 0 else c.length
            }
    }

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    private fun normalize(content: String): String =
        content.replace("\r\n", "\n").trim('\n')

    /**
     * Integrity hash over ALL canonical sections in order (missing counts
     * as empty); identical normalization on Mac.
     */
    fun hashSections(sections: Map<String, String>): String {
        val sb = StringBuilder()
        for (name in SECTION_NAMES) {
            sb.append(name).append('\n')
                .append(normalize(sections[name].orEmpty())).append('\n')
        }
        return sha256Hex(sb.toString().toByteArray(Charsets.UTF_8))
    }

    /** Canonical snapshot text: all sections, missing -> （无）, END hash. */
    fun build(sections: Map<String, String>): String {
        val full = SECTION_NAMES.associateWith { name ->
            normalize(sections[name].orEmpty())
        }
        val sb = StringBuilder()
        sb.append(START_MARKER).append('\n')
        for (name in SECTION_NAMES) {
            sb.append("<<<SECTION:").append(name).append(">>>\n")
            sb.append(full.getValue(name)).append('\n')
        }
        sb.append("<<<END-SNAPSHOT sha256=").append(hashSections(full)).append(">>>\n")
        return sb.toString()
    }

    /**
     * Parse + integrity-check one complete snapshot text. Throws
     * IllegalArgumentException (no snapshot content in the message) on a
     * missing marker, unknown/duplicate/out-of-order section, or hash
     * mismatch.
     */
    fun parse(text: String): Parsed {
        val start = text.indexOf(START_MARKER)
        require(start >= 0) { "快照缺少起始标记" }
        val body = text.substring(start + START_MARKER.length)
        val endMatch = END_RE.find(body) ?: throw IllegalArgumentException("快照缺少结束标记/哈希")
        val declaredHash = endMatch.groupValues[1].lowercase()
        val inner = body.substring(0, endMatch.range.first)

        val sectionMatches = SECTION_RE.findAll(inner).toList()
        require(sectionMatches.isNotEmpty()) { "快照没有任何段落" }
        val present = LinkedHashMap<String, String>()
        var lastIndex = -1
        for ((i, m) in sectionMatches.withIndex()) {
            val name = m.groupValues[1]
            require(name in SECTION_NAMES) { "快照含未知段落" }
            require(name !in present) { "快照段落重复" }
            val idx = SECTION_NAMES.indexOf(name)
            require(idx > lastIndex) { "快照段落顺序错误" }
            lastIndex = idx
            val contentStart = m.range.last + 1
            val contentEnd = sectionMatches.getOrNull(i + 1)?.range?.first ?: inner.length
            present[name] = normalize(inner.substring(contentStart, contentEnd))
        }
        // Incomplete snapshots are rejected wholesale (Mac parity).
        require(present.keys == SECTION_NAMES.toSet()) { "快照残缺，缺少段落" }
        require(hashSections(present) == declaredHash) { "快照哈希校验失败（内容不完整或被改动）" }
        val full = SECTION_NAMES.associateWith { present[it].orEmpty() }
        return Parsed(sections = full, sha256 = declaredHash)
    }

    // ---------- multi-part transport ----------

    data class Part(val index: Int, val total: Int, val chunk: String)

    /** Extract the part header + chunk from one reply, or null if unparted. */
    fun extractPart(reply: String): Part? {
        val m = PART_RE.find(reply) ?: return null
        val index = m.groupValues[1].toIntOrNull() ?: return null
        val total = m.groupValues[2].toIntOrNull() ?: return null
        if (index < 1 || total < 1 || index > total || total > MAX_PARTS) {
            throw IllegalArgumentException("快照分片编号无效")
        }
        var chunk = reply.substring(m.range.last + 1)
        if (chunk.startsWith("\r\n")) chunk = chunk.substring(2)
        else if (chunk.startsWith("\n")) chunk = chunk.substring(1)
        return Part(index, total, chunk)
    }

    /**
     * Reassemble collected replies into one snapshot text. A single
     * unparted reply is the whole snapshot. Parted replies may arrive out
     * of order; identical duplicates are dropped, conflicting duplicates
     * and missing parts are rejected.
     */
    fun reassemble(replies: List<String>): String {
        require(replies.isNotEmpty()) { "快照回复为空" }
        val parts = replies.map { extractPart(it) }
        if (parts.all { it == null }) {
            require(replies.size == 1) { "快照回复缺少分片标记" }
            return replies.single()
        }
        require(parts.all { it != null }) { "快照回复分片标记不一致" }
        val list = parts.filterNotNull()
        val totals = list.map { it.total }.toSet()
        require(totals.size == 1) { "快照分片总数不一致" }
        val total = totals.single()
        val byIndex = HashMap<Int, String>()
        for (p in list) {
            val prev = byIndex[p.index]
            require(prev == null || prev == p.chunk) { "快照分片内容冲突" }
            byIndex[p.index] = p.chunk
        }
        require(byIndex.keys == (1..total).toSet()) {
            "快照分片残缺（已收到 ${byIndex.size}/$total）"
        }
        return (1..total).joinToString("") { byIndex.getValue(it) }
    }

    /** True when [replies] already form a complete snapshot (parted or not). */
    fun isComplete(replies: List<String>): Boolean = try {
        parse(reassemble(replies)); true
    } catch (_: Exception) {
        false
    }

    // ---------- credential redaction (defense in depth) ----------

    private val CREDENTIAL_ASSIGN_RE = Regex(
        """(?i)\b(password|passwd|pwd|cookie|token|secret|api[_-]?key|access[_-]?key|private[_-]?key|密码|口令|密钥)\s*[:=：]\s*\S+""",
    )
    private val CREDENTIAL_URL_RE = Regex(
        """(?i)([?&](?:token|key|secret|password|auth|code)=)[^&\s]+""",
    )

    /**
     * Redact obvious credential assignments / URL parameters. Applied
     * AFTER the account's own hash verified, then the snapshot is rebuilt
     * (new hash) before encryption, so a credential the account leaked
     * despite the instruction never reaches disk or sync.
     */
    fun redactCredentials(sections: Map<String, String>): Map<String, String> =
        sections.mapValues { (_, content) ->
            CREDENTIAL_URL_RE.replace(
                CREDENTIAL_ASSIGN_RE.replace(content) { m ->
                    val cut = m.value.lastIndexOfAny(charArrayOf(':', '=', '：'))
                    m.value.substring(0, cut + 1) + " " + REDACTED
                },
            ) { m -> m.groupValues[1] + REDACTED }
        }

    // ---------- restore chunking + quiz ----------

    /** Split [text] into chunks of at most [maxChars] characters. */
    fun chunkText(text: String, maxChars: Int = 6000): List<String> {
        require(maxChars > 0) { "分片大小无效" }
        if (text.length <= maxChars) return listOf(text)
        val out = mutableListOf<String>()
        var i = 0
        while (i < text.length) {
            var end = minOf(i + maxChars, text.length)
            // Prefer breaking at a newline in the last quarter of the window.
            if (end < text.length) {
                val nl = text.lastIndexOf('\n', end - 1)
                if (nl > i + maxChars * 3 / 4) end = nl + 1
            }
            out += text.substring(i, end)
            i = end
        }
        return out
    }

    private val QUIZ_STOPWORDS = setOf(
        "的", "了", "是", "在", "和", "与", "或", "不", "也", "都", "就", "还", "把",
        "被", "让", "给", "对", "为", "以", "于", "之", "中", "上", "下", "个", "这",
        "那", "有", "无", "我", "你", "他", "她", "它", "我们", "他们", "可以",
        "需要", "使用", "通过", "进行", "一个", "没有", "已经", "如果", "因为",
        "the", "and", "for", "with", "that", "this", "from", "are", "was", "were",
        "has", "have", "not", "but", "all", "can", "will", "user", "muse",
    )

    /**
     * Pick up to [count] distinctive keywords from the snapshot for the
     * post-restore spot-check: frequent CJK bigrams / latin words from
     * non-empty sections, preferring one per section (MEMORY first).
     */
    fun quizKeywords(sections: Map<String, String>, count: Int = 3): List<String> {
        val priority = listOf("MEMORY", "USER", "GOALS", "TOPICS", "PEOPLE", "NOTES", "IDENTITY", "SOUL", "GROUPS")
        val picked = mutableListOf<String>()
        val perSection = priority.mapNotNull { name ->
            val content = sections[name].orEmpty()
            if (content.isBlank() || content == EMPTY_SECTION) null
            else name to rankedKeywords(content)
        }
        // Round-robin across sections so questions cover different areas.
        var round = 0
        while (picked.size < count) {
            var progressed = false
            for ((_, kws) in perSection) {
                val kw = kws.getOrNull(round) ?: continue
                progressed = true
                if (kw !in picked && picked.none { it.contains(kw) || kw.contains(it) }) {
                    picked += kw
                    if (picked.size >= count) break
                }
            }
            if (!progressed) break
            round++
        }
        return picked
    }

    private fun rankedKeywords(content: String): List<String> {
        val freq = HashMap<String, Int>()
        val cjk = StringBuilder()
        fun flushCjk() {
            if (cjk.length >= 2) {
                for (i in 0 until cjk.length - 1) {
                    val gram = cjk.substring(i, i + 2)
                    if (gram !in QUIZ_STOPWORDS) freq[gram] = (freq[gram] ?: 0) + 1
                }
            }
            cjk.clear()
        }
        for (ch in content) {
            if (ch.code in 0x4E00..0x9FFF) cjk.append(ch) else flushCjk()
        }
        flushCjk()
        for (word in Regex("""[A-Za-z][A-Za-z0-9_-]{2,}""").findAll(content)) {
            val w = word.value.lowercase()
            if (w !in QUIZ_STOPWORDS) freq[w] = (freq[w] ?: 0) + 1
        }
        return freq.entries
            .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
            .map { it.key }
    }

    enum class QuizVerdict { SUCCESS, PARTIAL, FAILED, SKIPPED }

    /** Judge a quiz reply: how many keywords it actually recalls. */
    fun judgeQuiz(keywords: List<String>, reply: String): Pair<QuizVerdict, Int> {
        if (keywords.isEmpty()) return QuizVerdict.SKIPPED to 0
        val lower = reply.lowercase()
        val hits = keywords.count { lower.contains(it.lowercase()) }
        val verdict = when {
            hits == keywords.size -> QuizVerdict.SUCCESS
            hits > 0 -> QuizVerdict.PARTIAL
            else -> QuizVerdict.FAILED
        }
        return verdict to hits
    }
}
