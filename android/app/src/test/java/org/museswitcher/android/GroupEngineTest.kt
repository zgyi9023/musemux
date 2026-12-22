package org.museswitcher.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.museswitcher.android.data.AccountRecord
import org.museswitcher.android.data.GroupApprovalOption
import org.museswitcher.android.data.GroupChatAttachment
import org.museswitcher.android.data.GroupChatMessage
import org.museswitcher.android.data.GroupChatRecord
import org.museswitcher.android.data.MemberKey
import org.museswitcher.android.data.MuseJson
import org.museswitcher.android.data.PersistedAppState
import org.museswitcher.android.data.ProtocolCircuitState
import org.museswitcher.android.data.QuotaInfo
import org.museswitcher.android.group.CheckpointEvent
import org.museswitcher.android.group.CheckpointStore
import org.museswitcher.android.group.EligibleMember
import org.museswitcher.android.group.ProtocolDecision
import org.museswitcher.android.group.circuitIsOpen
import org.museswitcher.android.group.circuitRecordFailure
import org.museswitcher.android.group.decideProtocolOutcome
import org.museswitcher.android.group.isSubmittedUnconfirmed
import org.museswitcher.android.group.isValidApprovalDecision
import org.museswitcher.android.group.memberBlockReason
import org.museswitcher.android.group.parseAtMentions
import org.museswitcher.android.group.protocolEligible
import org.museswitcher.android.group.protocolSessionTitle
import org.museswitcher.android.group.stripRoutingMentions
import org.museswitcher.android.group.unseenIncrementalContext
import java.io.File
import java.nio.file.Files

class GroupEngineTest {
    private val xiaoEr = EligibleMember(MemberKey.muse("a1"), "成员B")
    private val xiaoSan = EligibleMember(MemberKey.muse("a2"), "成员C")
    private val members = listOf(xiaoEr, xiaoSan)

    @Test
    fun mentionsParseAllMemberAndChannel() {
        assertTrue(parseAtMentions("@全体 开工", members).mentionAll)
        assertTrue(parseAtMentions("@all go", members).mentionAll)
        assertEquals(
            listOf(MemberKey.muse("a1")),
            parseAtMentions("@成员B 你来", members).mentionedKeys,
        )
        assertEquals(
            listOf("muse"),
            parseAtMentions("@muse 随便谁", members).mentionedChannels,
        )
        // email-like text must not route
        assertTrue(parseAtMentions("mail me at a@成员B.com", members).mentionedKeys.isEmpty())
        assertEquals("你来", stripRoutingMentions("@成员B 你来", members))
        assertEquals("开工", stripRoutingMentions("@全体成员 开工", members))
    }

    @Test
    fun protocolPolicyMatrix() {
        val submitted = listOf(CheckpointEvent(true, "n1", "s1"))
        val notSubmitted = listOf(
            CheckpointEvent(true, "n1", "s1"),
            CheckpointEvent(false, "n1", "s1"),
        )
        assertTrue(isSubmittedUnconfirmed(submitted))
        assertFalse(isSubmittedUnconfirmed(notSubmitted))
        assertEquals(
            ProtocolDecision.DELIVER,
            decideProtocolOutcome("ok", submitted, 1),
        )
        assertEquals(
            ProtocolDecision.SUSPEND_APPROVAL,
            decideProtocolOutcome("needs_approval", submitted, 1),
        )
        assertEquals(
            ProtocolDecision.SURFACE_NEEDS_AUTH,
            decideProtocolOutcome("needs_auth", emptyList(), 1),
        )
        // auth failure after submit reconciles instead of declaring login dead
        assertEquals(
            ProtocolDecision.RECONCILE_HISTORY,
            decideProtocolOutcome("needs_auth", submitted, 1),
        )
        assertEquals(
            ProtocolDecision.RETRY_PROTOCOL,
            decideProtocolOutcome("fallback", emptyList(), 1),
        )
        assertEquals(
            ProtocolDecision.FALLBACK_DOM,
            decideProtocolOutcome("fallback", notSubmitted, 2),
        )
        assertEquals(
            ProtocolDecision.RECONCILE_HISTORY,
            decideProtocolOutcome("timeout", submitted, 2),
        )
        assertEquals(
            ProtocolDecision.RECONCILE_HISTORY,
            decideProtocolOutcome("killed", submitted, 1),
        )
    }

    @Test
    fun circuitOpensAfterThreePreSubmitFailures() {
        var state: ProtocolCircuitState? = null
        val now = 1_000_000L
        repeat(2) { state = circuitRecordFailure(state, now) }
        assertFalse(circuitIsOpen(state, now))
        state = circuitRecordFailure(state, now)
        assertTrue(circuitIsOpen(state, now))
        assertTrue(circuitIsOpen(state, now + 9 * 60 * 1000))
        assertFalse(circuitIsOpen(state, now + 10 * 60 * 1000 + 1))
    }

    @Test
    fun approvalDecisionMustComeFromOptions() {
        val options = listOf(
            GroupApprovalOption("允许一次", "allow_once"),
            GroupApprovalOption("拒绝", "deny", destructive = true),
        )
        assertTrue(isValidApprovalDecision(options, "allow_once"))
        assertFalse(isValidApprovalDecision(options, "allow_always"))
        assertFalse(isValidApprovalDecision(options, ""))
        assertFalse(isValidApprovalDecision(null, "deny"))
    }

    @Test
    fun sessionTitleCollisionAndEpoch() {
        val g = GroupChatRecord(id = "abcdef123", name = "测试群")
        assertEquals("Switcher群聊·测试群", protocolSessionTitle(g, emptyList()))
        assertEquals(
            "Switcher群聊·测试群·abcdef",
            protocolSessionTitle(g, listOf("测试群")),
        )
        assertEquals(
            "Switcher群聊·测试群·话题2",
            protocolSessionTitle(g.copy(protocolTopicEpoch = 2), emptyList()),
        )
    }

