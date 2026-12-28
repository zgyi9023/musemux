package org.museswitcher.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.museswitcher.android.data.remote.RemotePairing
import org.museswitcher.android.data.remote.ScannedPairing
import org.museswitcher.android.data.remote.activeMentionQuery
import org.museswitcher.android.data.remote.applyMention
import org.museswitcher.android.data.remote.insertMentionAt
import org.museswitcher.android.data.AppSettings
import org.museswitcher.android.data.MuseJson
import org.museswitcher.android.data.remote.approvalBlockedReason
import org.museswitcher.android.data.remote.approvalWaitingLabel
import org.museswitcher.android.data.remote.normalizeGroupWorkflow
import org.museswitcher.android.data.remote.remoteRpcErrorMessage
import org.museswitcher.android.data.remote.normalizePickedGroupMembers
import org.museswitcher.android.data.remote.remoteGroupTarget
import org.museswitcher.android.data.remote.RemoteApprovalHistory
import org.museswitcher.android.data.remote.RemoteConfirmation
import org.museswitcher.android.data.remote.mergeApprovalHistory
import org.museswitcher.android.data.remote.reconcileConfirmations
import org.museswitcher.android.data.remote.accountPageApprovalBlockedMessage
import org.museswitcher.android.data.remote.remoteConfirmationCanDecide
import org.museswitcher.android.data.remote.remoteConfirmationKindLabel
import org.museswitcher.android.data.remote.remoteGroupTargets
import org.museswitcher.android.data.remote.RemoteAttachmentChannel
import org.museswitcher.android.data.remote.RemoteAttachmentLimits
import org.museswitcher.android.data.remote.remoteAttachmentChunkCount
import org.museswitcher.android.data.remote.remoteAttachmentMime
import org.museswitcher.android.data.remote.remoteAttachmentRejection
import org.museswitcher.android.data.remote.remoteAttachmentSetRejection
import org.museswitcher.android.data.remote.remoteLargeFileHint
import org.museswitcher.android.data.remote.remoteImageNeedsCompression

/** Remote-host UI helpers: @targets, mention picker, LAN pairing, modes. */
class RemoteUiTest {

    @Test
    fun groupTargetMatchesLeadingMention() {
        val members = listOf("主账号", "成员甲", "成员甲号")
        assertEquals("成员甲", remoteGroupTarget("@成员甲 看一下这个", members))
        assertEquals("成员甲号", remoteGroupTarget("@成员甲号 看一下", members))
        assertEquals("主账号", remoteGroupTarget("@主账号", members))
        assertEquals("成员甲", remoteGroupTarget("@成员甲\n第二行", members))
    }

    @Test
    fun groupTargetNullForWholeGroup() {
        val members = listOf("主账号", "成员甲")
        assertNull(remoteGroupTarget("大家一起看", members))
        assertNull(remoteGroupTarget("问一下@成员甲", members))
        assertNull(remoteGroupTarget("@不存在的人 你好", members))
        assertNull(remoteGroupTarget("@成员甲", emptyList()))
    }

    @Test
    fun groupTargetsMentionAllExplicit() {
        val members = listOf("主账号", "成员甲", "成员乙")
        assertTrue(remoteGroupTargets("@全体成员 开工", members).mentionAll)
        assertTrue(remoteGroupTargets("大家注意 @全体 看一下", members).mentionAll)
        assertTrue(remoteGroupTargets("@all go", members).mentionAll)
        assertTrue(remoteGroupTargets("＠全体成员 开工", members).mentionAll)
        assertFalse(remoteGroupTargets("@成员甲 开工", members).mentionAll)
    }

    @Test
    fun groupTargetsSingleAndMultipleMembers() {
        val members = listOf("主账号", "成员甲", "成员甲号", "成员乙")
        assertEquals(
            listOf("成员甲"),
            remoteGroupTargets("@成员甲 看一下", members).memberNames,
        )
        assertEquals(
            listOf("成员甲号", "成员乙"),
            remoteGroupTargets("@成员甲号 和 @成员乙 一起", members).memberNames,
        )
        assertEquals(
            emptyList<String>(),
            remoteGroupTargets("没有点名", members).memberNames,
        )
        // Email-like @ is not a mention.
        assertEquals(
            emptyList<String>(),
            remoteGroupTargets("mail a@成员甲.com", members).memberNames,
        )
    }

