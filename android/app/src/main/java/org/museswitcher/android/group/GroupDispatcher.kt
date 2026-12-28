package org.museswitcher.android.group

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import org.museswitcher.android.data.AccountRecord
import org.museswitcher.android.data.GroupApprovalRecord
import org.museswitcher.android.data.GroupArtifact
import org.museswitcher.android.data.GroupChatAttachment
import org.museswitcher.android.data.GroupChatMessage
import org.museswitcher.android.data.GroupChatRecord
import org.museswitcher.android.data.GroupContextDelivery
import org.museswitcher.android.data.GroupProtocolSession
import org.museswitcher.android.data.GroupBriefAck
import org.museswitcher.android.data.GroupQuoteRef
import org.museswitcher.android.data.MUSE_DEFAULT_MODEL_LABEL
import org.museswitcher.android.data.briefDeliveryFor
import org.museswitcher.android.data.classifyAttachmentKind
import org.museswitcher.android.data.mimeForFileName
import org.museswitcher.android.data.resolveEffectiveModel
import org.museswitcher.android.data.ATTACH_INLINE_MAX_BYTES
import org.museswitcher.android.data.ATTACH_MAX_COUNT
import org.museswitcher.android.data.validateAttachmentSet
import org.museswitcher.android.data.verifyArtifactBody
import org.museswitcher.android.data.MemberKey
import org.museswitcher.android.data.MuseJson
import org.museswitcher.android.data.PersistedAppState
import org.museswitcher.android.protocol.ProtocolChannel
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Group dispatch chain (milestone B), mirroring Mac
 * macos/Sources/AppController.swift sendGroupMessage + pipelines and
 * macos/Sources/ProtocolChannel.swift runProtocolMemberTurn /
 * decideGroupApproval / reconcileProtocolCheckpointsOnLaunch.
 *
 * Policy (src/shared/protocol-channel.ts):
 *  - protocol first into the named session「Switcher群聊·<群名>」
 *  - pre-submit failure: retry once, then DOM fallback
 *  - submitted-unconfirmed: NEVER resend; history-check reconciliation
 *  - needs_auth: surface login-expired, no DOM fallback, no member swap
 *  - needs_approval: persist the whole approval object, suspend, never
 *    auto-approve; the user's decision must come from its options
 *  - per-account circuit: 3 consecutive pre-submit failures open it for
 *    10 minutes, during which turns go straight to DOM
 *
 * Android differences (documented gaps vs Mac):
 *  - API members dispatch via ExternalTransport; CLI members fail
 *    explicitly (no local CLI runtime on Android, never faked)
 *  - DOM fallback reuses ProfileWebViewPool.injectTextToAccount (fill
 *    composer) + bridge send-click + transcript polling; attachments
 *    cannot ride the DOM channel. P1: >2MB/video/file attachments go
 *    through the protocol sidecar in fs/write chunks and never fall
 *    back to DOM (explicit error instead of silent text-only send)
 *  - no multi-round hosted discussion (discussionRounds) yet
 */

/** Sidecar execution seam: production = ProtocolChannel, tests = fake. */
interface SidecarRunner {
    suspend fun run(
        account: AccountRecord,
        args: List<String>,
        prompt: String? = null,
        marker: String? = null,
        timeoutMs: Long = ProtocolChannel.DEFAULT_TIMEOUT_MS,
        onProgress: ((String) -> Unit)? = null,
        onCheckpoint: ((ProtocolChannel.Checkpoint) -> Unit)? = null,
    ): ProtocolChannel.SidecarResult
}

class ProtocolChannelRunner(private val channel: ProtocolChannel) : SidecarRunner {
    override suspend fun run(
        account: AccountRecord,
        args: List<String>,
        prompt: String?,
        marker: String?,
        timeoutMs: Long,
        onProgress: ((String) -> Unit)?,
        onCheckpoint: ((ProtocolChannel.Checkpoint) -> Unit)?,
    ): ProtocolChannel.SidecarResult = channel.run(
        account = account,
        args = args,
        prompt = prompt,
        marker = marker,
        timeoutMs = timeoutMs,
        onProgress = onProgress,
        onCheckpoint = onCheckpoint,
    )
}

class DomException(val failKind: String, message: String) : Exception(message)

/**
 * DOM channel seam. Returns the member's reply text.
 * Throws DomException("filled_only", …) when the composer was filled but
 * deliberately not sent (oversize attachment), or
 * DomException("error", …) for other failures. Implementations must not
 * claim success without evidence the message was sent.
 */
interface DomChannel {
    suspend fun domTurn(
        account: AccountRecord,
        prompt: String,
        attachments: List<GroupChatAttachment>,
        onPartial: (String) -> Unit,
    ): String
}

/** State seam: MainActivity owns Compose state + AccountStore persistence. */
interface GroupStateAccess {
    fun snapshot(): PersistedAppState
    fun update(persist: Boolean, transform: (PersistedAppState) -> PersistedAppState)
}

