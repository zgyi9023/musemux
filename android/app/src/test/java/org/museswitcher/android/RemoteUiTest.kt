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
import org.museswitcher.android.data.remote.normalizeGroupWorkflow
import org.museswitcher.android.data.remote.remoteGroupTarget
import org.museswitcher.android.data.remote.remoteGroupTargets

/** Remote-host UI helpers: @targets, mention picker, LAN pairing, modes. */
class RemoteUiTest {

    @Test
    fun groupTargetMatchesLeadingMention() {
        val members = listOf("主号", "小一", "小一号")
        assertEquals("小一", remoteGroupTarget("@小一 看一下这个", members))
        assertEquals("小一号", remoteGroupTarget("@小一号 看一下", members))
        assertEquals("主号", remoteGroupTarget("@主号", members))
        assertEquals("小一", remoteGroupTarget("@小一\n第二行", members))
    }

    @Test
    fun groupTargetNullForWholeGroup() {
        val members = listOf("主号", "小一")
        assertNull(remoteGroupTarget("大家一起看", members))
        assertNull(remoteGroupTarget("问一下@小一", members))
        assertNull(remoteGroupTarget("@不存在的人 你好", members))
        assertNull(remoteGroupTarget("@小一", emptyList()))
    }

    @Test
    fun groupTargetsMentionAllExplicit() {
        val members = listOf("主号", "小一", "小二")
        assertTrue(remoteGroupTargets("@全体成员 开工", members).mentionAll)
        assertTrue(remoteGroupTargets("大家注意 @全体 看一下", members).mentionAll)
        assertTrue(remoteGroupTargets("@all go", members).mentionAll)
        assertTrue(remoteGroupTargets("＠全体成员 开工", members).mentionAll)
        assertFalse(remoteGroupTargets("@小一 开工", members).mentionAll)
    }

    @Test
    fun groupTargetsSingleAndMultipleMembers() {
        val members = listOf("主号", "小一", "小一号", "小二")
        assertEquals(
            listOf("小一"),
            remoteGroupTargets("@小一 看一下", members).memberNames,
        )
        assertEquals(
            listOf("小一号", "小二"),
            remoteGroupTargets("@小一号 和 @小二 一起", members).memberNames,
        )
        assertEquals(
            emptyList<String>(),
            remoteGroupTargets("没有点名", members).memberNames,
        )
        // Email-like @ is not a mention.
        assertEquals(
            emptyList<String>(),
            remoteGroupTargets("mail a@小一.com", members).memberNames,
        )
    }

    @Test
    fun activeMentionQueryAsciiAndFullwidth() {
        assertEquals("", activeMentionQuery("@", 1)?.query)
        assertEquals("小", activeMentionQuery("你好 @小", 5)?.query)
        assertEquals("小一", activeMentionQuery("＠小一", 3)?.query)
        assertEquals(3, activeMentionQuery("你好 @小", 5)?.atIndex)
        // Closed by space / no @ / email-like: no picker.
        assertNull(activeMentionQuery("@小一 看", 6))
        assertNull(activeMentionQuery("你好", 2))
        assertNull(activeMentionQuery("a@b", 3))
        // Cursor before the @: no picker.
        assertNull(activeMentionQuery("你好 @小一", 2))
    }

    @Test
    fun applyAndInsertMention() {
        val text = "任务 @小"
        val mention = activeMentionQuery(text, text.length)!!
        val (next, cursor) = applyMention(text, text.length, mention, "小一")
        assertEquals("任务 @小一 ", next)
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
    fun workflowModeNormalization() {
        assertEquals("parallel", normalizeGroupWorkflow(null))
        assertEquals("parallel", normalizeGroupWorkflow(""))
        assertEquals("parallel", normalizeGroupWorkflow("bogus"))
        assertEquals("commander", normalizeGroupWorkflow("commander"))
        assertEquals("review", normalizeGroupWorkflow("review"))
        assertEquals("a2a_relay", normalizeGroupWorkflow("a2a_relay"))
    }
}