    @Test
    fun activeMentionQueryAsciiAndFullwidth() {
        assertEquals("", activeMentionQuery("@", 1)?.query)
        assertEquals("小", activeMentionQuery("你好 @小", 5)?.query)
        assertEquals("成员甲", activeMentionQuery("＠成员甲", 3)?.query)
        assertEquals(3, activeMentionQuery("你好 @小", 5)?.atIndex)
        // Closed by space / no @ / email-like: no picker.
        assertNull(activeMentionQuery("@成员甲 看", 6))
        assertNull(activeMentionQuery("你好", 2))
        assertNull(activeMentionQuery("a@b", 3))
        // Cursor before the @: no picker.
        assertNull(activeMentionQuery("你好 @成员甲", 2))
    }

    @Test
    fun applyAndInsertMention() {
        val text = "任务 @小"
        val mention = activeMentionQuery(text, text.length)!!
        val (next, cursor) = applyMention(text, text.length, mention, "成员甲")
        assertEquals("任务 @成员甲 ", next)
        assertEquals(next.length, cursor)

        val (nextAll, _) = applyMention("@", 1, activeMentionQuery("@", 1)!!, "全体成员")
        assertEquals("@全体成员 ", nextAll)

        val (inserted, insertCursor) = insertMentionAt("任务", 2, "全体成员")
        assertEquals("任务 @全体成员 ", inserted)
        assertEquals(inserted.length, insertCursor)
    }

    @Test
    fun lanPairPayloadParsesPrivateHosts() {
        val lan = RemotePairing.parseScannedPairing(
            "http://192.168.1.90:17420/#pair=abcd1234efgh5678",
        )
        assertTrue(lan is ScannedPairing.Lan)
        lan as ScannedPairing.Lan
        assertEquals("http://192.168.1.90:17420", lan.payload.hostUrl)
        assertEquals("abcd1234efgh5678", lan.payload.token)

        val tailscale = RemotePairing.parseScannedPairing(
            "http://100.64.1.76:17420/?pair=abcd1234efgh5678",
        )
        assertTrue(tailscale is ScannedPairing.Lan)
    }

    @Test
    fun lanPairPayloadRejectsPublicHttpAndBadToken() {
        val public = RemotePairing.parseScannedPairing(
            "http://example.com:17420/#pair=abcd1234efgh5678",
        )
        assertTrue(public is ScannedPairing.Error)
        assertTrue(
            (public as ScannedPairing.Error).message.contains("公网"),
        )
        val short = RemotePairing.parseScannedPairing(
            "http://192.168.1.2:17420/#pair=abc",
        )
        assertTrue(short is ScannedPairing.Error)
        val junk = RemotePairing.parseScannedPairing("hello world")
        assertTrue(junk is ScannedPairing.Error)
    }

    @Test
    fun pickedGroupMembersNormalizedAndEmptyRejected() {
        assertEquals(
            listOf("成员甲", "成员乙"),
            normalizePickedGroupMembers(listOf(" 成员甲 ", "", "成员乙", "成员甲")),
        )
        assertTrue(normalizePickedGroupMembers(emptyList()).isEmpty())
        assertTrue(normalizePickedGroupMembers(listOf(" ", "")).isEmpty())
    }

    @Test
    fun approvalNotificationsDefaultOnAndOldSettingsDecode() {
        // Batch A 7+8: approval switch is independent, defaults on, and
        // pre-batch-A settings JSON (without the field) still decodes.
        assertTrue(AppSettings().approvalNotificationsEnabled)
        val old = MuseJson.decodeFromString(
            AppSettings.serializer(),
            """{"notificationsEnabled":false}""",
        )
        assertFalse(old.notificationsEnabled)
        assertTrue(old.approvalNotificationsEnabled)
    }