    @Test
    fun protocolEligibilityGates() {
        val acc = AccountRecord(id = "a1", alias = "成员B")
        assertTrue(protocolEligible(xiaoEr, acc, true, null, emptyList(), 0))
        assertFalse(protocolEligible(xiaoEr, acc, false, null, emptyList(), 0))
        assertFalse(
            protocolEligible(xiaoEr, acc.copy(protocolEnabled = false), true, null, emptyList(), 0),
        )
        assertFalse(
            protocolEligible(
                xiaoEr, acc, true,
                ProtocolCircuitState(3, openUntilMs = 10_000), emptyList(), nowMs = 5_000,
            ),
        )
        val big = GroupChatAttachment(
            id = "att1", dataUrl = "data:image/png;base64,AAAA",
            sizeBytes = 3L * 1024 * 1024,
        )
        // P1: >2MB attachments ride the chunked sidecar upload.
        assertTrue(protocolEligible(xiaoEr, acc, true, null, listOf(big), 0))
        val small = big.copy(sizeBytes = 1024)
        assertTrue(protocolEligible(xiaoEr, acc, true, null, listOf(small), 0))
    }

    @Test
    fun memberBlockReasonQuotaAndAuth() {
        val depleted = AccountRecord(
            id = "a1", alias = "成员B",
            quota = QuotaInfo(remainingPercent = 0),
        )
        assertEquals("额度耗尽", memberBlockReason(xiaoEr, listOf(depleted)))
        val needsAuth = AccountRecord(id = "a1", alias = "成员B", botState = "needs_auth")
        assertEquals("待授权", memberBlockReason(xiaoEr, listOf(needsAuth)))
        val healthy = AccountRecord(
            id = "a1", alias = "成员B",
            quota = QuotaInfo(remainingPercent = 80),
        )
        assertNull(memberBlockReason(xiaoEr, listOf(healthy)))
    }

    @Test
    fun incrementalContextSkipsDeliveredAndSelf() {
        val g = GroupChatRecord(
            id = "g1", name = "群",
            members = listOf(xiaoEr.key, xiaoSan.key),
            messages = listOf(
                GroupChatMessage(
                    id = "m1", role = "assistant", sender = xiaoSan.key,
                    senderName = "成员C", content = "结论A", status = "done",
                ),
                GroupChatMessage(
                    id = "m2", role = "assistant", sender = xiaoEr.key,
                    senderName = "成员B", content = "自己的", status = "done",
                ),
            ),
        )
        val (text, ids) = unseenIncrementalContext(g, xiaoEr, currentMsgId = "m3")
        assertEquals(listOf("m1"), ids)
        assertTrue(text.contains("结论A"))
    }

    @Test
    fun oldPersistedConfigDecodesWithDefaults() {
        // Pre-milestone-B state file shape (no groupChats/protocol fields).
        val oldJson = """
            {"activeAccountId":"a1","accounts":[{"id":"a1","alias":"成员B"}],
             "settings":{"autoApproveEnabled":false}}
        """.trimIndent()
        val state = MuseJson.decodeFromString(PersistedAppState.serializer(), oldJson)
        assertEquals(1, state.accounts.size)
        assertTrue(state.accounts[0].protocolEnabled)
        assertTrue(state.settings.protocolGroupEnabled)
        // Milestone D: auto-sync defaults OFF for old configs.
        org.junit.Assert.assertFalse(state.settings.autoSyncEnabled)
        assertTrue(state.groupChats.isEmpty())
        assertTrue(state.protocolCircuits.isEmpty())
    }

    @Test
    fun macGroupRecordDecodes() {
        // Shape emitted by Mac (types.ts GroupChatRecord).
        val macJson = """
            {"id":"g1","name":"Muse群聊","members":[{"kind":"muse","id":"a1"}],
             "createdAtMs":1,"messages":[{"id":"m1","role":"assistant",
             "sender":{"kind":"muse","id":"a1"},"senderName":"成员B","content":"hi",
             "createdAtMs":2,"status":"done","targets":[],"error":null,
             "stageLabel":null,"hopDepth":0,"autoRoutedChannel":null,
             "attachments":null,"quote":null,"artifacts":null,
             "channel":"protocol","protocolApproval":null}],
             "sharedContext":"","sharedSkills":[],"memberRoles":[],
             "workflowMode":"commander","maxRelayHops":2,"threadBindings":[],
             "contextDelivery":[],"protocolSessions":[],"protocolTopicEpoch":0}
        """.trimIndent()
        val g = MuseJson.decodeFromString(GroupChatRecord.serializer(), macJson)
        assertEquals("commander", g.workflowMode)
        assertEquals("protocol", g.messages[0].channel)
    }

    @Test
    fun checkpointStoreRoundTripAndNoPromptText() {
        val dir = Files.createTempDirectory("ckpt-test").toFile()
        try {
            val store = CheckpointStore(dir)
            store.write(
                msgId = "m1", groupId = "g1", accountId = "a1",
                title = "Switcher群聊·测试", nodeId = "n1", sessionId = "s1",
                prompt = "秘密问题原文", nowMs = 42,
            )
            val records = store.list()
            assertEquals(1, records.size)
            assertEquals("n1", records[0].nodeId)
            assertEquals(CheckpointStore.sha256Hex("秘密问题原文"), records[0].promptSha256)
            val raw = File(dir, "protocol-checkpoints/m1.json").readText()
            assertFalse(raw.contains("秘密问题原文"))
            store.delete("m1")
            assertTrue(store.list().isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }
}
