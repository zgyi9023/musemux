package org.museswitcher.android

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.museswitcher.android.data.AccountRecord
import org.museswitcher.android.data.AppSettings
import org.museswitcher.android.data.GroupChatAttachment
import org.museswitcher.android.data.GroupChatMessage
import org.museswitcher.android.data.GroupChatRecord
import org.museswitcher.android.data.MemberKey
import org.museswitcher.android.data.PersistedAppState
import org.museswitcher.android.group.CheckpointStore
import org.museswitcher.android.group.DomChannel
import org.museswitcher.android.group.DomException
import org.museswitcher.android.group.GroupDispatcher
import org.museswitcher.android.group.GroupStateAccess
import org.museswitcher.android.group.SidecarRunner
import org.museswitcher.android.protocol.ProtocolChannel
import java.io.File

/**
 * Milestone-B emulator acceptance with a simulated sidecar: protocol
 * success, pre-submit failure -> DOM fallback, submitted-unconfirmed
 * reconciliation (never resend), needs_auth surfacing, confirmation-card
 * suspend/resume, circuit breaker, checkpoint crash reconciliation,
 * commander pipeline, oversize attachment DOM path.
 */
@RunWith(AndroidJUnit4::class)
class GroupDispatcherTest {

    private class FakeState(initial: PersistedAppState) : GroupStateAccess {
        @Volatile var state: PersistedAppState = initial
        override fun snapshot(): PersistedAppState = state
        override fun update(
            persist: Boolean,
            transform: (PersistedAppState) -> PersistedAppState,
        ) {
            synchronized(this) { state = transform(state) }
        }
    }

    private class FakeSidecar(
        var handler: (account: AccountRecord, args: List<String>, prompt: String?) ->
        ProtocolChannel.SidecarResult,
    ) : SidecarRunner {
        val calls = mutableListOf<Pair<String, List<String>>>()
        override suspend fun run(
            account: AccountRecord,
            args: List<String>,
            prompt: String?,
            marker: String?,
            timeoutMs: Long,
            onProgress: ((String) -> Unit)?,
            onCheckpoint: ((ProtocolChannel.Checkpoint) -> Unit)?,
        ): ProtocolChannel.SidecarResult {
            synchronized(calls) { calls.add(account.id to args) }
            val result = handler(account, args, prompt)
            result.checkpoints.forEach { onCheckpoint?.invoke(it) }
            return result
        }

        fun count(cmd: String): Int = synchronized(calls) {
            calls.count { it.second.firstOrNull() == cmd }
        }
    }

    private class FakeDom(
        var handler: (account: AccountRecord, prompt: String) -> String =
            { acc, _ -> "DOM回复-${acc.alias}" },
    ) : DomChannel {
        val calls = mutableListOf<String>()
        override suspend fun domTurn(
            account: AccountRecord,
            prompt: String,
            attachments: List<GroupChatAttachment>,
            onPartial: (String) -> Unit,
        ): String {
            synchronized(calls) { calls.add(account.id) }
            if (attachments.isNotEmpty()) {
                throw DomException("filled_only", "已填入输入框，需手动附图发送")
            }
            return handler(account, prompt)
        }
    }

    private fun result(
        kind: String,
        json: JsonObject? = null,
        checkpoints: List<ProtocolChannel.Checkpoint> = emptyList(),
    ) = ProtocolChannel.SidecarResult(
        kind = kind,
        exitCode = when (kind) {
            "ok" -> 0; "needs_approval" -> 10; "needs_auth" -> 11; "fallback" -> 12
            else -> 1
        },
        json = json,
        checkpoints = checkpoints,
        stderrOther = emptyList(),
        elapsedMs = 1,
    )

    private fun okReply(text: String, sessionId: String = "sess-1") = result(
        "ok",
        buildJsonObject {
            put("kind", "ok")
            put("reply_text", text)
            put("thread_url", "https://muse.ai/thread/$sessionId")
        },
        listOf(ProtocolChannel.Checkpoint(true, "node-1", sessionId)),
    )

    private fun approvalJson(summary: String) = buildJsonObject {
        put("kind", "needs_approval")
        put("partial_text", "准备执行…")
        put("thread_url", "https://muse.ai/thread/sess-1")
        put("approval", buildJsonObject {
            put("provider", "muse")
            put("approvalId", "appr-1")
            put("summary", summary)
            putJsonArray("options") {
                add(buildJsonObject {
                    put("label", "允许一次"); put("decision", "allow_once")
                })
                add(buildJsonObject {
                    put("label", "拒绝"); put("decision", "deny"); put("destructive", true)
                })
            }
        })
    }

    private val acc1 = AccountRecord(id = "a1", alias = "成员B", authState = "authenticated")
    private val acc2 = AccountRecord(id = "a2", alias = "成员C", authState = "authenticated")

    private fun baseState(workflow: String = "parallel"): PersistedAppState =
        PersistedAppState(
            accounts = listOf(acc1, acc2),
            settings = AppSettings(),
            groupChats = listOf(
                GroupChatRecord(
                    id = "g1",
                    name = "测试群",
                    members = listOf(MemberKey.muse("a1"), MemberKey.muse("a2")),
                    createdAtMs = 1,
                    workflowMode = workflow,
                ),
            ),
            activeGroupId = "g1",
        )