    @Test
    fun approvalBlockedReasonNamesEveryBlocker() {
        // 1.13.1 regression: blocked approvals must say why (the old UI
        // silently disabled buttons and swallowed decide failures).
        // 1.13.5: LAN direct can approve for bound devices; only an
        // unbound phone is blocked, with bind-first guidance.
        assertNull(
            approvalBlockedReason(
                "lan", true, 0, true, false, false, lanApprovalReady = true,
            ),
        )
        assertNull(approvalBlockedReason("lan", true, 0, true, false, false))
        val lanUnbound = approvalBlockedReason(
            "lan", true, 0, true, false, false, lanApprovalReady = false,
        )
        assertTrue(lanUnbound!!.contains("局域网审批需要已绑定设备"))
        assertTrue(lanUnbound.contains("添加设备"))
        val reconnecting =
            approvalBlockedReason("relay", false, 3, true, false, false)
        assertTrue(reconnecting!!.contains("重连第 3 次"))
        assertTrue(reconnecting.contains("未发送"))
        val switchOff =
            approvalBlockedReason("relay", true, 0, false, false, false)
        assertTrue(switchOff!!.contains("Mac 未开启手机审批"))
        assertTrue(switchOff.contains("允许已绑定手机审批确认卡"))
        val expired =
            approvalBlockedReason("relay", true, 0, true, true, false)
        assertTrue(expired!!.contains("已过期"))
        // Unknown switch state (hostInfo not loaded yet) must not block:
        // the Mac still enforces and returns a named error.
        assertNull(approvalBlockedReason("relay", true, 0, null, false, false))
        assertNull(approvalBlockedReason("relay", true, 0, true, false, false))
    }

    @Test
    fun approvalWaitingAndRpcErrorLabels() {
        assertEquals("已等待不到 1 分钟", approvalWaitingLabel(1_000, 30_000, false))
        assertEquals(
            "已等待 5 分钟",
            approvalWaitingLabel(60_000, 6 * 60_000, false),
        )
        assertEquals(
            "已等待 1 小时 5 分钟",
            approvalWaitingLabel(60_000, 66 * 60_000, false),
        )
        assertTrue(
            remoteRpcErrorMessage("approval_not_allowed: Mac 未开启")
                .contains("开启远程审批"),
        )
        assertTrue(
            remoteRpcErrorMessage("bad_signature: x").contains("签名校验失败"),
        )
        assertTrue(
            remoteRpcErrorMessage("card_expired: x").contains("60 分钟"),
        )
        assertTrue(
            remoteRpcErrorMessage("clock_skew: x").contains("90 秒"),
        )
        assertTrue(
            remoteRpcErrorMessage("not_found: x").contains("下拉刷新"),
        )
    }

    @Test
    fun workflowModeNormalization() {
        assertEquals("parallel", normalizeGroupWorkflow(null))
        assertEquals("parallel", normalizeGroupWorkflow(""))
        assertEquals("parallel", normalizeGroupWorkflow("bogus"))
        assertEquals("commander", normalizeGroupWorkflow("commander"))
        assertEquals("review", normalizeGroupWorkflow("review"))
        assertEquals("a2a_relay", normalizeGroupWorkflow("a2a_relay"))
    }

    private fun card(
        id: String,
        expired: Boolean = false,
        expiresAtMs: Long = 0L,
    ) = RemoteConfirmation(
        cardId = id, member = "成员甲", group = "自测群",
        expired = expired, expiresAtMs = expiresAtMs,
        summary = "操作 $id",
    )