class GroupDispatcher(
    private val stateAccess: GroupStateAccess,
    private val sidecar: SidecarRunner,
    private val dom: DomChannel,
    private val filesDir: File,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    /** Test seam: reconciliation poll interval (production 10s, Mac parity). */
    private val reconcilePollMs: Long = 10_000L,
) {
    private val checkpointStore = CheckpointStore(filesDir)
    private val groupRunGen = ConcurrentHashMap<String, Int>()
    private val accountTurnMutexes = ConcurrentHashMap<String, Mutex>()
    private val contextSynced = ConcurrentHashMap<String, String>()

    private fun gen(groupId: String): Int = groupRunGen[groupId] ?: 0
    private fun cancelled(groupId: String, expectedGen: Int): Boolean =
        gen(groupId) != expectedGen

    // ------------------------------------------------------------ state ops

    private fun group(groupId: String): GroupChatRecord? =
        stateAccess.snapshot().groupChats.firstOrNull { it.id == groupId }

    private fun updateGroup(
        groupId: String,
        persist: Boolean = true,
        transform: (GroupChatRecord) -> GroupChatRecord,
    ) {
        stateAccess.update(persist) { state ->
            state.copy(
                groupChats = state.groupChats.map { if (it.id == groupId) transform(it) else it },
            )
        }
    }

    private fun updateMsg(
        groupId: String,
        msgId: String,
        persist: Boolean = false,
        transform: (GroupChatMessage) -> GroupChatMessage,
    ) {
        updateGroup(groupId, persist) { g ->
            g.copy(messages = g.messages.map { if (it.id == msgId) transform(it) else it })
        }
    }

    private fun appendMsg(groupId: String, msg: GroupChatMessage) {
        updateGroup(groupId, persist = true) { g -> g.copy(messages = g.messages + msg) }
    }

    private fun recordProtocolSession(
        groupId: String,
        member: MemberKey,
        sessionId: String,
        title: String,
    ) {
        if (sessionId.isBlank()) return
        updateGroup(groupId, persist = true) { g ->
            val sessions = g.protocolSessions.toMutableList()
            val idx = sessions.indexOfFirst { it.member == member }
            val rec = GroupProtocolSession(member, sessionId, title, nowMs())
            if (idx >= 0) sessions[idx] = rec else sessions.add(rec)
            g.copy(protocolSessions = sessions)
        }
    }

    private fun markContextDelivered(
        groupId: String,
        member: MemberKey,
        ids: List<String>,
        fingerprint: String,
    ) {
        updateGroup(groupId, persist = true) { g ->
            val delivery = g.contextDelivery.toMutableList()
            val idx = delivery.indexOfFirst { it.member == member }
            val briefVersion = g.brief?.version ?: delivery.getOrNull(idx)?.briefVersion ?: 0
            if (idx >= 0) {
                val merged = (delivery[idx].deliveredMessageIds + ids).distinct().takeLast(300)
                delivery[idx] = delivery[idx].copy(
                    deliveredMessageIds = merged,
                    fingerprint = fingerprint,
                    updatedAtMs = nowMs(),
                    briefVersion = briefVersion,
                )
            } else {
                delivery.add(
                    GroupContextDelivery(
                        member, ids.takeLast(300), fingerprint, nowMs(),
                        briefVersion = briefVersion,
                    ),
                )
            }
            // P1 brief ack: this member has now seen the current brief.
            val acks = if (g.brief == null) {
                g.briefAcks
            } else {
                val list = g.briefAcks.toMutableList()
                val ai = list.indexOfFirst { it.member == member }
                val ack = GroupBriefAck(member, g.brief.version, nowMs())
                if (ai >= 0) list[ai] = ack else list.add(ack)
                list
            }
            g.copy(contextDelivery = delivery, briefAcks = acks)
        }
    }

    private fun circuitRecordFailure(accountId: String) {
        stateAccess.update(true) { state ->
            val next = circuitRecordFailure(state.protocolCircuits[accountId], nowMs())
            state.copy(protocolCircuits = state.protocolCircuits + (accountId to next))
        }
    }

    private fun circuitRecordSuccess(accountId: String) {
        stateAccess.update(true) { state ->
            if (accountId in state.protocolCircuits) {
                state.copy(protocolCircuits = state.protocolCircuits - accountId)
            } else {
                state
            }
        }
    }

    // ------------------------------------------------------------- sending

    private data class Job(val member: EligibleMember, val msgId: String)

    /**
     * Validate, append the user message + queued assistant placeholders,
     * then run the workflow pipeline to completion. Returns an error
     * message for immediate validation failures, null otherwise (per-turn
     * failures land on the assistant messages themselves).
     */
    suspend fun sendGroupMessage(
        groupId: String,
        content: String,
        attachments: List<GroupChatAttachment> = emptyList(),
        quote: GroupQuoteRef? = null,
        targetMembers: List<MemberKey>? = null,
    ): String? {
        val state = stateAccess.snapshot()
        val g = state.groupChats.firstOrNull { it.id == groupId } ?: return "未找到群聊"
        val cleanAttachments = validateAttachments(attachments)
        validateAttachmentSet(cleanAttachments)?.let { return it }
        if (attachments.isNotEmpty() && cleanAttachments.isEmpty()) {
            return "附件读取失败（文件不存在或格式不支持），未发送"
        }
        if (content.isBlank() && cleanAttachments.isEmpty()) return "发送内容不能为空"
        val eligible = eligibleMembers(g, state.accounts, state.externalAgents)
        if (eligible.isEmpty()) {
            return if (g.members.any { it.kind != "muse" }) {
                "当前群聊没有可用成员（外部成员未在本机配置，或账号已登出）"
            } else {
                "当前群聊没有可用的在线成员"
            }
        }
        val cleanQuote = quote?.let { q ->
            val snip = q.snippet.trim().take(320)
            if (snip.isEmpty()) {
                null
            } else {
                GroupQuoteRef(
                    messageId = q.messageId.take(64),
                    senderName = q.senderName.trim().take(48),
                    snippet = snip,
                )
            }
        }

        val parsed = parseAtMentions(content, eligible)
        var dispatchList: List<EligibleMember> = if (parsed.mentionAll) {
            eligible
        } else {
            val list = mutableListOf<EligibleMember>()
            val explicit = if (parsed.mentionedKeys.isNotEmpty()) {
                parsed.mentionedKeys
            } else {
                targetMembers.orEmpty()
            }
            for (k in explicit) {
                eligible.firstOrNull { it.key == k }?.let { hit ->
                    if (list.none { it.key == k }) list.add(hit)
                }
            }
            // @muse channel mention: pick the healthiest muse member not
            // already dispatched (Mac pickAutoChannel, quota-aware).
            for (ch in parsed.mentionedChannels) {
                if (list.any { it.key.kind == ch }) continue
                pickReplacementMember(eligible, state.accounts, list.map { it.key }, state.settings.quotaAvoidThresholdPercent)
                    ?.let { list.add(it) }
            }
            if (list.isEmpty()) eligible else list
        }

        // Quota/auth precheck: only depleted or needs-auth members are
        // swapped for the best same-group member, annotated on the
        // message; ordinary failures never swap (Mac Phase-1 policy).
        val substitutionNotes = mutableMapOf<Int, String>()
        dispatchList = dispatchList.mapIndexed { idx, member ->
            val reason = memberBlockReason(member, state.accounts, state.settings.quotaAvoidThresholdPercent)
            if (reason == null) {
                member
            } else {
                val picked = pickReplacementMember(
                    eligible,
                    state.accounts,
                    dispatchList.map { it.key },
                    state.settings.quotaAvoidThresholdPercent,
                )
                if (picked == null) {
                    member
                } else {
                    substitutionNotes[idx] = "原「${member.alias}」$reason，已换「${picked.alias}」"
                    picked
                }
            }
        }

        val ts = nowMs()
        appendMsg(
            groupId,
            GroupChatMessage(
                id = UUID.randomUUID().toString().lowercase(),
                role = "user",
                sender = null,
                senderName = "我",
                content = content,
                createdAtMs = ts,
                status = "done",
                targets = dispatchList.map { it.key },
                attachments = cleanAttachments.ifEmpty { null },
                quote = cleanQuote,
            ),
        )

        val total = dispatchList.size
        val jobs = dispatchList.mapIndexed { idx, member ->
            var stage: String? = when {
                g.workflowMode == "commander" && total >= 2 ->
                    if (idx == 0) "指挥官派活" else "专家执行"
                g.workflowMode == "review" && total >= 2 -> when {
                    idx == 0 -> "方案初稿"
                    idx == total - 1 && total >= 3 -> "综合定稿"
                    else -> "交叉评审"
                }
                else -> null
            }
            substitutionNotes[idx]?.let { note ->
                stage = if (stage != null) "$stage · $note" else note
            }
            val mid = UUID.randomUUID().toString().lowercase()
            appendMsg(
                groupId,
                GroupChatMessage(
                    id = mid,
                    role = "assistant",
                    sender = member.key,
                    senderName = member.alias,
                    content = "",
                    createdAtMs = ts + idx + 1,
                    status = "queued",
                    stageLabel = stage,
                    hopDepth = 0,
                ),
            )
            Job(member, mid)
        }

        val runGen = gen(groupId)
        val promptText = effectiveGroupPrompt(content, cleanQuote, cleanAttachments.isNotEmpty())
        when {
            g.workflowMode == "commander" && jobs.size >= 2 ->
                runCommanderPipeline(groupId, promptText, jobs, cleanAttachments, runGen)
            g.workflowMode == "review" && jobs.size >= 2 ->
                runReviewPipeline(groupId, promptText, jobs, cleanAttachments, runGen)
            g.workflowMode == "a2a_relay" -> coroutineScope {
                val visited = jobs.map { it.member.key }
                jobs.map { job ->
                    async {
                        runA2aChain(
                            groupId, job.member, job.msgId, promptText,
                            hopDepth = 0, visited = visited,
                            attachments = cleanAttachments, expectedGen = runGen,
                        )
                    }
                }.forEach { it.await() }
            }
            else -> coroutineScope {
                jobs.map { job ->
                    async {
                        runMemberTurn(
                            groupId, job.member, job.msgId, promptText,
                            stageInstr = null, hopDepth = 0,
                            attachments = cleanAttachments, expectedGen = runGen,
                        )
                    }
                }.forEach { it.await() }
            }
        }
        return null
    }

    private fun effectiveGroupPrompt(
        content: String,
        quote: GroupQuoteRef?,
        hasAttachments: Boolean,
    ): String {
        val base = content.trim()
        val text = if (base.isEmpty() && hasAttachments) "请查看并分析附图内容。" else base
        if (quote == null) return text
        val who = quote.senderName.trim()
        val snip = quote.snippet.trim().take(320)
        if (snip.isEmpty()) return text
        return "[引用「${who.ifEmpty { "历史消息" }}」的发言]\n$snip\n\n$text"
    }

    /**
     * P1 attachment validation: image/video/file, <=4, no size cap
     * (1.13.10 phone-local rule; platform may still reject).
     * Small images may ride inline as data URLs; large/video/file must
     * carry a device-local path (dataUrl="") for chunked protocol
     * upload. Invalid items are dropped only when they carry neither a
     * readable local file nor a valid inline image.
     */
    private fun validateAttachments(
        raw: List<GroupChatAttachment>,
    ): List<GroupChatAttachment> {
        val out = mutableListOf<GroupChatAttachment>()
        for (item in raw.take(ATTACH_MAX_COUNT)) {
            val name = item.name?.trim()?.take(80)?.ifEmpty { null }
            val mime = item.mimeType.trim().lowercase()
                .ifEmpty { mimeForFileName(name ?: "") }
            val kind = classifyAttachmentKind(mime, name)
            val localFile = item.localPath?.let { File(it) }?.takeIf { it.isFile }
            when {
                localFile != null -> out.add(
                    item.copy(
                        id = item.id.ifEmpty { UUID.randomUUID().toString().lowercase() }.take(64),
                        kind = kind,
                        mimeType = mime,
                        // Large/local files never inline (Mac parity).
                        dataUrl = if (kind == "image" &&
                            localFile.length() <= ATTACH_INLINE_MAX_BYTES &&
                            item.dataUrl.startsWith("data:image/")
                        ) {
                            item.dataUrl
                        } else {
                            ""
                        },
                        name = name ?: localFile.name,
                        sizeBytes = localFile.length(),
                    ),
                )
                kind == "image" && isValidGroupImageDataUrl(item.dataUrl) -> out.add(
                    item.copy(
                        id = item.id.ifEmpty { UUID.randomUUID().toString().lowercase() }.take(64),
                        kind = "image",
                        mimeType = if (mime.startsWith("image/")) mime else "image/png",
                        dataUrl = item.dataUrl.trim(),
                        name = name ?: "image-${out.size + 1}.png",
                        localPath = null,
                    ),
                )
                else -> Unit // neither local file nor inline image: drop
            }
        }
        return out
    }

    private fun isValidGroupImageDataUrl(dataUrl: String): Boolean {
        val trimmed = dataUrl.trim()
        if (!trimmed.startsWith("data:image/")) return false
        val comma = trimmed.indexOf(',')
        if (comma < 0) return false
        // ~12MB base64 ceiling; picker enforces a tighter cap upstream.
        return trimmed.length - comma <= 16_000_000
    }

    // ------------------------------------------------------------ pipelines

    private suspend fun runCommanderPipeline(
        groupId: String,
        rawContent: String,
        jobs: List<Job>,
        attachments: List<GroupChatAttachment>,
        expectedGen: Int,
    ) {
        val commanderJob = jobs[0]
        val workerJobs = jobs.drop(1)
        val g = group(groupId) ?: return
        val rolesMap = g.memberRoles.associate { it.member.keyId to it.role.trim() }
        val peers = workerJobs.map { it.member.alias to (rolesMap[it.member.key.keyId] ?: "") }

        val plan = runMemberTurn(
            groupId, commanderJob.member, commanderJob.msgId, rawContent,
            stageInstr = buildCommanderStageInstruction(
                stage = "dispatch", commanderAlias = commanderJob.member.alias, peers = peers,
            ),
            hopDepth = 0, attachments = attachments, expectedGen = expectedGen,
        )
        if (plan == null) {
            if (!cancelled(groupId, expectedGen)) {
                for (rest in workerJobs) {
                    updateMsg(groupId, rest.msgId, persist = true) {
                        it.copy(status = "error", error = "指挥官派活失败，专家任务已跳过")
                    }
                }
            }
            return
        }
        if (cancelled(groupId, expectedGen)) return

        val workerResults = coroutineScope {
            workerJobs.map { wj ->
                async {
                    val wRole = rolesMap[wj.member.key.keyId] ?: ""
                    val execInstr = buildCommanderStageInstruction(
                        stage = "execute",
                        commanderAlias = plan.first.alias,
                        peers = peers,
                        planText = plan.second,
                        workerAlias = wj.member.alias,
                        workerRole = wRole,
                    )
                    runMemberTurn(
                        groupId, wj.member, wj.msgId, rawContent,
                        stageInstr = execInstr, hopDepth = 0,
                        attachments = attachments, expectedGen = expectedGen,
                    )
                }
            }.mapNotNull { it.await() }
        }
        if (workerResults.isEmpty() || cancelled(groupId, expectedGen)) return

        val synthMsgId = UUID.randomUUID().toString().lowercase()
        appendMsg(
            groupId,
            GroupChatMessage(
                id = synthMsgId,
                role = "assistant",
                sender = plan.first.key,
                senderName = plan.first.alias,
                content = "",
                createdAtMs = nowMs(),
                status = "queued",
                stageLabel = "指挥官拍板",
                hopDepth = 0,
            ),
        )
        val synthInstr = buildCommanderStageInstruction(
            stage = "synthesize",
            commanderAlias = plan.first.alias,
            peers = peers,
            planText = plan.second,
            workerResults = workerResults.map { it.first.alias to it.second },
        )
        runMemberTurn(
            groupId, plan.first, synthMsgId, rawContent,
            stageInstr = synthInstr, hopDepth = 0,
            attachments = emptyList(), expectedGen = expectedGen,
        )
    }

    private suspend fun runReviewPipeline(
        groupId: String,
        rawContent: String,
        jobs: List<Job>,
        attachments: List<GroupChatAttachment>,
        expectedGen: Int,
    ) {
        val draftJob = jobs[0]
        val draft = runMemberTurn(
            groupId, draftJob.member, draftJob.msgId, rawContent,
            stageInstr = buildReviewStageInstruction("draft", "", draftJob.member.alias),
            hopDepth = 0, attachments = attachments, expectedGen = expectedGen,
        )
        if (draft == null) {
            if (!cancelled(groupId, expectedGen)) {
                for (rest in jobs.drop(1)) {
                    updateMsg(groupId, rest.msgId, persist = true) {
                        it.copy(status = "error", error = "初稿失败，评审已跳过")
                    }
                }
            }
            return
        }
        val hasSynth = jobs.size >= 3
        val critiqueJobs = if (hasSynth) jobs.subList(1, jobs.size - 1) else jobs.drop(1)
        val critInstr = buildReviewStageInstruction("critique", draft.second, draft.first.alias)
        val critiques = mutableListOf<Pair<String, String>>()
        for (cj in critiqueJobs) {
            if (cancelled(groupId, expectedGen)) return
            runMemberTurn(
                groupId, cj.member, cj.msgId, rawContent,
                stageInstr = critInstr, hopDepth = 0,
                attachments = attachments, expectedGen = expectedGen,
            )?.let { critiques.add(it.first.alias to it.second) }
        }
        if (hasSynth && !cancelled(groupId, expectedGen)) {
            val synthJob = jobs.last()
            val synthInstr = buildReviewStageInstruction(
                "synthesis", draft.second, draft.first.alias, critiques,
            )
            runMemberTurn(
                groupId, synthJob.member, synthJob.msgId, rawContent,
                stageInstr = synthInstr, hopDepth = 0,
                attachments = emptyList(), expectedGen = expectedGen,
            )
        }
    }

    private suspend fun runA2aChain(
        groupId: String,
        member: EligibleMember,
        msgId: String,
        rawContent: String,
        hopDepth: Int,
        visited: List<MemberKey>,
        attachments: List<GroupChatAttachment>,
        expectedGen: Int,
    ) {
        if (cancelled(groupId, expectedGen)) return
        val res = runMemberTurn(
            groupId, member, msgId, rawContent,
            stageInstr = null, hopDepth = hopDepth,
            attachments = if (hopDepth == 0) attachments else emptyList(),
            expectedGen = expectedGen,
        ) ?: return
        if (cancelled(groupId, expectedGen)) return
        val g = group(groupId) ?: return
        if (hopDepth >= g.maxRelayHops) return
        val eligible = eligibleMembers(g, stateAccess.snapshot().accounts, stateAccess.snapshot().externalAgents)
        val parsed = parseAtMentions(res.second, eligible)
        val nextKeys = parsed.mentionedKeys.filter { it !in visited }.take(2)
        for (nk in nextKeys) {
            if (cancelled(groupId, expectedGen)) return
            val nextM = eligible.firstOrNull { it.key == nk } ?: continue
            val nextMsgId = UUID.randomUUID().toString().lowercase()
            appendMsg(
                groupId,
                GroupChatMessage(
                    id = nextMsgId,
                    role = "assistant",
                    sender = nextM.key,
                    senderName = nextM.alias,
                    content = "",
                    createdAtMs = nowMs(),
                    status = "queued",
                    stageLabel = "A2A 接力 #${hopDepth + 1}",
                    hopDepth = hopDepth + 1,
                ),
            )
            val handoff = "前序成员「${res.first.alias}」向你接力：\n---\n" +
                "${res.second.take(3200)}\n---\n原始问题：$rawContent"
            runA2aChain(
                groupId, nextM, nextMsgId, handoff,
                hopDepth = hopDepth + 1, visited = visited + nk,
                attachments = emptyList(), expectedGen = expectedGen,
            )
        }
    }

    // ---------------------------------------------------------- member turn

    private sealed interface TurnOutcome {
        data class Reply(val text: String) : TurnOutcome
        /** Turn resolved without a reply (approval suspended / needs_auth / error). */
        data class Handled(val failKind: String?) : TurnOutcome
        data class FallbackDom(val reason: String? = null) : TurnOutcome
    }

    /**
     * One member turn: protocol when eligible, DOM otherwise / on
     * pre-submit fallback. Returns (member, reply) on success.
     * Turns for the same account are serialized.
     */
    private suspend fun runMemberTurn(
        groupId: String,
        member: EligibleMember,
        msgId: String,
        rawContent: String,
        stageInstr: String?,
        hopDepth: Int,
        attachments: List<GroupChatAttachment>,
        expectedGen: Int,
    ): Pair<EligibleMember, String>? {
        if (cancelled(groupId, expectedGen)) return null
        val mutex = accountTurnMutexes.getOrPut(member.key.keyId) { Mutex() }
        return mutex.withLock {
            if (cancelled(groupId, expectedGen)) return@withLock null
            if (member.key.kind != "muse") {
                return@withLock runExternalTurn(
                    groupId, member, msgId, rawContent, stageInstr,
                    hopDepth, attachments, expectedGen,
                )?.let { member to it }
            }
            val state = stateAccess.snapshot()
            val account = state.accounts.firstOrNull { it.id == member.key.id }
            val useProtocol = protocolEligible(
                member = member,
                account = account,
                globalEnabled = state.settings.protocolGroupEnabled,
                circuit = state.protocolCircuits[member.key.id],
                attachments = attachments,
                nowMs = nowMs(),
            )
            if (useProtocol && account != null) {
                when (val outcome = runProtocolTurn(
                    groupId, member, account, msgId, rawContent,
                    stageInstr, hopDepth, attachments, expectedGen,
                )) {
                    is TurnOutcome.Reply -> return@withLock member to outcome.text
                    is TurnOutcome.Handled -> return@withLock null
                    is TurnOutcome.FallbackDom -> {
                        // P1: large/video/file attachments cannot go
                        // through DOM; fail explicitly instead of
                        // silently sending text-only. The platform
                        // reason (e.g. official size limit) is shown.
                        if (attachments.any { it.needsProtocol }) {
                            val detail = outcome.reason
                                ?.takeIf { it.isNotBlank() }
                                ?.let { "（平台返回：${it.take(300)}）" } ?: ""
                            updateMsg(groupId, msgId, persist = true) {
                                it.copy(
                                    status = "error",
                                    error = "协议通道发送失败$detail，且大文件/视频附件无法经 DOM 通道发送，本条未发送（未自动降级以防附件丢失），请稍后重试",
                                    channel = "protocol",
                                    model = MUSE_DEFAULT_MODEL_LABEL,
                                )
                            }
                            return@withLock null
                        }
                    }
                }
            } else if (attachments.any { it.needsProtocol }) {
                updateMsg(groupId, msgId, persist = true) {
                    it.copy(
                        status = "error",
                        error = "大文件/视频附件需要协议通道，但该账号协议通道未启用或不可用，本条未发送",
                        channel = "protocol",
                        model = MUSE_DEFAULT_MODEL_LABEL,
                    )
                }
                return@withLock null
            }
            if (cancelled(groupId, expectedGen)) return@withLock null
            runDomTurn(
                groupId, member, msgId, rawContent,
                stageInstr, hopDepth, attachments, expectedGen,
            )?.let { member to it }
        }
    }

    /** API member turn (streaming) / CLI explicit failure. */
    private suspend fun runExternalTurn(
        groupId: String,
        member: EligibleMember,
        msgId: String,
        rawContent: String,
        stageInstr: String?,
        hopDepth: Int,
        attachments: List<GroupChatAttachment>,
        expectedGen: Int,
    ): String? {
        val g = group(groupId) ?: return null
        val agent = stateAccess.snapshot().externalAgents
            .firstOrNull { it.id == member.key.id }
        if (agent == null) {
            updateMsg(groupId, msgId, persist = true) {
                it.copy(status = "error", error = "成员未在本机配置（外部成员配置/API Key 不随同步下发，请先在本机添加该成员）")
            }
            return null
        }
        val chosenModel = g.memberModels.firstOrNull { it.member == member.key }?.model
        val effective = resolveEffectiveModel(
            kind = member.key.kind,
            chosen = chosenModel,
            configModel = agent.model,
            cliArgs = agent.args,
        )
        if (member.key.kind == "cli" || agent.kind == "local_cli") {
            updateMsg(groupId, msgId, persist = true) {
                it.copy(
                    status = "error",
                    error = "Android 不支持本地 CLI 成员执行（无本地命令运行时），请改用 API 成员或在 Mac 上派活",
                    model = effective.model,
                )
            }
            return null
        }
        if (attachments.any { it.effectiveKind != "image" }) {
            updateMsg(groupId, msgId, persist = true) {
                it.copy(
                    status = "error",
                    error = "API 成员仅支持图片附件，视频/文件附件未发送给该成员",
                    model = effective.model,
                )
            }
            return null
        }
        val (prompt, fp, incrementalIds) = promptFor(
            g, member, msgId, rawContent, stageInstr, hopDepth, "api",
        )
        // Split system/user the same way buildGroupMemberPrompt composed
        // them: system sections precede [当前问题] in the combined prompt.
        val systemPrompt = prompt.substringBefore("\n\n[当前问题]\n", "")
        val userPrompt = if (systemPrompt.isEmpty()) {
            prompt
        } else {
            prompt.substringAfter("\n\n[当前问题]\n")
                .substringBefore("\n\n（请直接回答")
        }
        updateMsg(groupId, msgId) {
            it.copy(status = "sending", error = null, model = effective.model)
        }
        return try {
            val reply = ExternalTransport.executeApiTurn(
                agent = agent,
                model = effective.model,
                systemPrompt = systemPrompt,
                history = emptyList(),
                userPrompt = userPrompt,
                attachments = attachments,
            ) { partial ->
                if (!cancelled(groupId, expectedGen)) {
                    updateMsg(groupId, msgId) {
                        it.copy(status = "streaming", content = partial, model = effective.model)
                    }
                }
            }
            if (cancelled(groupId, expectedGen)) return null
            markDelivered(groupId, member, fp, incrementalIds)
            updateMsg(groupId, msgId, persist = true) {
                it.copy(
                    status = "done", content = reply, error = null,
                    model = effective.model,
                )
            }
            reply
        } catch (e: kotlinx.coroutines.CancellationException) {
            if (!cancelled(groupId, expectedGen)) {
                updateMsg(groupId, msgId, persist = true) {
                    it.copy(status = "error", error = "已停止生成", model = effective.model)
                }
            }
            null
        } catch (e: Exception) {
            if (!cancelled(groupId, expectedGen)) {
                updateMsg(groupId, msgId, persist = true) {
                    it.copy(
                        status = "error",
                        error = e.message ?: "API 成员执行失败",
                        model = effective.model,
                    )
                }
            }
            null
        }
    }

    private fun promptFor(
        group: GroupChatRecord,
        member: EligibleMember,
        msgId: String,
        rawContent: String,
        stageInstr: String?,
        hopDepth: Int,
        channelTag: String,
    ): Triple<String, String, List<String>> {
        // (combinedPrompt, fingerprint, incrementalIds)
        val eligible = eligibleMembers(group, stateAccess.snapshot().accounts, stateAccess.snapshot().externalAgents)
        val incremental = if (stageInstr == null) {
            unseenIncrementalContext(group, member, msgId)
        } else {
            "" to emptyList()
        }
        val role = group.memberRoles.firstOrNull { it.member == member.key }?.role ?: ""
        val fp = "${group.sharedContext}|" +
            "${group.sharedSkills.filter { it.enabled }.joinToString(",") { it.name }}|" +
            "$role|$channelTag"
        val syncKey = "${group.id}|${member.key.keyId}"
        val ackVersion = group.briefAcks.firstOrNull { it.member == member.key }?.version
            ?: group.contextDelivery.firstOrNull { it.member == member.key }?.briefVersion
            ?: 0
        val prompts = buildGroupMemberPrompt(
            group = group,
            memberKey = member.key,
            memberAlias = member.alias,
            eligibleMembers = eligible,
            rawUserContent = rawContent,
            stageInstruction = stageInstr,
            includeKnowledge = member.key.kind != "muse" || contextSynced[syncKey] != fp,
            hopDepth = hopDepth,
            incrementalContext = incremental.first,
            briefSegment = briefDeliveryFor(group.brief, ackVersion).segment,
        )
        return Triple(prompts.combinedWebPrompt, fp, incremental.second)
    }

    private fun markDelivered(
        groupId: String,
        member: EligibleMember,
        fingerprint: String,
        incrementalIds: List<String>,
    ) {
        contextSynced["$groupId|${member.key.keyId}"] = fingerprint
        markContextDelivered(groupId, member.key, incrementalIds, fingerprint)
    }

    private suspend fun runProtocolTurn(
        groupId: String,
        member: EligibleMember,
        account: AccountRecord,
        msgId: String,
        rawContent: String,
        stageInstr: String?,
        hopDepth: Int,
        attachments: List<GroupChatAttachment>,
        expectedGen: Int,
    ): TurnOutcome {
        val g = group(groupId) ?: return TurnOutcome.FallbackDom()
        val otherNames = stateAccess.snapshot().groupChats
            .filter { it.id != groupId }.map { it.name }
        val title = protocolSessionTitle(g, otherNames)
        val (prompt, fp, incrementalIds) = promptFor(
            g, member, msgId, rawContent, stageInstr, hopDepth, "protocol:$title",
        )

        val attachDir = File(filesDir, "protocol-attach-$msgId")
        val attachPaths = mutableListOf<String>()
        if (attachments.isNotEmpty()) {
            attachDir.mkdirs()
            restrictDir(attachDir)
            attachments.forEachIndexed { i, att ->
                // P1: large/video/file attachments pass their local path
                // (copied under the original name so the sidecar derives
                // mime/name correctly) and stream in fs/write chunks
                // inside the sidecar. Small inline images decode as before.
                val safeName = (att.name ?: "attach-$i")
                    .replace(Regex("[^A-Za-z0-9._-]"), "_")
                    .take(80)
                    .ifEmpty { "attach-$i" }
                val destName = if (safeName.contains('.')) safeName else "$safeName.bin"
                val dest = File(attachDir, destName)
                val local = att.localPath?.let { File(it) }?.takeIf { it.isFile }
                val ok = runCatching {
                    when {
                        local != null -> {
                            local.copyTo(dest, overwrite = true)
                            // Hash verification before upload: a changed
                            // file must fail explicitly, never upload
                            // different bytes than the message records.
                            val expected = att.sha256
                            if (!expected.isNullOrBlank()) {
                                val actual = CheckpointStore.sha256Hex(dest)
                                require(actual.equals(expected, ignoreCase = true)) {
                                    "附件哈希校验失败（${att.name ?: destName}），文件可能已损坏，未发送"
                                }
                            }
                            true
                        }
                        att.dataUrl.contains(",") -> {
                            val bytes = java.util.Base64.getMimeDecoder()
                                .decode(att.dataUrl.substringAfter(","))
                            dest.writeBytes(bytes)
                            true
                        }
                        else -> false
                    }
                }.getOrElse { e ->
                    updateMsg(groupId, msgId, persist = true) {
                        it.copy(
                            status = "error",
                            error = e.message ?: "附件读取失败，未发送",
                            channel = "protocol",
                            model = MUSE_DEFAULT_MODEL_LABEL,
                        )
                    }
                    return TurnOutcome.Handled(null)
                }
                if (ok) {
                    restrictFile(dest)
                    attachPaths.add(dest.absolutePath)
                }
            }
            if (attachPaths.size != attachments.size) {
                updateMsg(groupId, msgId, persist = true) {
                    it.copy(
                        status = "error",
                        error = "附件读取失败（本地文件缺失），未发送",
                        channel = "protocol",
                        model = MUSE_DEFAULT_MODEL_LABEL,
                    )
                }
                runCatching { attachDir.deleteRecursively() }
                return TurnOutcome.Handled(null)
            }
        }
        val mediaDir = File(filesDir, "protocol-media-$msgId").apply { mkdirs() }
        restrictDir(mediaDir)

        try {
            updateMsg(groupId, msgId) {
                it.copy(status = "sending", error = null, channel = "protocol")
            }
            for (attempt in 1..PROTOCOL_MAX_PRE_SUBMIT_ATTEMPTS) {
                if (cancelled(groupId, expectedGen)) return TurnOutcome.Handled(null)
                val args = mutableListOf(
                    "send", "--account-uuid", member.key.id, "--title", title,
                    "--media-out-dir", mediaDir.absolutePath,
                )
                for (p in attachPaths) {
                    args.add("--attach"); args.add(p)
                }
                val res = sidecar.run(
                    account = account,
                    args = args,
                    prompt = prompt,
                    timeoutMs = 600_000,
                    onProgress = { partial ->
                        if (!cancelled(groupId, expectedGen)) {
                            updateMsg(groupId, msgId) {
                                it.copy(status = "streaming", content = partial, channel = "protocol")
                            }
                        }
                    },
                    onCheckpoint = { cp ->
                        if (cp.submitted) {
                            checkpointStore.write(
                                msgId = msgId, groupId = groupId,
                                accountId = member.key.id, title = title,
                                nodeId = cp.nodeId, sessionId = cp.sessionId,
                                prompt = prompt, nowMs = nowMs(),
                            )
                            updateMsg(groupId, msgId) {
                                it.copy(status = "streaming", channel = "protocol")
                            }
                        }
                    },
                )
                if (cancelled(groupId, expectedGen)) {
                    if (!res.submittedUnconfirmed) checkpointStore.delete(msgId)
                    return TurnOutcome.Handled(null)
                }
                val checkpoints = res.checkpoints.map {
                    CheckpointEvent(it.submitted, it.nodeId, it.sessionId)
                }
                when (decideProtocolOutcome(res.kind, checkpoints, attempt)) {
                    ProtocolDecision.DELIVER -> {
                        circuitRecordSuccess(member.key.id)
                        checkpointStore.delete(msgId)
                        markDelivered(groupId, member, fp, incrementalIds)
                        val sid = sessionIdFromThreadUrl(
                            res.json?.get("thread_url")?.jsonPrimitive?.contentOrNull,
                        ) ?: res.lastSessionId
                        if (sid != null) recordProtocolSession(groupId, member.key, sid, title)
                        var reply = res.json?.get("reply_text")?.jsonPrimitive?.contentOrNull ?: ""
                        val artifacts = storeProtocolArtifacts(msgId, mediaArray(res.json))
                        if (reply.isEmpty() && artifacts.isNotEmpty()) {
                            reply = if (artifacts.any { it.kind == "video" }) {
                                "（已生成视频，见下方）"
                            } else {
                                "（已生成图片，见下方）"
                            }
                        }
                        updateMsg(groupId, msgId, persist = true) {
                            it.copy(
                                status = "done", content = reply, error = null,
                                artifacts = artifacts.ifEmpty { null },
                                channel = "protocol", protocolApproval = null,
                                model = MUSE_DEFAULT_MODEL_LABEL,
                            )
                        }
                        return TurnOutcome.Reply(reply)
                    }
                    ProtocolDecision.SUSPEND_APPROVAL -> {
                        circuitRecordSuccess(member.key.id)
                        checkpointStore.delete(msgId)
                        markDelivered(groupId, member, fp, incrementalIds)
                        val sid = sessionIdFromThreadUrl(
                            res.json?.get("thread_url")?.jsonPrimitive?.contentOrNull,
                        ) ?: res.lastSessionId
                        if (sid != null) recordProtocolSession(groupId, member.key, sid, title)
                        var approval = decodeApproval(res.json?.get("approval") as? JsonObject)
                        if (approval != null) {
                            approval = approval.copy(
                                sessionId = sid ?: approval.conversationId,
                                receivedAtMs = nowMs(),
                            )
                        }
                        val partial = res.json?.get("partial_text")
                            ?.jsonPrimitive?.contentOrNull ?: ""
                        updateMsg(groupId, msgId, persist = true) {
                            it.copy(
                                status = "waiting_approval", content = partial,
                                error = null, channel = "protocol",
                                protocolApproval = approval,
                                model = MUSE_DEFAULT_MODEL_LABEL,
                            )
                        }
                        return TurnOutcome.Handled("waiting_approval")
                    }
                    ProtocolDecision.SURFACE_NEEDS_AUTH -> {
                        checkpointStore.delete(msgId)
                        updateMsg(groupId, msgId, persist = true) {
                            it.copy(
                                status = "needs_auth",
                                error = "登录已过期（协议通道），请打开该账号重新登录后再试",
                                channel = "protocol",
                            )
                        }
                        return TurnOutcome.Handled("needs_auth")
                    }
                    ProtocolDecision.RECONCILE_HISTORY -> {
                        updateMsg(groupId, msgId) {
                            it.copy(
                                status = "streaming",
                                content = "已提交，正在对账确认回复…",
                                channel = "protocol",
                            )
                        }
                        val (found, reply) = reconcileHistory(
                            account, title, res.lastNodeId, attempts = 6,
                        )
                        if (found && !reply.isNullOrEmpty()) {
                            circuitRecordSuccess(member.key.id)
                            checkpointStore.delete(msgId)
                            markDelivered(groupId, member, fp, incrementalIds)
                            res.lastSessionId?.let {
                                recordProtocolSession(groupId, member.key, it, title)
                            }
                            updateMsg(groupId, msgId, persist = true) {
                                it.copy(
                                    status = "done", content = reply, error = null,
                                    channel = "protocol", protocolApproval = null,
                                )
                            }
                            return TurnOutcome.Reply(reply)
                        }
                        updateMsg(groupId, msgId, persist = true) {
                            it.copy(
                                status = "error",
                                error = if (found) {
                                    "消息已送达但回复未完成（已对账，未自动重发以防重复），请稍后重试本条或前往该账号页确认"
                                } else {
                                    "发送结果未确认（已对账未找到该消息，未自动重发以防重复），请前往该账号页确认后再重试"
                                },
                                channel = "protocol",
                            )
                        }
                        return TurnOutcome.Handled(null)
                    }
                    ProtocolDecision.RETRY_PROTOCOL -> {
                        circuitRecordFailure(member.key.id)
                        checkpointStore.delete(msgId)
                        continue
                    }
                    ProtocolDecision.FALLBACK_DOM -> {
                        circuitRecordFailure(member.key.id)
                        checkpointStore.delete(msgId)
                        return TurnOutcome.FallbackDom(
                            res.json?.get("error")?.jsonPrimitive?.contentOrNull,
                        )
                    }
                }
            }
            return TurnOutcome.FallbackDom()
        } finally {
            runCatching { attachDir.deleteRecursively() }
            runCatching { mediaDir.deleteRecursively() }
        }
    }

    private suspend fun runDomTurn(
        groupId: String,
        member: EligibleMember,
        msgId: String,
        rawContent: String,
        stageInstr: String?,
        hopDepth: Int,
        attachments: List<GroupChatAttachment>,
        expectedGen: Int,
    ): String? {
        val g = group(groupId) ?: return null
        val account = stateAccess.snapshot().accounts
            .firstOrNull { it.id == member.key.id } ?: run {
            updateMsg(groupId, msgId, persist = true) {
                it.copy(status = "error", error = "成员账号不存在", channel = "dom")
            }
            return null
        }
        val (prompt, fp, incrementalIds) = promptFor(
            g, member, msgId, rawContent, stageInstr, hopDepth, "dom",
        )
        updateMsg(groupId, msgId) {
            it.copy(status = "sending", error = null, channel = "dom")
        }
        return try {
            val reply = dom.domTurn(account, prompt, attachments) { partial ->
                if (!cancelled(groupId, expectedGen)) {
                    updateMsg(groupId, msgId) {
                        it.copy(status = "streaming", content = partial, channel = "dom")
                    }
                }
            }
            if (cancelled(groupId, expectedGen)) return null
            markDelivered(groupId, member, fp, incrementalIds)
            updateMsg(groupId, msgId, persist = true) {
                it.copy(
                    status = "done", content = reply, error = null,
                    channel = "dom", protocolApproval = null,
                    model = MUSE_DEFAULT_MODEL_LABEL,
                )
            }
            reply
        } catch (e: DomException) {
            if (!cancelled(groupId, expectedGen)) {
                updateMsg(groupId, msgId, persist = true) {
                    it.copy(status = "error", error = e.message, channel = "dom")
                }
            }
            null
        } catch (e: Exception) {
            if (!cancelled(groupId, expectedGen)) {
                updateMsg(groupId, msgId, persist = true) {
                    it.copy(
                        status = "error",
                        error = "DOM 通道失败：${e.message ?: e.javaClass.simpleName}",
                        channel = "dom",
                    )
                }
            }
            null
        }
    }

    // ------------------------------------------------------------- approval

    /**
     * User-driven approval decision. Never auto-approved anywhere: the
     * decision must be one of the persisted approval's own options, the
     * card is re-checked as still pending, then approve-resume runs and
     * may suspend again on a follow-up card. Returns error or null.
     */
    suspend fun decideApproval(groupId: String, msgId: String, decision: String): String? {
        val g = group(groupId) ?: return "未找到群聊"
        val msg = g.messages.firstOrNull { it.id == msgId } ?: return "未找到待确认消息"
        val approval = msg.protocolApproval ?: return "未找到待确认的协议审批"
        val sender = msg.sender
        if (sender == null || sender.kind != "muse") return "未找到待确认的协议审批"
        if (!isValidApprovalDecision(approval.options, decision)) {
            return "该决策不在确认卡选项中，已拒绝"
        }
        val account = stateAccess.snapshot().accounts
            .firstOrNull { it.id == sender.id } ?: return "成员账号不存在"
        val otherNames = stateAccess.snapshot().groupChats
            .filter { it.id != groupId }.map { it.name }
        val title = protocolSessionTitle(g, otherNames)
        val sessionId = approval.sessionId ?: approval.conversationId ?: ""

        val pending = sidecar.run(
            account = account,
            args = listOf(
                "pending-approvals", "--account-uuid", sender.id, "--title", title,
                "--approval-id", approval.approvalId,
            ),
            timeoutMs = 60_000,
        )
        val present = pending.json?.get("approval_id_present")
            ?.jsonPrimitive?.contentOrNull
        if (pending.kind == "ok" && present == "false") {
            updateMsg(groupId, msgId, persist = true) {
                it.copy(
                    status = "error",
                    error = "确认卡已失效或已被处理，本轮已中断，可重试本条消息",
                    channel = "protocol", protocolApproval = null,
                )
            }
            return null
        }

        updateMsg(groupId, msgId, persist = true) {
            it.copy(status = "streaming", error = null, channel = "protocol")
        }
        val mediaDir = File(filesDir, "protocol-media-$msgId").apply { mkdirs() }
        restrictDir(mediaDir)
        try {
            val args = mutableListOf(
                "approve-resume", "--account-uuid", sender.id,
                "--session-id", sessionId, "--approval-id", approval.approvalId,
                "--decision", decision, "--media-out-dir", mediaDir.absolutePath,
            )
            approval.messageRevision?.let {
                args.add("--message-revision"); args.add(it.toString())
            }
            if (decision == "allow_always" && !approval.allowAlwaysScope.isNullOrEmpty()) {
                args.add("--allow-always-scope"); args.add(approval.allowAlwaysScope)
            }
            val res = sidecar.run(
                account = account,
                args = args,
                timeoutMs = 600_000,
                onProgress = { partial ->
                    updateMsg(groupId, msgId) {
                        it.copy(status = "streaming", content = partial, channel = "protocol")
                    }
                },
            )
            when (res.kind) {
                "ok" -> {
                    var reply = res.json?.get("reply_text")?.jsonPrimitive?.contentOrNull ?: ""
                    val artifacts = storeProtocolArtifacts(msgId, mediaArray(res.json))
                    if (reply.isEmpty() && artifacts.isNotEmpty()) {
                        reply = "（已生成图片，见下方）"
                    }
                    updateMsg(groupId, msgId, persist = true) {
                        it.copy(
                            status = "done", content = reply, error = null,
                            artifacts = artifacts.ifEmpty { null },
                            channel = "protocol", protocolApproval = null,
                            model = MUSE_DEFAULT_MODEL_LABEL,
                        )
                    }
                }
                "needs_approval" -> {
                    var next = decodeApproval(res.json?.get("approval") as? JsonObject)
                    if (next != null) {
                        next = next.copy(
                            sessionId = sessionIdFromThreadUrl(
                                res.json?.get("thread_url")?.jsonPrimitive?.contentOrNull,
                            ) ?: sessionId,
                            receivedAtMs = nowMs(),
                        )
                    }
                    val partial = res.json?.get("partial_text")
                        ?.jsonPrimitive?.contentOrNull ?: ""
                    updateMsg(groupId, msgId, persist = true) {
                        it.copy(
                            status = "waiting_approval", content = partial,
                            error = null, channel = "protocol",
                            protocolApproval = next,
                            model = MUSE_DEFAULT_MODEL_LABEL,
                        )
                    }
                }
                "needs_auth" -> updateMsg(groupId, msgId, persist = true) {
                    it.copy(
                        status = "needs_auth",
                        error = "登录已过期（协议通道），请打开该账号重新登录后再试",
                        channel = "protocol",
                    )
                }
                else -> updateMsg(groupId, msgId, persist = true) {
                    it.copy(
                        status = "error",
                        error = "审批恢复失败（未自动重发），可重试本条消息",
                        channel = "protocol", protocolApproval = null,
                    )
                }
            }
        } finally {
            runCatching { mediaDir.deleteRecursively() }
        }
        return null
    }

    // ------------------------------------------------- retry / stop / launch

    suspend fun retryMessage(groupId: String, msgId: String): String? {
        val g = group(groupId) ?: return "未找到群聊"
        val idx = g.messages.indexOfFirst { it.id == msgId && it.role == "assistant" }
        if (idx < 0) return "未找到可重试消息"
        val msg = g.messages[idx]
        val sender = msg.sender ?: return "未找到可重试消息"
        val origUser = g.messages.subList(0, idx).lastOrNull { it.role == "user" }
        val userContent = origUser?.content ?: ""
        val attachments = origUser?.attachments.orEmpty()
        if (userContent.isBlank() && attachments.isEmpty()) return "缺少原始提问"
        val promptText = effectiveGroupPrompt(userContent, origUser?.quote, attachments.isNotEmpty())
        updateMsg(groupId, msgId, persist = true) {
            it.copy(
                status = "queued", content = "", error = null,
                protocolApproval = null, channel = null,
            )
        }
        checkpointStore.delete(msgId)
        val member = EligibleMember(sender, msg.senderName)
        runMemberTurn(
            groupId, member, msgId, promptText,
            stageInstr = null, hopDepth = msg.hopDepth ?: 0,
            attachments = attachments, expectedGen = gen(groupId),
        )
        return null
    }

    fun stopGroup(groupId: String) {
        groupRunGen[groupId] = gen(groupId) + 1
        updateGroup(groupId, persist = true) { g ->
            g.copy(
                messages = g.messages.map { m ->
                    if (m.role == "assistant" &&
                        m.status in setOf("queued", "sending", "streaming", "waiting_approval")
                    ) {
                        m.copy(status = "stopped", error = null, protocolApproval = null)
                    } else {
                        m
                    }
                },
            )
        }
    }

    /**
     * Crash reconciliation on launch: for each persisted checkpoint whose
     * message is still in-flight, history-check by node_id; recover the
     * reply or mark the message error — never resend.
     */
    suspend fun reconcileCheckpointsOnLaunch() {
        val records = checkpointStore.list()
        if (records.isEmpty()) return
        for (rec in records) {
            if (rec.groupId.startsWith("direct:")) continue // DirectDispatcher owns these
            val msg = group(rec.groupId)?.messages?.firstOrNull { it.id == rec.msgId }
            if (msg == null || msg.status !in setOf("sending", "streaming", "queued")) {
                checkpointStore.delete(rec.msgId)
                continue
            }
            val account = stateAccess.snapshot().accounts
                .firstOrNull { it.id == rec.accountId }
            if (account == null) continue
            val (found, reply) = reconcileHistory(account, rec.title, rec.nodeId, attempts = 3)
            if (found && !reply.isNullOrEmpty()) {
                updateMsg(rec.groupId, rec.msgId, persist = true) {
                    it.copy(
                        status = "done", content = reply, error = null,
                        channel = "protocol", protocolApproval = null,
                    )
                }
                checkpointStore.delete(rec.msgId)
            } else {
                updateMsg(rec.groupId, rec.msgId, persist = true) {
                    it.copy(
                        status = "error",
                        error = "上次发送结果未确认（已对账，未自动重发以防重复），请前往该账号页确认后再重试",
                        channel = "protocol",
                    )
                }
                // Keep the checkpoint file for manual follow-up (Mac parity).
            }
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
                account = account,
                args = args,
                marker = nodeId ?: " ",
                timeoutMs = 60_000,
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

    // ------------------------------------------------------------ artifacts

    private fun mediaArray(json: JsonObject?): List<JsonObject> {
        val arr = json?.get("media") as? JsonArray ?: return emptyList()
        return arr.mapNotNull { it as? JsonObject }
    }

    /**
     * Move sidecar-saved media into filesDir/artifacts and build records
     * carrying only localPath + sha256 + size + mime (+ small dataUrl for
     * preview / milestone-C sync). Never a raw URL.
     */
    private fun storeProtocolArtifacts(
        msgId: String,
        media: List<JsonObject>,
    ): List<GroupArtifact> = ArtifactStore.store(filesDir, msgId, media, nowMs())

    private fun decodeApproval(raw: JsonObject?): GroupApprovalRecord? {
        if (raw == null) return null
        return runCatching {
            MuseJson.decodeFromJsonElement(GroupApprovalRecord.serializer(), raw)
        }.getOrNull()
    }

    private fun restrictDir(dir: File) {
        runCatching {
            dir.setReadable(false, false); dir.setReadable(true, true)
            dir.setWritable(false, false); dir.setWritable(true, true)
            dir.setExecutable(false, false); dir.setExecutable(true, true)
        }
    }

    private fun restrictFile(file: File) {
        runCatching {
            file.setReadable(false, false); file.setReadable(true, true)
            file.setWritable(false, false); file.setWritable(true, true)
            file.setExecutable(false, false)
        }
    }
}
