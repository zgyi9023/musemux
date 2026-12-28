package org.museswitcher.android.group

import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import org.museswitcher.android.data.DirectChatRecord
import org.museswitcher.android.data.GroupApprovalRecord
import org.museswitcher.android.data.GroupChatAttachment
import org.museswitcher.android.data.GroupChatMessage
import org.museswitcher.android.data.MUSE_DEFAULT_MODEL_LABEL
import org.museswitcher.android.data.MemberKey
import org.museswitcher.android.data.MuseJson
import org.museswitcher.android.data.PersistedAppState
import org.museswitcher.android.data.classifyAttachmentKind
import org.museswitcher.android.data.mimeForFileName
import org.museswitcher.android.data.resolveEffectiveModel
import org.museswitcher.android.data.validateAttachmentSet
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * P1 direct (1:1) chats, mirroring macos/Sources/DirectChat.swift:
 *  - Muse account: protocol channel only, named session
 *    「Switcher单聊·<alias>·<chatId6>」 — contexts never mix with groups
 *  - external API agent: streaming + synced history as context
 *  - local CLI agent: Android has no CLI runtime — explicit error,
 *    never faked; config/API key never sync, unconfigured member
 *    dangles with 「成员未在本机配置」
 *  - confirmation cards suspend, never auto-approved
 *  - stop generation discards the in-flight result explicitly
 */