    @Test
    fun reconcileRemovesMacDecidedAndExpiredIntoHistory() {
        // Mac decided card A (history record), card B expired its
        // remote window, card C still pending.
        val result = reconcileConfirmations(
            macPending = listOf(
                card("b", expired = true, expiresAtMs = 5_000),
                card("c"),
            ),
            macHistory = listOf(
                RemoteApprovalHistory(
                    cardId = "a", member = "成员甲", group = "自测群",
                    decisionLabel = "允许", atMs = 9_000,
                    result = "resumed", source = "mac",
                ),
            ),
            localHistory = emptyList(),
            ignoredIds = emptySet(),
            previousPending = listOf(card("a"), card("b"), card("c")),
            nowMs = 10_000,
        )
        assertEquals(listOf("c"), result.visiblePending.map { it.cardId })
        val byCard = result.history.associateBy { it.cardId }
        assertEquals("resumed", byCard["a"]?.result)
        assertEquals("mac", byCard["a"]?.source)
        assertEquals("expired", byCard["b"]?.result)
        assertEquals(5_000L, byCard["b"]?.atMs)
        assertTrue(result.resolvedCardIds.containsAll(listOf("a", "b")))
    }

    @Test
    fun reconcileKeepsIgnoredOutUntilRealResultOverwrites() {
        val ignored = listOf(
            RemoteApprovalHistory(
                cardId = "x", decisionLabel = "手动忽略", atMs = 1_000,
                result = "manual_ignored", source = "manual",
            ),
        )
        // Still pending on the Mac: stays hidden, ignore entry kept.
        val still = reconcileConfirmations(
            macPending = listOf(card("x")),
            macHistory = emptyList(),
            localHistory = ignored,
            ignoredIds = setOf("x"),
            previousPending = emptyList(),
            nowMs = 2_000,
        )
        assertTrue(still.visiblePending.isEmpty())
        assertEquals("manual_ignored", still.history.single().result)
        // Mac later decides it: real result overwrites the ignore.
        val decided = reconcileConfirmations(
            macPending = emptyList(),
            macHistory = listOf(
                RemoteApprovalHistory(
                    cardId = "x", decisionLabel = "拒绝", atMs = 3_000,
                    result = "resumed", source = "mac",
                ),
            ),
            localHistory = ignored,
            ignoredIds = setOf("x"),
            previousPending = emptyList(),
            nowMs = 4_000,
        )
        assertEquals("resumed", decided.history.single().result)
        assertEquals("拒绝", decided.history.single().decisionLabel)
        assertEquals(listOf("x"), decided.prunedIgnoredIds)
    }

    @Test
    fun reconcileFilesVanishedGhostCardAsResolved() {
        val result = reconcileConfirmations(
            macPending = emptyList(),
            macHistory = emptyList(),
            localHistory = emptyList(),
            ignoredIds = emptySet(),
            previousPending = listOf(card("ghost")),
            nowMs = 7_000,
        )
        assertTrue(result.visiblePending.isEmpty())
        assertEquals("resolved", result.history.single().result)
        assertEquals("mac", result.history.single().source)
    }

    @Test
    fun accountPageCardIsDisplayOnlyAndStaysUntilMacClearsIt() {
        // 1.13.9: kind=account, canDecideRemotely=false, no remote
        // window (expiresAtMs=0) — labelled 账号页面, never decidable
        // here, stays pending across reconciles, and files as
        // 已处理 once the Mac monitor confirms it is gone.
        val accountCard = RemoteConfirmation(
            cardId = "account:acc7:-:fp1", kind = "account",
            member = "成员庚", group = "账号页面",
            summary = "确认卡等待处理（账号页面）",
            canDecideRemotely = false, source = "account_page",
        )
        assertEquals("账号页面", remoteConfirmationKindLabel("account", false))
        assertEquals("Account page", remoteConfirmationKindLabel("account", true))
        assertFalse(remoteConfirmationCanDecide(accountCard))
        assertTrue(remoteConfirmationCanDecide(card("g1")))
        assertTrue(
            accountPageApprovalBlockedMessage("成员庚", false)
                .contains("不能代批"),
        )
        val still = reconcileConfirmations(
            macPending = listOf(accountCard),
            macHistory = emptyList(),
            localHistory = emptyList(),
            ignoredIds = emptySet(),
            previousPending = listOf(accountCard),
            nowMs = 10_000_000,
        )
        assertEquals(
            listOf(accountCard.cardId),
            still.visiblePending.map { it.cardId },
        )
        val gone = reconcileConfirmations(
            macPending = emptyList(),
            macHistory = emptyList(),
            localHistory = emptyList(),
            ignoredIds = emptySet(),
            previousPending = listOf(accountCard),
            nowMs = 10_060_000,
        )
        assertTrue(gone.visiblePending.isEmpty())
        assertEquals("resolved", gone.history.single().result)
        assertEquals("account", gone.history.single().kind)
    }