    private fun dispatcher(
        state: FakeState,
        sidecar: FakeSidecar,
        dom: FakeDom,
    ): GroupDispatcher {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = File(ctx.filesDir, "group-test-${System.nanoTime()}").apply { mkdirs() }
        return GroupDispatcher(state, sidecar, dom, dir, reconcilePollMs = 10)
    }

    private fun assistants(state: FakeState): List<GroupChatMessage> =
        state.state.groupChats[0].messages.filter { it.role == "assistant" }

    @Test
    fun parallelProtocolSuccess() = runBlocking {
        val state = FakeState(baseState())
        val sidecar = FakeSidecar { acc, _, _ -> okReply("回复-${acc.alias}") }
        val dom = FakeDom()
        val err = dispatcher(state, sidecar, dom).sendGroupMessage("g1", "@全体 报数")
        assertNull(err)
        val replies = assistants(state)
        assertEquals(2, replies.size)
        assertTrue(replies.all { it.status == "done" && it.channel == "protocol" })
        assertEquals(2, sidecar.count("send"))
        assertEquals(0, dom.calls.size)
        // named session title + recorded protocol session
        assertTrue(
            sidecar.calls.all { (_, args) ->
                args.contains("Switcher群聊·测试群")
            },
        )
        assertEquals(2, state.state.groupChats[0].protocolSessions.size)
    }

    @Test
    fun preSubmitFailureRetriesOnceThenDomFallback() = runBlocking {
        val state = FakeState(baseState())
        val sidecar = FakeSidecar { _, _, _ ->
            result("fallback", buildJsonObject { put("error", "boom") })
        }
        val dom = FakeDom()
        dispatcher(state, sidecar, dom).sendGroupMessage("g1", "@成员B 你好")
        // initial + one retry, then DOM
        assertEquals(2, sidecar.count("send"))
        assertEquals(1, dom.calls.size)
        val reply = assistants(state).single()
        assertEquals("done", reply.status)
        assertEquals("dom", reply.channel)
        assertEquals("DOM回复-成员B", reply.content)
    }

    @Test
    fun submittedUnconfirmedReconcilesNeverResends() = runBlocking {
        val state = FakeState(baseState())
        val sidecar = FakeSidecar { _, args, _ ->
            when (args.first()) {
                "send" -> result(
                    "timeout",
                    checkpoints = listOf(
                        ProtocolChannel.Checkpoint(true, "node-9", "sess-1"),
                    ),
                )
                "history-check" -> result(
                    "ok",
                    buildJsonObject {
                        put("node_user_count", 1)
                        put("marker_user_count", 1)
                        put("reply_text", "对账找回的回复")
                        put("reply_status", "completed")
                    },
                )
                else -> result("error")
            }
        }
        val dom = FakeDom()
        dispatcher(state, sidecar, dom).sendGroupMessage("g1", "@成员B 任务")
        assertEquals(1, sidecar.count("send")) // never resent
        assertEquals(0, dom.calls.size) // never DOM-resent
        val reply = assistants(state).single()
        assertEquals("done", reply.status)
        assertEquals("对账找回的回复", reply.content)
        assertEquals("protocol", reply.channel)
    }

    @Test
    fun needsAuthSurfacesWithoutFallback() = runBlocking {
        val state = FakeState(baseState())
        val sidecar = FakeSidecar { _, _, _ -> result("needs_auth") }
        val dom = FakeDom()
        dispatcher(state, sidecar, dom).sendGroupMessage("g1", "@成员B 任务")
        assertEquals(1, sidecar.count("send"))
        assertEquals(0, dom.calls.size)
        val reply = assistants(state).single()
        assertEquals("needs_auth", reply.status)
        assertTrue(reply.error!!.contains("登录已过期"))
    }

    @Test
    fun approvalSuspendsThenUserDecisionResumes() = runBlocking {
        val state = FakeState(baseState())
        val sidecar = FakeSidecar { _, args, _ ->
            when (args.first()) {
                "send" -> result(
                    "needs_approval",
                    approvalJson("要执行命令吗？"),
                    listOf(ProtocolChannel.Checkpoint(true, "node-1", "sess-1")),
                )
                "pending-approvals" -> result(
                    "ok",
                    buildJsonObject { put("approval_id_present", true) },
                )
                "approve-resume" -> okReply("批准后完成")
                else -> result("error")
            }
        }
        val dom = FakeDom()
        val d = dispatcher(state, sidecar, dom)
        d.sendGroupMessage("g1", "@成员B 执行")
        var reply = assistants(state).single()
        assertEquals("waiting_approval", reply.status)
        assertNotNull(reply.protocolApproval)
        assertEquals(2, reply.protocolApproval!!.options.size)
        // invalid decision rejected, nothing sent
        val err = d.decideApproval("g1", reply.id, "allow_always")
        assertNotNull(err)
        assertEquals(0, sidecar.count("approve-resume"))
        // valid user decision resumes
        assertNull(d.decideApproval("g1", reply.id, "allow_once"))
        reply = assistants(state).single()
        assertEquals("done", reply.status)
        assertEquals("批准后完成", reply.content)
        assertNull(reply.protocolApproval)
        assertEquals(1, sidecar.count("approve-resume"))
    }

