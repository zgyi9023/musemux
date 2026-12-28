package org.museswitcher.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.museswitcher.android.data.DirectChatRecord
import org.museswitcher.android.data.GroupChatMessage
import org.museswitcher.android.data.GroupChatRecord
import org.museswitcher.android.data.MemberKey
import org.museswitcher.android.data.PersistedAppState
import org.museswitcher.android.data.SyncEngine
import org.museswitcher.android.data.SyncKnownEntry
import org.museswitcher.android.data.SyncRecord
import org.museswitcher.android.data.SyncState
import org.museswitcher.android.data.applyDirectIsolation
import org.museswitcher.android.data.applyGroupIsolation
import org.museswitcher.android.group.EligibleMember
import org.museswitcher.android.group.buildGroupMemberPrompt

class ChatIsolationTest {
    private fun group(
        sync: Boolean = true,
        iso: Boolean = false,
    ) = GroupChatRecord(
        id = "g1", name = "群", members = listOf(MemberKey.muse("a1")),
        sharedContext = "共享秘密上下文",
        brief = org.museswitcher.android.data.GroupBrief(
            version = 1, text = "团队简报秘密", updatedAtMs = 1,
        ),
        syncToOtherDevices = sync, memoryIsolated = iso,
        messages = listOf(
            GroupChatMessage(id = "m1", role = "user", content = "hi"),
        ),
    )

    @Test
    fun fourCombinations() {
        // 同步+不隔离 (default)
        var g = group()
        assertTrue(g.syncToOtherDevices); assertFalse(g.memoryIsolated)
        // 同步+隔离
        g = applyGroupIsolation(g, sync = null, isolated = true, null)
        assertTrue(g.syncToOtherDevices); assertTrue(g.memoryIsolated)
        assertEquals(1, g.protocolTopicEpoch)
        // 不同步 -> 隔离自动开
        g = applyGroupIsolation(group(), sync = false, isolated = null, null)
        assertFalse(g.syncToOtherDevices); assertTrue(g.memoryIsolated)
        // 不同步+手动关隔离
        g = applyGroupIsolation(g, sync = null, isolated = false, null)
        assertFalse(g.syncToOtherDevices); assertFalse(g.memoryIsolated)
        // 重新同步清 delete pending
        g = applyGroupIsolation(
            g.copy(remoteCopyDeletePending = true),
            sync = true, isolated = null, null,
        )
        assertTrue(g.syncToOtherDevices); assertFalse(g.remoteCopyDeletePending)
    }

    @Test
    fun directAutoIsolationAndEpoch() {
        val c = DirectChatRecord(id = "d1", member = MemberKey.muse("a1"))
        val off = applyDirectIsolation(c, sync = false, isolated = null, null)
        assertFalse(off.syncToOtherDevices); assertTrue(off.memoryIsolated)
        assertEquals(1, off.isolationEpoch)
        val manual = applyDirectIsolation(off, null, isolated = false, null)
        assertFalse(manual.memoryIsolated)
        assertEquals(2, manual.isolationEpoch)
    }

    @Test
    fun localOnlyExcludedFromSyncPayloadsAndFrozen() {
        val synced = group().copy(id = "g-sync", name = "同步群")
        val local = group(sync = false, iso = true).copy(id = "g-local")
        val state = PersistedAppState(groupChats = listOf(synced, local))
        val payloads = SyncEngine.derivePayloads(state, null)
        assertTrue(payloads.containsKey("group:g-sync"))
        assertFalse(payloads.containsKey("group:g-local"))
        assertFalse(payloads.keys.any { it.startsWith("message:g-local:") })
        // Previously synced local-only records freeze (no tombstone).
        val known = mapOf(
            "group:g-local" to SyncKnownEntry("sha1", 100, "dev", 1, false),
            "message:g-local:m1" to SyncKnownEntry("sha2", 100, "dev", 2, false),
        )
        val (records, _) = SyncEngine.stampLocal(
            payloads,
            SyncState(deviceId = "dev", known = known),
            nowMs = 200,
            frozenPrefixes = SyncEngine.frozenRecordPrefixes(state),
        )
        val frozen = records.filter { it.recordId.contains("g-local") }
        assertEquals(2, frozen.size)
        assertTrue(frozen.none { it.deleted })
        assertTrue(frozen.all { it.payloadJson.isEmpty() })
        // Explicit delete choice -> tombstones.
        val delState = PersistedAppState(
            groupChats = listOf(
                synced, local.copy(remoteCopyDeletePending = true),
            ),
        )
        val (delRecords, _) = SyncEngine.stampLocal(
            SyncEngine.derivePayloads(delState, null),
            SyncState(deviceId = "dev", known = known),
            nowMs = 200,
            frozenPrefixes = SyncEngine.frozenRecordPrefixes(delState),
        )
        assertTrue(
            delRecords.filter { it.recordId.contains("g-local") }
                .all { it.deleted },
        )
    }

    @Test
    fun isolatedPromptSkipsSharedContextAndBrief() {
        val member = MemberKey.muse("a1")
        val eligible = listOf(EligibleMember(member, "甲"))
        val shared = buildGroupMemberPrompt(
            group = group(), memberKey = member, memberAlias = "甲",
            eligibleMembers = eligible, rawUserContent = "问题",
            includeKnowledge = true, briefSegment = "[团队共享简报] 简报秘密",
        )
        assertTrue(shared.combinedWebPrompt.contains("共享秘密上下文"))
        val iso = buildGroupMemberPrompt(
            group = group(iso = true), memberKey = member, memberAlias = "甲",
            eligibleMembers = eligible, rawUserContent = "问题",
            includeKnowledge = true, briefSegment = "[团队共享简报] 简报秘密",
        )
        assertFalse(iso.combinedWebPrompt.contains("共享秘密上下文"))
        assertFalse(iso.combinedWebPrompt.contains("简报秘密"))
        assertTrue(iso.combinedWebPrompt.contains("记忆隔离声明"))
    }

    @Test
    fun applyNeverTouchesLocalOnlyChat() {
        val local = group(sync = false, iso = true)
        val state = PersistedAppState(groupChats = listOf(local))
        val remote = SyncRecord(
            recordId = "group:g1", kind = "group", syncUpdatedAtMs = 999,
            syncDeviceId = "other", syncSeq = 9, deleted = true,
            payloadJson = "", payloadSha256 = "",
        )
        val (next, _) = SyncEngine.applyRecordsWithWarnings(
            state, listOf(remote), null,
        )
        assertEquals(1, next.groupChats.size)
        assertEquals("群", next.groupChats[0].name)
    }
}