    @Test
    fun mergeHistoryPrefersRealDecisionOverExpiredAndIgnore() {
        val merged = mergeApprovalHistory(
            macHistory = listOf(
                RemoteApprovalHistory(
                    cardId = "k", decisionLabel = "允许", atMs = 100,
                    result = "accepted", source = "phone-lan",
                ),
            ),
            localHistory = listOf(
                RemoteApprovalHistory(
                    cardId = "k", decisionLabel = "手动忽略", atMs = 200,
                    result = "manual_ignored", source = "manual",
                ),
                RemoteApprovalHistory(
                    cardId = "k", decisionLabel = "已过期", atMs = 300,
                    result = "expired", source = "mac",
                ),
            ),
        )
        assertEquals(1, merged.size)
        assertEquals("accepted", merged.single().result)
        assertEquals("phone-lan", merged.single().source)
    }

    @Test
    fun remoteAttachmentTypeAllowlist() {
        assertEquals("image/png", remoteAttachmentMime("a.PNG"))
        assertEquals("application/pdf", remoteAttachmentMime("报告.pdf"))
        assertNull(remoteAttachmentMime("a.exe"))
        assertNull(remoteAttachmentMime("a.sh"))
        assertNull(remoteAttachmentMime("a.dmg"))
        assertNull(remoteAttachmentMime("a.png.exe"))
        assertNull(remoteAttachmentMime("README"))
    }