    @Test
    fun circuitOpensAfterThreeFailuresThenDomDirect() = runBlocking {
        val state = FakeState(baseState())
        val sidecar = FakeSidecar { _, _, _ -> result("fallback") }
        val dom = FakeDom()
        val d = dispatcher(state, sidecar, dom)
        // turn 1: 2 pre-submit failures + DOM; turn 2: failure #3 opens
        // circuit mid-turn (retry still attempted), turn 3: DOM direct.
        d.sendGroupMessage("g1", "@成员B 一")
        d.sendGroupMessage("g1", "@成员B 二")
        val sendsBefore = sidecar.count("send")
        d.sendGroupMessage("g1", "@成员B 三")
        assertEquals(sendsBefore, sidecar.count("send"))
        assertEquals(3, dom.calls.size)
        assertTrue(assistants(state).all { it.status == "done" && it.channel == "dom" })
    }

    @Test
    fun checkpointCrashReconcileOnLaunch() = runBlocking {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = File(ctx.filesDir, "group-test-ckpt-${System.nanoTime()}").apply { mkdirs() }
        val stuck = GroupChatMessage(
            id = "m-stuck", role = "assistant", sender = MemberKey.muse("a1"),
            senderName = "成员B", content = "", status = "streaming",
            channel = "protocol",
        )
        val state = FakeState(
            baseState().let {
                it.copy(groupChats = listOf(it.groupChats[0].copy(messages = listOf(stuck))))
            },
        )
        CheckpointStore(dir).write(
            msgId = "m-stuck", groupId = "g1", accountId = "a1",
            title = "Switcher群聊·测试群", nodeId = "node-7", sessionId = "sess-1",
            prompt = "崩溃前的任务",
        )
        val sidecar = FakeSidecar { _, args, _ ->
            assertEquals("history-check", args.first())
            result(
                "ok",
                buildJsonObject {
                    put("node_user_count", 1)
                    put("reply_text", "崩溃后找回")
                    put("reply_status", "completed")
                },
            )
        }
        val d = GroupDispatcher(state, sidecar, FakeDom(), dir, reconcilePollMs = 10)
        d.reconcileCheckpointsOnLaunch()
        val reply = assistants(state).single()
        assertEquals("done", reply.status)
        assertEquals("崩溃后找回", reply.content)
        assertEquals(0, sidecar.count("send"))
        assertTrue(CheckpointStore(dir).list().isEmpty())
    }

    @Test
    fun commanderPipelineDispatchExecuteSynthesize() = runBlocking {
        val state = FakeState(baseState(workflow = "commander"))
        val prompts = mutableListOf<String>()
        val sidecar = FakeSidecar { acc, _, prompt ->
            synchronized(prompts) { prompts.add(prompt ?: "") }
            okReply("来自${acc.alias}")
        }
        val dom = FakeDom()
        dispatcher(state, sidecar, dom).sendGroupMessage("g1", "做个方案")
        val replies = assistants(state)
        // 指挥官派活 + 专家执行 + 指挥官拍板
        assertEquals(3, replies.size)
        assertTrue(replies.all { it.status == "done" })
        assertEquals("指挥官拍板", replies.last().stageLabel)
        assertTrue(prompts[0].contains("总指挥官"))
        assertTrue(prompts.any { it.contains("专家子任务") })
        assertTrue(prompts.last().contains("汇总拍板"))
    }

    @Test
    fun oversizeAttachmentGoesDomFilledOnly() = runBlocking {
        val state = FakeState(baseState())
        val sidecar = FakeSidecar { _, _, _ -> okReply("不应被调用") }
        val dom = FakeDom()
        val big = GroupChatAttachment(
            id = "att1", mimeType = "image/png",
            dataUrl = "data:image/png;base64,iVBORw0KGgo=",
            name = "big.png", sizeBytes = 3L * 1024 * 1024,
        )
        dispatcher(state, sidecar, dom)
            .sendGroupMessage("g1", "@成员B 看图", attachments = listOf(big))
        assertEquals(0, sidecar.count("send"))
        assertEquals(1, dom.calls.size)
        val reply = assistants(state).single()
        assertEquals("error", reply.status)
        assertEquals("dom", reply.channel)
        assertTrue(reply.error!!.contains("手动附图"))
    }

    @Test
    fun globalProtocolOffGoesDom() = runBlocking {
        val state = FakeState(
            baseState().copy(settings = AppSettings(protocolGroupEnabled = false)),
        )
        val sidecar = FakeSidecar { _, _, _ -> okReply("不应被调用") }
        val dom = FakeDom()
        dispatcher(state, sidecar, dom).sendGroupMessage("g1", "@全体 hi")
        assertEquals(0, sidecar.count("send"))
        assertEquals(2, dom.calls.size)
        assertTrue(assistants(state).all { it.channel == "dom" && it.status == "done" })
    }
}
