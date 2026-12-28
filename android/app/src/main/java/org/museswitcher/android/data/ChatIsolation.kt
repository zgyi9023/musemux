package org.museswitcher.android.data

/**
 * 1.13.8 per-chat isolation switches (Mac parity, see
 * AppController.setChatIsolation):
 * - syncToOtherDevices (default on): off = local-only, invisible to
 *   the other device, excluded from relay snapshot/dispatch and
 *   WebDAV sync records (frozen, so the other copy is kept unless
 *   deleteRemoteCopy was chosen).
 * - memoryIsolated (default off): turning sync off auto-turns it on;
 *   the user may turn it back off. Toggling bumps the protocol
 *   session epoch so isolated/shared histories never share a thread.
 *
 * Boundary: Mux guarantees no cross-device sync and no cross-chat
 * context injection; whether a member Muse account's own platform
 * memory learns from messages is decided by the platform — strong
 * isolation needs a dedicated account.
 */
fun applyGroupIsolation(
    group: GroupChatRecord,
    sync: Boolean?,
    isolated: Boolean?,
    deleteRemoteCopy: Boolean?,
): GroupChatRecord {
    var g = group
    if (sync != null) g = g.copy(syncToOtherDevices = sync)
    if (isolated != null) g = g.copy(memoryIsolated = isolated)
    if (group.syncToOtherDevices && !g.syncToOtherDevices && isolated == null) {
        g = g.copy(memoryIsolated = true)
    }
    g = if (!g.syncToOtherDevices) {
        if (deleteRemoteCopy != null) {
            g.copy(remoteCopyDeletePending = deleteRemoteCopy)
        } else {
            g
        }
    } else {
        g.copy(remoteCopyDeletePending = false)
    }
    if (g.memoryIsolated != group.memoryIsolated) {
        g = g.copy(
            protocolTopicEpoch = g.protocolTopicEpoch + 1,
            protocolSessions = emptyList(),
            threadBindings = emptyList(),
            contextDelivery = emptyList(),
            briefAcks = emptyList(),
        )
    }
    return g
}

fun applyDirectIsolation(
    chat: DirectChatRecord,
    sync: Boolean?,
    isolated: Boolean?,
    deleteRemoteCopy: Boolean?,
): DirectChatRecord {
    var c = chat
    if (sync != null) c = c.copy(syncToOtherDevices = sync)
    if (isolated != null) c = c.copy(memoryIsolated = isolated)
    if (chat.syncToOtherDevices && !c.syncToOtherDevices && isolated == null) {
        c = c.copy(memoryIsolated = true)
    }
    c = if (!c.syncToOtherDevices) {
        if (deleteRemoteCopy != null) {
            c.copy(remoteCopyDeletePending = deleteRemoteCopy)
        } else {
            c
        }
    } else {
        c.copy(remoteCopyDeletePending = false)
    }
    if (c.memoryIsolated != chat.memoryIsolated) {
        c = c.copy(isolationEpoch = c.isolationEpoch + 1)
    }
    return c
}