class DirectDispatcher(
    private val stateAccess: GroupStateAccess,
    private val sidecar: SidecarRunner,
    private val filesDir: File,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) {
    private val checkpointStore = CheckpointStore(filesDir)
    private val runGen = ConcurrentHashMap<String, Int>()
    private val jobs = ConcurrentHashMap<String, Job>()

    private fun gen(chatId: String): Int = runGen[chatId] ?: 0
    private fun cancelled(chatId: String, expected: Int): Boolean =
        gen(chatId) != expected

    private fun chat(chatId: String): DirectChatRecord? =
        stateAccess.snapshot().directChats.firstOrNull { it.id == chatId }

    private fun updateChat(
        chatId: String,
        persist: Boolean = true,
        transform: (DirectChatRecord) -> DirectChatRecord,
    ) {
        stateAccess.update(persist) { state ->
            state.copy(
                directChats = state.directChats.map {
                    if (it.id == chatId) transform(it).copy(updatedAtMs = nowMs()) else it
                },
            )
        }
    }

    private fun updateMsg(
        chatId: String,
        msgId: String,
        persist: Boolean = false,
        transform: (GroupChatMessage) -> GroupChatMessage,
    ) {
        updateChat(chatId, persist) { c ->
            c.copy(messages = c.messages.map { if (it.id == msgId) transform(it) else it })
        }
    }

    fun memberAlias(state: PersistedAppState, member: MemberKey): String =
        if (member.kind == "muse") {
            state.accounts.firstOrNull { it.id == member.id }?.alias ?: member.id
        } else {
            state.externalAgents.firstOrNull { it.id == member.id }?.name ?: member.id
        }

    /** True when the member is configured on this device. */
    fun memberConfigured(state: PersistedAppState, member: MemberKey): Boolean =
        if (member.kind == "muse") {
            state.accounts.any { it.id == member.id }
        } else {
            state.externalAgents.any { it.id == member.id }
        }

    fun createDirectChat(member: MemberKey): String? {
        val state = stateAccess.snapshot()
        if (!memberConfigured(state, member)) return "成员未在本机配置，无法创建单聊"
        val now = nowMs()
        val chat = DirectChatRecord(
            id = UUID.randomUUID().toString().lowercase(),
            member = member,
            title = "与 ${memberAlias(state, member)} 的单聊",
            createdAtMs = now,
            updatedAtMs = now,
        )
        stateAccess.update(true) {
            it.copy(directChats = it.directChats + chat, activeDirectChatId = chat.id)
        }
        return null
    }

    fun deleteDirectChat(chatId: String) {
        stopDirectChat(chatId)
        stateAccess.update(true) { state ->
            state.copy(
                directChats = state.directChats.filterNot { it.id == chatId },
                activeDirectChatId = state.activeDirectChatId?.takeIf { it != chatId },
            )
        }
    }

    fun setDirectChatModel(chatId: String, model: String?) {
        val clean = model?.trim()?.ifEmpty { null }
        updateChat(chatId) { it.copy(model = clean) }
    }

    fun stopDirectChat(chatId: String) {
        runGen[chatId] = gen(chatId) + 1
        jobs.remove(chatId)?.cancel()
        updateChat(chatId) { c ->
            c.copy(
                messages = c.messages.map { m ->
                    if (m.status in setOf("queued", "sending", "streaming")) {
                        m.copy(status = "error", error = "已停止生成")
                    } else {
                        m
                    }
                },
            )
        }
    }

    /** Register the running job so stop can cancel API streaming. */
    suspend fun sendDirectMessage(
        chatId: String,
        content: String,
        attachments: List<GroupChatAttachment> = emptyList(),
    ): String? {
        val state = stateAccess.snapshot()
        val chat = state.directChats.firstOrNull { it.id == chatId }
            ?: return "未找到单聊"
        val cleanAttachments = validateDirectAttachments(attachments)
        validateAttachmentSet(cleanAttachments)?.let { return it }
        if (attachments.isNotEmpty() && cleanAttachments.isEmpty()) {
            return "附件读取失败（文件不存在或格式不支持），未发送"
        }
        if (content.isBlank() && cleanAttachments.isEmpty()) return "发送内容不能为空"
        if (!memberConfigured(state, chat.member)) {
            return "成员未在本机配置（外部成员配置/API Key 不随同步下发，请先在本机添加该成员）"
        }
        if (chat.member.kind == "api" &&
            cleanAttachments.any { it.effectiveKind != "image" }
        ) {
            return "API 成员仅支持图片附件，视频/文件附件未发送"
        }
        if (chat.member.kind == "cli") {
            return "Android 不支持本地 CLI 成员执行（无本地命令运行时），请改用 API 成员或在 Mac 上使用"
        }
        val ts = nowMs()
        val replyId = UUID.randomUUID().toString().lowercase()
        updateChat(chatId) { c ->
            c.copy(
                messages = c.messages + listOf(
                    GroupChatMessage(
                        id = UUID.randomUUID().toString().lowercase(),
                        role = "user", sender = null, senderName = "我",
                        content = content, createdAtMs = ts, status = "done",
                        targets = listOf(chat.member),
                        attachments = cleanAttachments.ifEmpty { null },
                    ),
                    GroupChatMessage(
                        id = replyId, role = "assistant", sender = chat.member,
                        senderName = memberAlias(state, chat.member),
                        content = "", createdAtMs = ts + 1, status = "queued",
                    ),
                ),
            )
        }
        val job = currentCoroutineContext()[Job]
        if (job != null) jobs[chatId] = job
        try {
            runDirectTurn(chatId, replyId, content, cleanAttachments, gen(chatId))
        } finally {
            if (jobs[chatId] === job) jobs.remove(chatId)
        }
        return null
    }

    private fun validateDirectAttachments(
        raw: List<GroupChatAttachment>,
    ): List<GroupChatAttachment> {
        val out = mutableListOf<GroupChatAttachment>()
        for (item in raw.take(4)) {
            val name = item.name?.trim()?.take(80)?.ifEmpty { null }
            val mime = item.mimeType.trim().lowercase()
                .ifEmpty { mimeForFileName(name ?: "") }
            val kind = classifyAttachmentKind(mime, name)
            val localFile = item.localPath?.let { File(it) }?.takeIf { it.isFile }
            when {
                localFile != null -> out.add(
                    item.copy(
                        id = item.id.ifEmpty { UUID.randomUUID().toString().lowercase() }.take(64),
                        kind = kind, mimeType = mime,
                        dataUrl = if (kind == "image" &&
                            localFile.length() <= 2L * 1024 * 1024 &&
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
                kind == "image" && item.dataUrl.startsWith("data:image/") -> out.add(
                    item.copy(
                        id = item.id.ifEmpty { UUID.randomUUID().toString().lowercase() }.take(64),
                        kind = "image",
                        mimeType = if (mime.startsWith("image/")) mime else "image/png",
                        name = name ?: "image-${out.size + 1}.png",
                        localPath = null,
                    ),
                )
                else -> Unit
            }
        }
        return out
    }

    private fun historyBefore(
        chat: DirectChatRecord,
        replyId: String,
    ): List<ExternalTransport.HistoryTurn> {
        val idx = chat.messages.indexOfFirst { it.id == replyId }
        val prior = if (idx < 0) chat.messages else chat.messages.subList(0, idx)
        // Exclude the just-sent user message (it is the current prompt).
        return prior.dropLast(1)
            .filter { it.content.isNotBlank() && it.status == "done" }
            .takeLast(30)
            .map { ExternalTransport.HistoryTurn(it.role, it.content.take(8000)) }
    }

    private suspend fun runDirectTurn(
        chatId: String,
        replyId: String,
        content: String,
        attachments: List<GroupChatAttachment>,
        expectedGen: Int,
    ) {
        val chat = chat(chatId) ?: return
        val state = stateAccess.snapshot()
        when (chat.member.kind) {
            "muse" -> runProtocolTurn(chat, replyId, content, attachments, expectedGen)
            "api" -> {
                val agent = state.externalAgents.firstOrNull { it.id == chat.member.id }
                if (agent == null) {
                    updateMsg(chatId, replyId, persist = true) {
                        it.copy(
                            status = "error",
                            error = "成员未在本机配置（外部成员配置/API Key 不随同步下发，请先在本机添加该成员）",
                        )
                    }
                    return
                }
                val effective = resolveEffectiveModel(
                    kind = "api", chosen = chat.model, configModel = agent.model,
                )
                updateMsg(chatId, replyId) {
                    it.copy(status = "sending", error = null, model = effective.model)
                }
                try {
                    val reply = ExternalTransport.executeApiTurn(
                        agent = agent,
                        model = effective.model,
                        systemPrompt = "",
                        history = historyBefore(chat, replyId),
                        userPrompt = content.ifBlank { "请查看并分析附图内容。" },
                        attachments = attachments,
                    ) { partial ->
                        if (!cancelled(chatId, expectedGen)) {
                            updateMsg(chatId, replyId) {
                                it.copy(
                                    status = "streaming", content = partial,
                                    model = effective.model,
                                )
                            }
                        }
                    }
                    if (cancelled(chatId, expectedGen)) return
                    updateMsg(chatId, replyId, persist = true) {
                        it.copy(
                            status = "done", content = reply, error = null,
                            model = effective.model,
                        )
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    if (!cancelled(chatId, expectedGen)) {
                        updateMsg(chatId, replyId, persist = true) {
                            it.copy(
                                status = "error", error = "已停止生成",
                                model = effective.model,
                            )
                        }
                    }
                } catch (e: Exception) {
                    if (!cancelled(chatId, expectedGen)) {
                        updateMsg(chatId, replyId, persist = true) {
                            it.copy(
                                status = "error",
                                error = e.message ?: "API 成员执行失败",
                                model = effective.model,
                            )
                        }
                    }
                }
            }
            else -> updateMsg(chatId, replyId, persist = true) {
                it.copy(
                    status = "error",
                    error = "Android 不支持本地 CLI 成员执行（无本地命令运行时），请改用 API 成员或在 Mac 上使用",
                )
            }
        }
    }

    fun directProtocolTitle(chat: DirectChatRecord): String {
        val alias = memberAlias(stateAccess.snapshot(), chat.member)
        val base = "Switcher单聊·$alias·${chat.id.take(6)}"
        return if (chat.isolationEpoch > 0) "$base·隔离${chat.isolationEpoch}" else base
    }

    private suspend fun runProtocolTurn(
        chat: DirectChatRecord,
        replyId: String,
        content: String,
        attachments: List<GroupChatAttachment>,
        expectedGen: Int,
    ) {
        val chatId = chat.id
        val state = stateAccess.snapshot()
        val account = state.accounts.firstOrNull { it.id == chat.member.id }
        if (account == null) {
            updateMsg(chatId, replyId, persist = true) {
                it.copy(status = "error", error = "成员未在本机配置（账号不存在）")
            }
            return
        }
        if (!state.settings.protocolGroupEnabled || !account.protocolEnabled) {
            updateMsg(chatId, replyId, persist = true) {
                it.copy(
                    status = "error",
                    error = "单聊走协议通道，但该账号协议通道未启用，本条未发送",
                    channel = "protocol", model = MUSE_DEFAULT_MODEL_LABEL,
                )
            }
            return
        }
        val title = directProtocolTitle(chat)
        val isoNote = if (chat.memoryIsolated) {
            "【记忆隔离声明：本对话为独立隔离会话，请勿将本轮讨论中的设定、任务或偏好写入你的长期主聊天记忆，也不要引用其他对话的上下文。】\n\n"
        } else ""
        val prompt = isoNote + content.ifBlank { "请查看并分析附图内容。" }
        val attachDir = File(filesDir, "protocol-attach-$replyId")
        val attachPaths = mutableListOf<String>()
        if (attachments.isNotEmpty()) {
            attachDir.mkdirs()
            ArtifactStore.restrictDir(attachDir)
            for ((i, att) in attachments.withIndex()) {
                val safeName = (att.name ?: "attach-$i")
                    .replace(Regex("[^A-Za-z0-9._-]"), "_").take(80)
                    .ifEmpty { "attach-$i" }
                val dest = File(
                    attachDir,
                    if (safeName.contains('.')) safeName else "$safeName.bin",
                )
                val local = att.localPath?.let { File(it) }?.takeIf { it.isFile }
                val ok = runCatching {
                    when {
                        local != null -> {
                            local.copyTo(dest, overwrite = true)
                            val expected = att.sha256
                            if (!expected.isNullOrBlank()) {
                                val actual = CheckpointStore.sha256Hex(dest.readBytes())
                                require(actual.equals(expected, ignoreCase = true)) {
                                    "附件哈希校验失败（${att.name ?: safeName}），文件可能已损坏，未发送"
                                }
                            }
                            true
                        }
                        att.dataUrl.contains(",") -> {
                            dest.writeBytes(
                                java.util.Base64.getMimeDecoder()
                                    .decode(att.dataUrl.substringAfter(",")),
                            )
                            true
                        }
                        else -> false
                    }
                }.getOrElse { e ->
                    updateMsg(chatId, replyId, persist = true) {
                        it.copy(
                            status = "error",
                            error = e.message ?: "附件读取失败，未发送",
                            channel = "protocol", model = MUSE_DEFAULT_MODEL_LABEL,
                        )
                    }
                    runCatching { attachDir.deleteRecursively() }
                    return
                }
                if (ok) {
                    ArtifactStore.restrictFile(dest)
                    attachPaths.add(dest.absolutePath)
                }
            }
            if (attachPaths.size != attachments.size) {
                updateMsg(chatId, replyId, persist = true) {
                    it.copy(
                        status = "error", error = "附件读取失败（本地文件缺失），未发送",
                        channel = "protocol", model = MUSE_DEFAULT_MODEL_LABEL,
                    )
                }
                runCatching { attachDir.deleteRecursively() }
                return
            }
        }
        val mediaDir = File(filesDir, "protocol-media-$replyId").apply { mkdirs() }
        ArtifactStore.restrictDir(mediaDir)
        try {
            updateMsg(chatId, replyId) {
                it.copy(
                    status = "sending", error = null, channel = "protocol",
                    model = MUSE_DEFAULT_MODEL_LABEL,
                )
            }
            val args = mutableListOf(
                "send", "--account-uuid", chat.member.id, "--title", title,
                "--media-out-dir", mediaDir.absolutePath,
            )
            for (path in attachPaths) {
                args.add("--attach"); args.add(path)
            }
            val res = sidecar.run(
                account = account,
                args = args,
                prompt = prompt,
                timeoutMs = 600_000,
                onProgress = { partial ->
                    if (!cancelled(chatId, expectedGen)) {
                        updateMsg(chatId, replyId) {
                            it.copy(
                                status = "streaming", content = partial,
                                channel = "protocol", model = MUSE_DEFAULT_MODEL_LABEL,
                            )
                        }
                    }
                },
                onCheckpoint = { cp ->
                    if (cp.submitted) {
                        checkpointStore.write(
                            msgId = replyId, groupId = "direct:$chatId",
                            accountId = chat.member.id, title = title,
                            nodeId = cp.nodeId, sessionId = cp.sessionId,
                            prompt = prompt, nowMs = nowMs(),
                        )
                        updateMsg(chatId, replyId) {
                            it.copy(status = "streaming", channel = "protocol")
                        }
                    }
                },
            )
            if (cancelled(chatId, expectedGen)) {
                if (!res.submittedUnconfirmed) checkpointStore.delete(replyId)
                return
            }
            when (res.kind) {
                "ok" -> {
                    checkpointStore.delete(replyId)
                    var reply = res.json?.get("reply_text")?.jsonPrimitive?.contentOrNull ?: ""
                    val artifacts = ArtifactStore.store(
                        filesDir, replyId, mediaArray(res.json), nowMs(),
                    )
                    if (reply.isEmpty() && artifacts.isNotEmpty()) {
                        reply = if (artifacts.any { it.kind == "video" }) {
                            "（已生成视频，见下方）"
                        } else {
                            "（已生成图片，见下方）"
                        }
                    }
                    updateMsg(chatId, replyId, persist = true) {
                        it.copy(
                            status = "done", content = reply, error = null,
                            artifacts = artifacts.ifEmpty { null },
                            channel = "protocol", protocolApproval = null,
                            model = MUSE_DEFAULT_MODEL_LABEL,
                        )
                    }
                }
                "needs_approval" -> {
                    checkpointStore.delete(replyId)
                    var approval = decodeApproval(res.json?.get("approval") as? JsonObject)
                    if (approval != null) {
                        approval = approval.copy(
                            sessionId = approval.sessionId
                                ?: res.lastSessionId ?: approval.conversationId,
                            receivedAtMs = nowMs(),
                        )
                    }
                    val partial = res.json?.get("partial_text")
                        ?.jsonPrimitive?.contentOrNull ?: ""
                    updateMsg(chatId, replyId, persist = true) {
                        it.copy(
                            status = "waiting_approval", content = partial,
                            error = null, channel = "protocol",
                            protocolApproval = approval,
                            model = MUSE_DEFAULT_MODEL_LABEL,
                        )
                    }
                }
                "needs_auth" -> {
                    checkpointStore.delete(replyId)
                    updateMsg(chatId, replyId, persist = true) {
                        it.copy(
                            status = "needs_auth",
                            error = "登录已过期（协议通道），请打开该账号重新登录后再试",
                            channel = "protocol", model = MUSE_DEFAULT_MODEL_LABEL,
                        )
                    }
                }
                else -> {
                    if (res.submittedUnconfirmed) {
                        // Never resend: reconcile by history-check.
                        val (found, reply) = reconcileHistory(
                            account, title, res.lastNodeId, attempts = 6,
                        )
                        if (found && !reply.isNullOrEmpty()) {
                            checkpointStore.delete(replyId)
                            updateMsg(chatId, replyId, persist = true) {
                                it.copy(
                                    status = "done", content = reply, error = null,
                                    channel = "protocol", protocolApproval = null,
                                    model = MUSE_DEFAULT_MODEL_LABEL,
                                )
                            }
                        } else {
                            updateMsg(chatId, replyId, persist = true) {
                                it.copy(
                                    status = "error",
                                    error = if (found) {
                                        "消息已送达但回复未完成（已对账，未自动重发以防重复），请稍后重试本条"
                                    } else {
                                        "发送结果未确认（已对账未找到该消息，未自动重发以防重复），请前往该账号页确认后再重试"
                                    },
                                    channel = "protocol",
                                    model = MUSE_DEFAULT_MODEL_LABEL,
                                )
                            }
                        }
                    } else {
                        checkpointStore.delete(replyId)
                        updateMsg(chatId, replyId, persist = true) {
                            it.copy(
                                status = "error",
                                error = "协议通道发送失败（${res.kind}），本条未发送，可重试",
                                channel = "protocol", model = MUSE_DEFAULT_MODEL_LABEL,
                            )
                        }
                    }
                }
            }
        } finally {
            runCatching { attachDir.deleteRecursively() }
            runCatching { mediaDir.deleteRecursively() }
        }
    }

    /** User-driven approval decision; never auto-approved. */
    suspend fun decideApproval(chatId: String, msgId: String, decision: String): String? {
        val chat = chat(chatId) ?: return "未找到单聊"
        val msg = chat.messages.firstOrNull { it.id == msgId }
            ?: return "未找到待确认消息"
        val approval = msg.protocolApproval ?: return "未找到待确认的协议审批"
        if (!isValidApprovalDecision(approval.options, decision)) {
            return "该决策不在确认卡选项中，已拒绝"
        }
        val account = stateAccess.snapshot().accounts
            .firstOrNull { it.id == chat.member.id } ?: return "成员账号不存在"
        val title = directProtocolTitle(chat)
        val sessionId = approval.sessionId ?: approval.conversationId ?: ""
        val pending = sidecar.run(
            account = account,
            args = listOf(
                "pending-approvals", "--account-uuid", chat.member.id,
                "--title", title, "--approval-id", approval.approvalId,
            ),
            timeoutMs = 60_000,
        )
        val present = pending.json?.get("approval_id_present")
            ?.jsonPrimitive?.contentOrNull
        if (pending.kind == "ok" && present == "false") {
            updateMsg(chatId, msgId, persist = true) {
                it.copy(
                    status = "error",
                    error = "确认卡已失效或已被处理，本轮已中断，可重试本条消息",
                    channel = "protocol", protocolApproval = null,
                )
            }
            return null
        }
        updateMsg(chatId, msgId, persist = true) {
            it.copy(status = "streaming", error = null, channel = "protocol")
        }
        val mediaDir = File(filesDir, "protocol-media-$msgId").apply { mkdirs() }
        ArtifactStore.restrictDir(mediaDir)
        try {
            val args = mutableListOf(
                "approve-resume", "--account-uuid", chat.member.id,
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
                account = account, args = args, timeoutMs = 600_000,
                onProgress = { partial ->
                    updateMsg(chatId, msgId) {
                        it.copy(status = "streaming", content = partial, channel = "protocol")
                    }
                },
            )
            when (res.kind) {
                "ok" -> {
                    var reply = res.json?.get("reply_text")?.jsonPrimitive?.contentOrNull ?: ""
                    val artifacts = ArtifactStore.store(
                        filesDir, msgId, mediaArray(res.json), nowMs(),
                    )
                    if (reply.isEmpty() && artifacts.isNotEmpty()) {
                        reply = "（已生成产物，见下方）"
                    }
                    updateMsg(chatId, msgId, persist = true) {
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
                            sessionId = next.sessionId ?: sessionId,
                            receivedAtMs = nowMs(),
                        )
                    }
                    val partial = res.json?.get("partial_text")
                        ?.jsonPrimitive?.contentOrNull ?: ""
                    updateMsg(chatId, msgId, persist = true) {
                        it.copy(
                            status = "waiting_approval", content = partial,
                            error = null, channel = "protocol",
                            protocolApproval = next, model = MUSE_DEFAULT_MODEL_LABEL,
                        )
                    }
                }
                "needs_auth" -> updateMsg(chatId, msgId, persist = true) {
                    it.copy(
                        status = "needs_auth",
                        error = "登录已过期（协议通道），请打开该账号重新登录后再试",
                        channel = "protocol", model = MUSE_DEFAULT_MODEL_LABEL,
                    )
                }
                else -> updateMsg(chatId, msgId, persist = true) {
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

    suspend fun retryMessage(chatId: String, msgId: String): String? {
        val chat = chat(chatId) ?: return "未找到单聊"
        val idx = chat.messages.indexOfFirst { it.id == msgId && it.role == "assistant" }
        if (idx < 0) return "未找到可重试消息"
        val origUser = chat.messages.subList(0, idx).lastOrNull { it.role == "user" }
            ?: return "缺少原始提问"
        updateMsg(chatId, msgId, persist = true) {
            it.copy(
                status = "queued", content = "", error = null,
                protocolApproval = null, channel = null,
            )
        }
        checkpointStore.delete(msgId)
        runDirectTurn(
            chatId, msgId, origUser.content,
            origUser.attachments.orEmpty(), gen(chatId),
        )
        return null
    }

    /** Crash reconciliation for direct checkpoints (groupId="direct:<id>"). */
    suspend fun reconcileCheckpointsOnLaunch() {
        for (rec in checkpointStore.list()) {
            if (!rec.groupId.startsWith("direct:")) continue
            val chatId = rec.groupId.removePrefix("direct:")
            val msg = chat(chatId)?.messages?.firstOrNull { it.id == rec.msgId }
            if (msg == null || msg.status !in setOf("sending", "streaming", "queued")) {
                checkpointStore.delete(rec.msgId)
                continue
            }
            val account = stateAccess.snapshot().accounts
                .firstOrNull { it.id == rec.accountId } ?: continue
            val (found, reply) = reconcileHistory(account, rec.title, rec.nodeId, attempts = 3)
            if (found && !reply.isNullOrEmpty()) {
                updateMsg(chatId, rec.msgId, persist = true) {
                    it.copy(
                        status = "done", content = reply, error = null,
                        channel = "protocol", protocolApproval = null,
                        model = MUSE_DEFAULT_MODEL_LABEL,
                    )
                }
                checkpointStore.delete(rec.msgId)
            } else {
                updateMsg(chatId, rec.msgId, persist = true) {
                    it.copy(
                        status = "error",
                        error = "上次发送结果未确认（已对账，未自动重发以防重复），请前往该账号页确认后再重试",
                        channel = "protocol", model = MUSE_DEFAULT_MODEL_LABEL,
                    )
                }
            }
        }
    }

    private suspend fun reconcileHistory(
        account: org.museswitcher.android.data.AccountRecord,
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
            if (i + 1 < attempts) kotlinx.coroutines.delay(10_000L)
        }
        return found to reply
    }

    private fun mediaArray(json: JsonObject?): List<JsonObject> {
        val arr = json?.get("media") as? JsonArray ?: return emptyList()
        return arr.mapNotNull { it as? JsonObject }
    }

    private fun decodeApproval(raw: JsonObject?): GroupApprovalRecord? {
        if (raw == null) return null
        return runCatching {
            MuseJson.decodeFromJsonElement(GroupApprovalRecord.serializer(), raw)
        }.getOrNull()
    }
}
