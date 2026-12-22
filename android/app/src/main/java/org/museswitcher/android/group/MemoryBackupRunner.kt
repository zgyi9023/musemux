package org.museswitcher.android.group

import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import org.museswitcher.android.data.AccountRecord
import org.museswitcher.android.data.GroupApprovalRecord
import org.museswitcher.android.data.MemoryBackupCrypto
import org.museswitcher.android.data.MemoryBackupEngine
import org.museswitcher.android.data.MemoryBackupPendingJob
import org.museswitcher.android.data.MemorySnapshot
import org.museswitcher.android.data.SyncEngine
import org.museswitcher.android.data.memoryBackupSessionTitle
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Memory-backup / restore dispatch, reusing the group chain's transport
 * semantics (SidecarRunner protocol channel + DomChannel fallback):
 *  - dedicated session「Switcher记忆备份·<账号名>」
 *  - pre-submit failure: retry once, then DOM fallback
 *  - submitted-unconfirmed: checkpoint + history reconciliation, NEVER
 *    blind-resend
 *  - needs_approval: persist the pending job + whole approval object and
 *    suspend; never auto-approve; the user's decision must come from the
 *    card's own options (decidePending)
 *  - needs_auth: surface, no fallback
 *  - per-account protocol circuit shared with group dispatch
 *
 * Snapshot plaintext and the passphrase live in memory only: collected
 * backup parts are never persisted, so a backup suspended after parts
 * were collected cannot resume across a process restart (the pending job
 * is then cleared with an "interrupted, re-run" status). Restore jobs
 * re-derive chunks from the encrypted record and resume after restart
 * once the passphrase is re-entered.
 */