    @Test
    fun remoteAttachmentLimits() {
        val mb = 1024L * 1024
        assertEquals(10, RemoteAttachmentLimits.MAX_COUNT)
        assertNull(remoteAttachmentRejection("a.jpg", 1024, 0, 0))
        assertTrue(remoteAttachmentRejection("a.jpg", 0, 0, 0) != null)
        // Relay boundaries: 50MB single, 100MB total, 10 files.
        assertNull(
            remoteAttachmentRejection(
                "a.mp4", RemoteAttachmentLimits.RELAY_MAX_SINGLE_BYTES, 0, 0,
                channel = RemoteAttachmentChannel.RELAY,
            ),
        )
        assertTrue(
            remoteAttachmentRejection(
                "a.mp4", RemoteAttachmentLimits.RELAY_MAX_SINGLE_BYTES + 1, 0, 0,
                channel = RemoteAttachmentChannel.RELAY,
            )!!.contains("局域网"),
        )
        assertNull(
            remoteAttachmentRejection(
                "a.mp4", 50 * mb, 1, 50 * mb,
                channel = RemoteAttachmentChannel.RELAY,
            ),
        )
        assertTrue(
            remoteAttachmentRejection(
                "a.mp4", 50 * mb, 1, 50 * mb + 1,
                channel = RemoteAttachmentChannel.RELAY,
            ) != null,
        )
        assertTrue(
            remoteAttachmentRejection(
                "a.jpg", 1024, RemoteAttachmentLimits.MAX_COUNT, 0,
                channel = RemoteAttachmentChannel.RELAY,
            ) != null,
        )
        // LAN: no size cap at all, count + type rules still apply.
        assertNull(
            remoteAttachmentRejection(
                "a.mp4", 25 * mb, 0, 0,
                channel = RemoteAttachmentChannel.LAN,
            ),
        )
        assertNull(
            remoteAttachmentRejection(
                "a.mp4", 3L * 1024 * mb, 9, 5L * 1024 * mb,
                channel = RemoteAttachmentChannel.LAN,
            ),
        )
        assertTrue(
            remoteAttachmentRejection(
                "a.jpg", 1024, RemoteAttachmentLimits.MAX_COUNT, 0,
                channel = RemoteAttachmentChannel.LAN,
            ) != null,
        )
        assertTrue(
            remoteAttachmentRejection(
                "a.exe", 25 * mb, 0, 0,
                channel = RemoteAttachmentChannel.LAN,
            ) != null,
        )
        assertTrue(remoteAttachmentRejection("a.exe", 1024, 0, 0) != null)
        // Whole-set check at send time (channel may have switched).
        assertNull(
            remoteAttachmentSetRejection(
                listOf(500 * mb, 500 * mb), RemoteAttachmentChannel.LAN,
            ),
        )
        assertNull(
            remoteAttachmentSetRejection(
                listOf(50 * mb, 50 * mb), RemoteAttachmentChannel.RELAY,
            ),
        )
        assertTrue(
            remoteAttachmentSetRejection(
                listOf(50 * mb, 50 * mb, 1), RemoteAttachmentChannel.RELAY,
            ) != null,
        )
        assertTrue(
            remoteAttachmentSetRejection(
                List(11) { 1024L }, RemoteAttachmentChannel.LAN,
            ) != null,
        )
        // Large-file hint is non-blocking wording only.
        assertNull(remoteLargeFileHint(1024, RemoteAttachmentChannel.LAN))
        assertTrue(
            remoteLargeFileHint(25 * mb + 1, RemoteAttachmentChannel.LAN)!!
                .contains("不限制大小"),
        )
        assertTrue(
            remoteLargeFileHint(25 * mb + 1, RemoteAttachmentChannel.RELAY)!!
                .contains("流量"),
        )
        assertEquals(
            RemoteAttachmentChannel.LAN,
            RemoteAttachmentChannel.fromTransport("lan"),
        )
        assertEquals(
            RemoteAttachmentChannel.RELAY,
            RemoteAttachmentChannel.fromTransport("relay"),
        )
        assertEquals(
            RemoteAttachmentChannel.RELAY,
            RemoteAttachmentChannel.fromTransport(null),
        )
    }

    @Test
    fun remoteAttachmentChunkMath() {
        assertEquals(0, remoteAttachmentChunkCount(0))
        assertEquals(1, remoteAttachmentChunkCount(1))
        assertEquals(
            1,
            remoteAttachmentChunkCount(
                RemoteAttachmentLimits.CHUNK_BYTES.toLong(),
            ),
        )
        assertEquals(
            2,
            remoteAttachmentChunkCount(
                RemoteAttachmentLimits.CHUNK_BYTES.toLong() + 1,
            ),
        )
        assertEquals(
            267,
            remoteAttachmentChunkCount(
                RemoteAttachmentLimits.RELAY_MAX_SINGLE_BYTES,
            ),
        )
        assertEquals(
            134,
            remoteAttachmentChunkCount(25L * 1024 * 1024),
        )
    }

    @Test
    fun remoteImageCompressionDecision() {
        // Large photo compresses when the toggle is on.
        assertTrue(
            remoteImageNeedsCompression("a.jpg", 8L * 1024 * 1024, 4000, 3000, true),
        )
        // Toggle off keeps the original.
        assertFalse(
            remoteImageNeedsCompression("a.jpg", 8L * 1024 * 1024, 4000, 3000, false),
        )
        // Small image passes through.
        assertFalse(remoteImageNeedsCompression("a.jpg", 200_000, 800, 600, true))
        // Wide but light image still shrinks to the dimension cap.
        assertTrue(remoteImageNeedsCompression("a.png", 200_000, 6000, 500, true))
        // GIF keeps animation; non-images never compress.
        assertFalse(
            remoteImageNeedsCompression("a.gif", 8L * 1024 * 1024, 4000, 3000, true),
        )
        assertFalse(
            remoteImageNeedsCompression("a.pdf", 8L * 1024 * 1024, 0, 0, true),
        )
    }
}