class MemoryBackupRunner(
    private val stateAccess: GroupStateAccess,
    private val sidecar: SidecarRunner,
    private val dom: DomChannel,
    private val filesDir: File,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val reconcilePollMs: Long = 10_000L,
) {
    private val checkpointStore = CheckpointStore(filesDir)

    sealed interface TurnOutcome {
        data class Reply(val text: String) : TurnOutcome
        data class Suspended(val approval: GroupApprovalRecord) : TurnOutcome
        /** kind: "needs_auth" | "error" | "unconfirmed" */
        data class Failed(val kind: String, val message: String) : TurnOutcome
    }

    /** In-memory job context; never persisted (holds plaintext/passphrase). */
    private class JobContext(
        val jobId: String,
        val kind: String, // "backup" | "restore"
        val accountId: String,
        val passphrase: String,
        val backupId: String? = null,
        val mode: String = "merge",
        // backup
        val parts: MutableList<String> = mutableListOf(),
        var expectedParts: Int? = null,
        // restore
        var snapshotText: String? = null,
        var prompts: List<String> = emptyList(),
        var nextPartIndex: Int = 0,
        var phase: String = "collect", // backup collect; restore chunks|quiz
        var quizKeywords: List<String> = emptyList(),
        var restoreDoneSeen: Boolean = false,
    )

    private val contexts = ConcurrentHashMap<String, JobContext>()

    // ------------------------------------------------------------ public API

    /**
     * Run one account backup to completion, suspension, or failure.
     * Returns a user-facing status line; account status fields and the
     * stored record are updated through [stateAccess].
     */
    suspend fun backupAccount(accountId: String, passphrase: String): String {
        val account = account(accountId) ?: return "账号不存在"
        val ctx = JobContext(
            jobId = "mb-" + UUID.randomUUID().toString().take(12),
            kind = "backup", accountId = accountId, passphrase = passphrase,
        )
        contexts[ctx.jobId] = ctx
        setAccountStatus(accountId, "running", touchTime = false)
        return drive(ctx, firstPrompt = MemoryBackupEngine.backupPrompt())
    }

    /** Restore [backupId] into [targetAccountId] (merge|overwrite) + quiz. */
    suspend fun restoreBackup(
        backupId: String,
        targetAccountId: String,
        mode: String,
        passphrase: String,
    ): String {
        val account = account(targetAccountId) ?: return "目标账号不存在"
        val record = stateAccess.snapshot().memoryBackups
            .firstOrNull { it.id == backupId } ?: return "备份不存在"
        val snapshotText = try {
            MemoryBackupCrypto.decryptSnapshot(record, passphrase)
        } catch (e: Exception) {
            return e.message ?: "解密失败"
        }
        val ctx = JobContext(
            jobId = "mr-" + UUID.randomUUID().toString().take(12),
            kind = "restore", accountId = targetAccountId, passphrase = passphrase,
            backupId = backupId, mode = mode, phase = "chunks",
        )
        ctx.snapshotText = snapshotText
        ctx.prompts = MemoryBackupEngine.restorePrompts(snapshotText, mode)
        ctx.quizKeywords = MemorySnapshot.quizKeywords(
            MemorySnapshot.parse(snapshotText).sections,
        )
        contexts[ctx.jobId] = ctx
        return drive(ctx, firstPrompt = ctx.prompts.first())
    }

    /**
     * User decision on a suspended job's confirmation card. Validates the
     * decision against the card's own options, re-checks the card is
     * still pending, runs approve-resume, then continues the job with the
     * resumed reply. [passphrase] is required when the in-memory context
     * is gone (app restart) so restore chunks can be re-derived.
     */
    suspend fun decidePending(
        jobId: String,
        decision: String,
        passphrase: String?,
    ): String {
        val job = stateAccess.snapshot().memoryBackupPendingJobs
            .firstOrNull { it.jobId == jobId } ?: return "待确认任务不存在"
        if (!isValidApprovalDecision(job.approval.options, decision)) {
            return "该决策不在确认卡选项中，已拒绝"
        }
        val account = account(job.accountId) ?: return "账号不存在"
        val ctx = contexts[jobId] ?: rebuildContext(job, passphrase)
            ?: return "需要先输入同步/备份口令才能继续（口令仅存内存）"
        contexts[jobId] = ctx

        val pending = sidecar.run(
            account = account,
            args = listOf(
                "pending-approvals", "--account-uuid", job.accountId,
                "--title", job.title, "--approval-id", job.approval.approvalId,
            ),
            timeoutMs = 60_000,
        )
        val present = pending.json?.get("approval_id_present")
            ?.jsonPrimitive?.contentOrNull
        if (pending.kind == "ok" && present == "false") {
            clearPending(jobId)
            contexts.remove(jobId)
            val msg = "确认卡已失效或已被处理，本轮已中断，请重新发起"
            if (job.kind == "backup") setAccountStatus(job.accountId, "error:$msg", true)
            return msg
        }

        val sessionId = job.approval.sessionId ?: job.approval.conversationId ?: ""
        val mediaDir = File(filesDir, "protocol-media-$jobId").apply { mkdirs() }
        restrictDir(mediaDir)
        try {
            val args = mutableListOf(
                "approve-resume", "--account-uuid", job.accountId,
                "--session-id", sessionId, "--approval-id", job.approval.approvalId,
                "--decision", decision, "--media-out-dir", mediaDir.absolutePath,
            )
            job.approval.messageRevision?.let {
                args.add("--message-revision"); args.add(it.toString())
            }
            if (decision == "allow_always" && !job.approval.allowAlwaysScope.isNullOrEmpty()) {
                args.add("--allow-always-scope"); args.add(job.approval.allowAlwaysScope)
            }
            val res = sidecar.run(account = account, args = args, timeoutMs = 600_000)
            return when (res.kind) {
                "ok" -> {
                    clearPending(jobId)
                    val reply = res.json?.get("reply_text")
                        ?.jsonPrimitive?.contentOrNull ?: ""
                    absorbAndContinue(ctx, reply)
                }
                "needs_approval" -> {
                    var next = decodeApproval(res.json?.get("approval") as? JsonObject)
                    if (next != null) {
                        next = next.copy(
                            sessionId = sessionIdFromThreadUrl(
                                res.json?.get("thread_url")
                                    ?.jsonPrimitive?.contentOrNull,
                            ) ?: sessionId,
                            receivedAtMs = nowMs(),
                        )
                        persistPending(job.copy(approval = next))
                    }
                    "仍在等待确认（新的确认卡），请在记忆备份页处理"
                }
                "needs_auth" -> {
                    clearPending(jobId); contexts.remove(jobId)
                    if (job.kind == "backup") {
                        setAccountStatus(job.accountId, "needs_auth", true)
                    }
                    "登录已过期，请打开该账号重新登录后再试"
                }
                else -> {
                    clearPending(jobId); contexts.remove(jobId)
                    val msg = "审批恢复失败（未自动重发），请重新发起"
                    if (job.kind == "backup") {
                        setAccountStatus(job.accountId, "error:$msg", true)
                    }
                    msg
                }
            }
        } finally {
            runCatching { mediaDir.deleteRecursively() }
        }
    }

    /**
     * Launch cleanup: backup jobs suspended after plaintext parts were
     * collected cannot resume (parts were memory-only) — clear them and
     * mark the account interrupted. Everything else stays decidable.
     */
    fun reconcilePendingOnLaunch() {
        val jobs = stateAccess.snapshot().memoryBackupPendingJobs
        for (job in jobs) {
            if (job.kind == "backup" && job.collectedPartCount > 0) {
                clearPending(job.jobId)
                setAccountStatus(
                    job.accountId,
                    "error:上次备份在确认卡处中断且已收集分片未落盘，请重新备份",
                    touchTime = true,
                )
            }
        }
    }

    // ------------------------------------------------------------ job driver

    /** Send [firstPrompt], then keep absorbing replies until done/suspended. */
    private suspend fun drive(ctx: JobContext, firstPrompt: String): String {
        var prompt: String? = firstPrompt
        while (prompt != null) {
            val account = account(ctx.accountId)
                ?: return finishError(ctx, "账号不存在")
            when (val outcome = runTurn(ctx, account, prompt)) {
                is TurnOutcome.Reply -> {
                    val next = absorb(ctx, outcome.text)
                    if (next.terminal != null) return next.terminal
                    prompt = next.nextPrompt
                }
                is TurnOutcome.Suspended -> {
                    persistPending(pendingJobOf(ctx, outcome.approval))
                    if (ctx.kind == "backup") {
                        setAccountStatus(ctx.accountId, "waiting_approval", false)
                    }
                    return "等待确认卡处理（记忆备份页），处理后自动继续"
                }
                is TurnOutcome.Failed -> return finishError(ctx, outcome.message, outcome.kind)
            }
        }
        return finishError(ctx, "任务异常结束")
    }

    private suspend fun absorbAndContinue(ctx: JobContext, reply: String): String {
        val next = absorb(ctx, reply)
        if (next.terminal != null) return next.terminal
        val prompt = next.nextPrompt ?: return finishError(ctx, "任务异常结束")
        return drive(ctx, prompt)
    }

    private data class AbsorbResult(val nextPrompt: String?, val terminal: String?)

    /** Fold one reply into the job; decide the next prompt or finish. */
    private fun absorb(ctx: JobContext, reply: String): AbsorbResult =
        if (ctx.kind == "backup") absorbBackup(ctx, reply) else absorbRestore(ctx, reply)

    private fun absorbBackup(ctx: JobContext, reply: String): AbsorbResult {
        val part = try {
            MemorySnapshot.extractPart(reply)
        } catch (e: Exception) {
            return AbsorbResult(null, finishError(ctx, e.message ?: "分片无效"))
        }
        if (part == null) {
            if (ctx.parts.isNotEmpty()) {
                return AbsorbResult(
                    null, finishError(ctx, "账号回复缺少分片标记，备份未保存"),
                )
            }
            return finishBackup(ctx, reply)
        }
        ctx.expectedParts = part.total
        // Keep raw replies; reassemble() dedupes / validates completeness.
        if (ctx.parts.none { MemorySnapshot.extractPart(it)?.index == part.index }) {
            ctx.parts += reply
        }
        val total = part.total
        if (ctx.parts.size >= total) {
            val text = try {
                MemorySnapshot.reassemble(ctx.parts)
            } catch (e: Exception) {
                return AbsorbResult(null, finishError(ctx, e.message ?: "分片重组失败"))
            }
            return finishBackup(ctx, text)
        }
        val received = ctx.parts.mapNotNull {
            MemorySnapshot.extractPart(it)?.index
        }.toSet()
        val nextIndex = (1..total).first { it !in received }
        return AbsorbResult(
            MemoryBackupEngine.backupContinuePrompt(nextIndex, total), null,
        )
    }

    private fun finishBackup(ctx: JobContext, snapshotText: String): AbsorbResult {
        val parsed = try {
            MemorySnapshot.parse(snapshotText)
        } catch (e: Exception) {
            return AbsorbResult(
                null,
                finishError(ctx, "快照校验失败：${e.message}（未保存）"),
            )
        }
        // Redact any leaked credential, rebuild canonical text, encrypt.
        val cleanText = MemorySnapshot.build(
            MemorySnapshot.redactCredentials(parsed.sections),
        )
        val account = account(ctx.accountId)
            ?: return AbsorbResult(null, finishError(ctx, "账号不存在"))
        val deviceId = SyncEngine.ensureDeviceId(
            stateAccess.snapshot().syncState,
        ).deviceId
        val record = try {
            MemoryBackupCrypto.encryptSnapshot(
                id = UUID.randomUUID().toString().lowercase(),
                accountId = ctx.accountId,
                accountAlias = account.alias,
                deviceId = deviceId,
                createdAtMs = nowMs(),
                snapshotText = cleanText,
                passphrase = ctx.passphrase,
            )
        } catch (e: Exception) {
            return AbsorbResult(null, finishError(ctx, e.message ?: "加密失败"))
        }
        stateAccess.update(persist = true) { state ->
            val withRecord = state.copy(
                memoryBackups = state.memoryBackups + record,
                syncState = SyncEngine.ensureDeviceId(state.syncState),
            )
            MemoryBackupEngine.applyRetention(withRecord)
        }
        contexts.remove(ctx.jobId)
        setAccountStatus(ctx.accountId, "ok", touchTime = true)
        return AbsorbResult(
            null,
            "「${account.alias}」记忆备份完成（${record.sectionCount} 段，" +
                "${record.sizeBytes / 1024} KB，哈希 ${record.sha256.take(8)}）",
        )
    }

    private fun absorbRestore(ctx: JobContext, reply: String): AbsorbResult {
        if (ctx.phase == "quiz") {
            val (verdict, hits) = MemorySnapshot.judgeQuiz(ctx.quizKeywords, reply)
            val label = when (verdict) {
                MemorySnapshot.QuizVerdict.SUCCESS -> "恢复成功"
                MemorySnapshot.QuizVerdict.PARTIAL -> "恢复部分成功"
                MemorySnapshot.QuizVerdict.FAILED -> "恢复抽查未通过"
                MemorySnapshot.QuizVerdict.SKIPPED -> "恢复完成（无可抽查内容）"
            }
            val detail = if (ctx.quizKeywords.isEmpty()) label
            else "$label（抽查命中 $hits/${ctx.quizKeywords.size}）"
            val doneNote = if (ctx.restoreDoneSeen) "" else "；账号未回完成标记"
            return AbsorbResult(null, finishRestore(ctx, detail + doneNote))
        }
        // chunks phase: the reply to the last chunk should carry the marker.
        val sentIndex = ctx.nextPartIndex
        ctx.nextPartIndex += 1
        if (sentIndex >= ctx.prompts.lastIndex) {
            ctx.restoreDoneSeen = reply.contains("<<<RESTORE-DONE>>>")
            ctx.phase = "quiz"
            if (ctx.quizKeywords.isEmpty()) {
                val note = if (ctx.restoreDoneSeen) "恢复完成（无可抽查内容）"
                else "恢复完成（无可抽查内容，账号未回完成标记）"
                return AbsorbResult(null, finishRestore(ctx, note))
            }
            return AbsorbResult(
                MemoryBackupEngine.quizPrompt(ctx.quizKeywords), null,
            )
        }
        return AbsorbResult(ctx.prompts[ctx.nextPartIndex], null)
    }

    private fun finishRestore(ctx: JobContext, result: String): String {
        contexts.remove(ctx.jobId)
        stateAccess.update(persist = true) {
            it.copy(memoryRestoreLastResult = result)
        }
        return result
    }

    private fun finishError(
        ctx: JobContext,
        message: String,
        kind: String = "error",
    ): String {
        contexts.remove(ctx.jobId)
        if (ctx.kind == "backup") {
            setAccountStatus(
                ctx.accountId,
                if (kind == "needs_auth") "needs_auth" else "error:$message",
                touchTime = true,
            )
        } else {
            stateAccess.update(persist = true) {
                it.copy(memoryRestoreLastResult = "恢复失败：$message")
            }
        }
        return message
    }

    private fun rebuildContext(
        job: MemoryBackupPendingJob,
        passphrase: String?,
    ): JobContext? {
        if (passphrase.isNullOrBlank()) return null
        val ctx = JobContext(
            jobId = job.jobId, kind = job.kind, accountId = job.accountId,
            passphrase = passphrase, backupId = job.backupId, mode = job.mode,
            phase = job.phase,
        )
        if (job.kind == "restore") {
            val record = stateAccess.snapshot().memoryBackups
                .firstOrNull { it.id == job.backupId } ?: return null
            val text = runCatching {
                MemoryBackupCrypto.decryptSnapshot(record, passphrase)
            }.getOrNull() ?: return null
            ctx.snapshotText = text
            ctx.prompts = MemoryBackupEngine.restorePrompts(text, job.mode)
            ctx.nextPartIndex = job.nextPartIndex
            ctx.quizKeywords = MemorySnapshot.quizKeywords(
                MemorySnapshot.parse(text).sections,
            )
        }
        return ctx
    }

    private fun pendingJobOf(
        ctx: JobContext,
        approval: GroupApprovalRecord,
    ): MemoryBackupPendingJob {
        val account = account(ctx.accountId)
        return MemoryBackupPendingJob(
            jobId = ctx.jobId,
            kind = ctx.kind,
            accountId = ctx.accountId,
            accountAlias = account?.alias ?: "",
            backupId = ctx.backupId,
            mode = ctx.mode,
            title = memoryBackupSessionTitle(account?.alias ?: ctx.accountId),
            approval = approval,
            nextPartIndex = ctx.nextPartIndex,
            phase = ctx.phase,
            collectedPartCount = ctx.parts.size,
            createdAtMs = nowMs(),
        )
    }

    // ------------------------------------------------------------ transport

    /**
     * One turn with group-chain semantics. Protocol first when eligible,
     * pre-submit retry once, DOM fallback, submitted-unconfirmed ->
     * reconcile (never resend), approval -> suspend.
     */
    private suspend fun runTurn(
        ctx: JobContext,
        account: AccountRecord,
        prompt: String,
    ): TurnOutcome {
        val state = stateAccess.snapshot()
        val title = memoryBackupSessionTitle(account.alias)
        val useProtocol = state.settings.protocolGroupEnabled &&
            account.protocolEnabled &&
            account.authState != "logged_out" &&
            !circuitIsOpen(state.protocolCircuits[account.id], nowMs())
        if (useProtocol) {
            val mediaDir = File(filesDir, "protocol-media-${ctx.jobId}")
                .apply { mkdirs() }
            restrictDir(mediaDir)
            try {
                for (attempt in 1..PROTOCOL_MAX_PRE_SUBMIT_ATTEMPTS) {
                    val res = sidecar.run(
                        account = account,
                        args = listOf(
                            "send", "--account-uuid", account.id,
                            "--title", title,
                            "--media-out-dir", mediaDir.absolutePath,
                        ),
                        prompt = prompt,
                        timeoutMs = 600_000,
                        onCheckpoint = { cp ->
                            if (cp.submitted) {
                                checkpointStore.write(
                                    msgId = ctx.jobId, groupId = "memory-backup",
                                    accountId = account.id, title = title,
                                    nodeId = cp.nodeId, sessionId = cp.sessionId,
                                    prompt = prompt, nowMs = nowMs(),
                                )
                            }
                        },
                    )
                    val checkpoints = res.checkpoints.map {
                        CheckpointEvent(it.submitted, it.nodeId, it.sessionId)
                    }
                    when (decideProtocolOutcome(res.kind, checkpoints, attempt)) {
                        ProtocolDecision.DELIVER -> {
                            circuitSuccess(account.id)
                            checkpointStore.delete(ctx.jobId)
                            val reply = res.json?.get("reply_text")
                                ?.jsonPrimitive?.contentOrNull ?: ""
                            return TurnOutcome.Reply(reply)
                        }
                        ProtocolDecision.SUSPEND_APPROVAL -> {
                            circuitSuccess(account.id)
                            checkpointStore.delete(ctx.jobId)
                            var approval = decodeApproval(
                                res.json?.get("approval") as? JsonObject,
                            ) ?: return TurnOutcome.Failed(
                                "error", "确认卡数据缺失，本轮已中断",
                            )
                            val sid = sessionIdFromThreadUrl(
                                res.json?.get("thread_url")
                                    ?.jsonPrimitive?.contentOrNull,
                            ) ?: res.lastSessionId
                            approval = approval.copy(
                                sessionId = sid ?: approval.conversationId,
                                receivedAtMs = nowMs(),
                            )
                            return TurnOutcome.Suspended(approval)
                        }
                        ProtocolDecision.SURFACE_NEEDS_AUTH -> {
                            checkpointStore.delete(ctx.jobId)
                            return TurnOutcome.Failed(
                                "needs_auth",
                                "登录已过期（协议通道），请打开该账号重新登录后再试",
                            )
                        }
                        ProtocolDecision.RECONCILE_HISTORY -> {
                            val (found, reply) = reconcileHistory(
                                account, title, res.lastNodeId, attempts = 6,
                            )
                            if (found && !reply.isNullOrEmpty()) {
                                circuitSuccess(account.id)
                                checkpointStore.delete(ctx.jobId)
                                return TurnOutcome.Reply(reply)
                            }
                            return TurnOutcome.Failed(
                                "unconfirmed",
                                if (found) {
                                    "消息已送达但回复未完成（已对账，未自动重发以防重复），请稍后重试"
                                } else {
                                    "发送结果未确认（已对账未找到该消息，未自动重发以防重复），请到该账号页确认后再重试"
                                },
                            )
                        }
                        ProtocolDecision.RETRY_PROTOCOL -> {
                            circuitFailure(account.id)
                            checkpointStore.delete(ctx.jobId)
                            continue
                        }
                        ProtocolDecision.FALLBACK_DOM -> {
                            circuitFailure(account.id)
                            checkpointStore.delete(ctx.jobId)
                            break
                        }
                    }
                }
            } finally {
                runCatching { mediaDir.deleteRecursively() }
            }
        }
        // DOM fallback (also the path when protocol is disabled / circuit open).
        return try {
            TurnOutcome.Reply(dom.domTurn(account, prompt, emptyList()) { })
        } catch (e: DomException) {
            TurnOutcome.Failed("error", e.message ?: "DOM 通道失败")
        } catch (e: Exception) {
            TurnOutcome.Failed(
                "error", "DOM 通道失败：${e.message ?: e.javaClass.simpleName}",
            )
        }
    }

    /** Poll history-check by node_id. Returns (foundUserNode, replyText). */
    private suspend fun reconcileHistory(
        account: AccountRecord,
        title: String,
        nodeId: String?,
        attempts: Int,
    ): Pair<Boolean, String?> {
        var found = false
        var reply: String? = null
        for (i in 0 until maxOf(1, attempts)) {
            val args = mutableListOf(
                "history-check", "--account-uuid", account.id, "--title", title,
            )
            if (!nodeId.isNullOrBlank()) {
                args.add("--node-id"); args.add(nodeId)
            }
            val res = sidecar.run(
                account = account, args = args,
                marker = nodeId ?: " ", timeoutMs = 60_000,
            )
            if (res.kind == "ok") {
                val nodeCount = res.json?.get("node_user_count")
                    ?.jsonPrimitive?.intOrNull ?: 0
                val markerCount = res.json?.get("marker_user_count")
                    ?.jsonPrimitive?.intOrNull ?: 0
                found = nodeCount > 0 || (nodeId.isNullOrBlank() && markerCount > 0)
                reply = res.json?.get("reply_text")?.jsonPrimitive?.contentOrNull
                val status = res.json?.get("reply_status")
                    ?.jsonPrimitive?.contentOrNull
                if (found && !reply.isNullOrEmpty() &&
                    (status == "completed" || status == null)
                ) {
                    return true to reply
                }
            }
            if (i + 1 < attempts) delay(reconcilePollMs)
        }
        return found to reply
    }

    // ------------------------------------------------------------ state ops

    private fun account(accountId: String): AccountRecord? =
        stateAccess.snapshot().accounts.firstOrNull { it.id == accountId }

    private fun setAccountStatus(accountId: String, status: String, touchTime: Boolean) {
        stateAccess.update(persist = true) { state ->
            state.copy(
                accounts = state.accounts.map { acc ->
                    if (acc.id != accountId) acc else acc.copy(
                        lastMemoryBackupStatus = status,
                        lastMemoryBackupAtMs = if (touchTime) nowMs()
                        else acc.lastMemoryBackupAtMs,
                    )
                },
            )
        }
    }

    private fun persistPending(job: MemoryBackupPendingJob) {
        stateAccess.update(persist = true) { state ->
            state.copy(
                memoryBackupPendingJobs =
                    state.memoryBackupPendingJobs.filterNot { it.jobId == job.jobId } + job,
            )
        }
    }

    private fun clearPending(jobId: String) {
        stateAccess.update(persist = true) { state ->
            state.copy(
                memoryBackupPendingJobs =
                    state.memoryBackupPendingJobs.filterNot { it.jobId == jobId },
            )
        }
    }

    private fun circuitFailure(accountId: String) {
        stateAccess.update(persist = true) { state ->
            state.copy(
                protocolCircuits = state.protocolCircuits + (
                    accountId to circuitRecordFailure(
                        state.protocolCircuits[accountId], nowMs(),
                    )
                    ),
            )
        }
    }

    private fun circuitSuccess(accountId: String) {
        stateAccess.update(persist = true) { state ->
            if (state.protocolCircuits[accountId]?.consecutivePreSubmitFailures == 0) {
                state
            } else {
                state.copy(
                    protocolCircuits = state.protocolCircuits +
                        (accountId to org.museswitcher.android.data.ProtocolCircuitState()),
                )
            }
        }
    }

    /** Same decode as GroupDispatcher (whole approval object). */
    private fun decodeApproval(raw: JsonObject?): GroupApprovalRecord? {
        if (raw == null) return null
        return runCatching {
            org.museswitcher.android.data.MuseJson.decodeFromJsonElement(
                GroupApprovalRecord.serializer(), raw,
            )
        }.getOrNull()
    }

    private fun restrictDir(dir: File) {
        runCatching {
            dir.setReadable(false, false); dir.setReadable(true, true)
            dir.setWritable(false, false); dir.setWritable(true, true)
            dir.setExecutable(false, false); dir.setExecutable(true, true)
        }
    }
}
