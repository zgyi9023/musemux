package org.museswitcher.android

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.museswitcher.android.data.AccountRecord
import org.museswitcher.android.data.AppSettings
import org.museswitcher.android.data.BackupCrypto
import org.museswitcher.android.data.GroupChatMessage
import org.museswitcher.android.data.GroupChatRecord
import org.museswitcher.android.data.MemberKey
import org.museswitcher.android.data.PersistedAppState
import org.museswitcher.android.data.SyncEngine
import org.museswitcher.android.data.SyncState
import org.museswitcher.android.data.WebDavConfig
import java.io.BufferedInputStream
import java.net.ServerSocket
import kotlin.concurrent.thread
import java.util.concurrent.ConcurrentHashMap

/**
 * Milestone C acceptance (JVM): two simulated devices against a local
 * in-process WebDAV server. Covers config both ways, group messages both
 * ways, offline incremental catch-up, conflict keeps a copy, deletion
 * propagation, wrong passphrase destroys nothing, and incremental upload
 * size for a one-message change.
 */
class SyncEngineTest {
    private lateinit var serverSocket: ServerSocket
    @Volatile private var serverRunning = false
    private val files = ConcurrentHashMap<String, ByteArray>()
    private lateinit var cfg: WebDavConfig
    private val pass = "test-passphrase-123"

    @Before
    fun setUp() {
        files.clear()
        serverSocket = ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"))
        serverRunning = true
        thread(isDaemon = true) {
            while (serverRunning) {
                val socket = try { serverSocket.accept() } catch (_: Exception) { break }
                thread(isDaemon = true) { handle(socket) }
            }
        }
        cfg = WebDavConfig(
            url = "http://127.0.0.1:${serverSocket.localPort}/dav/",
            username = "u", password = "p",
        )
    }

    private fun handle(socket: java.net.Socket) {
        socket.use { sock ->
            val input = BufferedInputStream(sock.getInputStream())
            val headerBytes = mutableListOf<Byte>()
            var matched = 0
            while (true) {
                val b = input.read()
                if (b < 0) return
                headerBytes += b.toByte()
                matched = when {
                    matched == 0 && b == '\r'.code -> 1
                    matched == 1 && b == '\n'.code -> 2
                    matched == 2 && b == '\r'.code -> 3
                    matched == 3 && b == '\n'.code -> 4
                    else -> if (b == '\r'.code) 1 else 0
                }
                if (matched == 4) break
            }
            val header = headerBytes.toByteArray().toString(Charsets.UTF_8)
            val lines = header.lines()
            val parts = lines.first().split(" ")
            val method = parts[0]
            val path = parts[1].substringBefore('?')
            val contentLength = lines.firstOrNull { it.lowercase().startsWith("content-length:") }
                ?.substringAfter(':')?.trim()?.toIntOrNull() ?: 0
            val body = ByteArray(contentLength)
            var read = 0
            while (read < contentLength) {
                val n = input.read(body, read, contentLength - read)
                if (n < 0) break
                read += n
            }
            val out = sock.getOutputStream()
            fun respond(code: Int, payload: ByteArray? = null) {
                val head = "HTTP/1.1 $code X\r\nContent-Length: ${payload?.size ?: 0}\r\nConnection: close\r\n\r\n"
                out.write(head.toByteArray(Charsets.UTF_8))
                if (payload != null) out.write(payload)
                out.flush()
            }
            when (method) {
                "GET" -> {
                    val data = files[path]
                    if (data == null) respond(404) else respond(200, data)
                }
                "PUT" -> { files[path] = body; respond(201) }
                "MKCOL" -> respond(201)
                else -> respond(405)
            }
        }
    }

    @After
    fun tearDown() {
        serverRunning = false
        runCatching { serverSocket.close() }
    }

    private fun device(id: String, alias: String = "成员A") = PersistedAppState(
        accounts = listOf(
            AccountRecord(id = "acc-1", alias = alias, email = "a@example.org", createdAtMs = 1000),
            AccountRecord(id = "acc-2", alias = "成员B", createdAtMs = 1001),
        ),
        settings = AppSettings(),
        groupChats = listOf(
            GroupChatRecord(
                id = "g1", name = "群一",
                members = listOf(MemberKey.muse("acc-1"), MemberKey.muse("acc-2")),
                createdAtMs = 1000,
                messages = listOf(
                    GroupChatMessage(
                        id = "m1", role = "user", senderName = "我",
                        content = "第一条", createdAtMs = 2000, status = "done",
                    )
                ),
            )
        ),
        syncState = SyncState(deviceId = id),
    )

    private fun sync(state: PersistedAppState, passphrase: String = pass, now: Long): Pair<PersistedAppState, org.museswitcher.android.data.SyncResult> {
        var next = state
        val result = runBlocking {
            SyncEngine.syncViaWebDav(state, cfg, passphrase, null, nowMs = now) { next = it }
        }
        return next to result
    }

    @Test
    fun bidirectionalConfigAndMessagesOfflineCatchUpAndIncrementalSize() {
        var a = device("mac-test")
        var b = device("android-test")
        // A first, then B pairs with same passphrase.
        a = sync(a, now = 10_000).first
        val (b1, _) = sync(b, now = 11_000); b = b1
        assertEquals("成员A", b.accounts.first { it.id == "acc-1" }.alias)
        assertEquals(1, b.groupChats[0].messages.size)

        // B renames account + adds a message; A pulls both.
        b = b.copy(
            accounts = b.accounts.map { if (it.id == "acc-1") it.copy(alias = "成员A改") else it },
            groupChats = b.groupChats.map { g ->
                g.copy(messages = g.messages + GroupChatMessage(
                    id = "m2", role = "assistant", sender = MemberKey.muse("acc-1"),
                    senderName = "成员A改", content = "第二条", createdAtMs = 3000, status = "done",
                ))
            },
        )
        b = sync(b, now = 12_000).first
        a = sync(a, now = 13_000).first
        assertEquals("成员A改", a.accounts.first { it.id == "acc-1" }.alias)
        assertEquals(listOf("m1", "m2"), a.groupChats[0].messages.map { it.id })

        // Offline: A edits while "offline" (no sync), B edits another
        // record and syncs; A reconnects and both converge, no dupes.
        a = a.copy(groupChats = a.groupChats.map { g ->
            g.copy(messages = g.messages + GroupChatMessage(
                id = "m3", role = "user", senderName = "我",
                content = "离线写的", createdAtMs = 4000, status = "done",
            ))
        })
        b = b.copy(settings = b.settings.copy(darkMode = "dark"))
        b = sync(b, now = 14_000).first
        val (a2, catchUp) = sync(a, now = 15_000); a = a2
        assertTrue(catchUp.pushedShards >= 1)
        assertEquals("dark", a.settings.darkMode)
        b = sync(b, now = 16_000).first
        assertEquals(listOf("m1", "m2", "m3"), b.groupChats[0].messages.map { it.id })

        // Incremental size: change one message only.
        val totalRemote = files.values.sumOf { it.size }
        a = a.copy(groupChats = a.groupChats.map { g ->
            g.copy(messages = g.messages.map { if (it.id == "m3") it.copy(content = "离线写的（改）") else it })
        })
        val (_, inc) = sync(a, now = 17_000)
        assertEquals(1, inc.pushedShards)
        assertTrue(
            "incremental upload ${inc.uploadedBytes}B should be far below remote total ${totalRemote}B",
            inc.uploadedBytes < totalRemote,
        )
        println("INCREMENTAL uploaded=${inc.uploadedBytes}B remoteTotal=${totalRemote}B shards=${files.size}")
    }

    @Test
    fun conflictKeepsCopyAndDeletionPropagates() {
        var a = device("mac-test")
        var b = device("android-test")
        a = sync(a, now = 10_000).first
        b = sync(b, now = 11_000).first
        // Both rename the same account before either syncs again.
        a = a.copy(accounts = a.accounts.map { if (it.id == "acc-1") it.copy(alias = "A版") else it })
        b = b.copy(accounts = b.accounts.map { if (it.id == "acc-1") it.copy(alias = "B版") else it })
        a = sync(a, now = 12_000).first
        val (b2, res) = sync(b, now = 13_000); b = b2
        assertEquals(1, res.conflictCount)
        assertEquals(1, b.syncState.conflicts.size)
        val kept = b.accounts.first { it.id == "acc-1" }.alias
        val discarded = b.syncState.conflicts[0].discardedPayloadJson
        assertTrue(kept == "A版" || kept == "B版")
        assertTrue(discarded.contains(if (kept == "A版") "B版" else "A版"))
        a = sync(a, now = 14_000).first
        assertEquals(kept, a.accounts.first { it.id == "acc-1" }.alias)

        // Deletion propagates as a tombstone.
        a = a.copy(groupChats = a.groupChats.map { g ->
            g.copy(messages = g.messages.filterNot { it.id == "m1" })
        })
        a = sync(a, now = 15_000).first
        b = sync(b, now = 16_000).first
        assertTrue(b.groupChats[0].messages.isEmpty())
        // And stays deleted on a further round (no resurrection).
        a = sync(a, now = 17_000).first
        assertTrue(a.groupChats[0].messages.isEmpty())
    }

    @Test
    fun wrongPassphraseDestroysNothing() {
        var a = device("mac-test")
        a = sync(a, now = 10_000).first
        val remoteBefore = files.mapValues { it.value.copyOf() }
        val b = device("android-test", alias = "本地名")
        try {
            sync(b, passphrase = "wrong-passphrase-99", now = 11_000)
            fail("wrong passphrase must throw")
        } catch (e: Exception) {
            assertTrue(e.message!!.contains("口令错误"))
        }
        // Remote untouched, and a correct sync afterwards still works.
        assertEquals(remoteBefore.keys, files.keys)
        for ((k, v) in remoteBefore) assertTrue(v.contentEquals(files[k]))
        val (b2, _) = sync(b, now = 12_000)
        assertEquals("成员A", b2.accounts.first { it.id == "acc-1" }.alias)
    }

    @Test
    fun manualPackageRoundTripAndNoCookies() {
        val a = device("mac-test")
        val bytes = SyncEngine.exportPackage(a, pass, null)
        val text = bytes.toString(Charsets.UTF_8)
        assertFalse(text.contains("第一条")) // encrypted at rest
        val empty = PersistedAppState(syncState = SyncState(deviceId = "android-test"))
        val (merged, res) = SyncEngine.importPackage(empty, bytes, pass, null, nowMs = 20_000)
        assertTrue(res.appliedRecords >= 4)
        assertEquals(2, merged.accounts.size)
        assertEquals("unknown", merged.accounts[0].authState) // login never syncs
        assertEquals("第一条", merged.groupChats[0].messages[0].content)
        try {
            SyncEngine.importPackage(empty, bytes, "wrong-passphrase-99", null)
            fail("wrong passphrase must throw")
        } catch (e: Exception) {
            assertTrue(e.message!!.contains("口令错误"))
        }
        // Short passphrase rejected for new sync packages.
        try {
            SyncEngine.exportPackage(a, "short", null)
            fail("short passphrase must throw")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("12"))
        }
    }

    @Test
    fun crossPlatformPackageInterop() {
        // Export for the Swift harness to import; import the Swift
        // harness's package when present (cross-platform wire check).
        // P1: the exported package also carries brief/acks/memberModels,
        // a direct chat, and model labels for the Mac side to verify.
        val base = device("android-test")
        val enriched = base.copy(
            groupChats = base.groupChats.map { g ->
                g.copy(
                    brief = org.museswitcher.android.data.GroupBrief(
                        version = 2, text = "简报正文", prevText = "旧简报",
                        updatedAtMs = 1500, updatedBy = "成员A",
                    ),
                    briefAcks = listOf(
                        org.museswitcher.android.data.GroupBriefAck(
                            MemberKey.muse("acc-1"), version = 2, updatedAtMs = 1600,
                        ),
                    ),
                    memberModels = listOf(
                        org.museswitcher.android.data.GroupMemberModel(
                            MemberKey("api", "agent-1"), "gpt-x", 1700,
                        ),
                    ),
                    messages = g.messages + GroupChatMessage(
                        id = "m2", role = "assistant",
                        sender = MemberKey("api", "agent-1"), senderName = "外部",
                        content = "模型回复", createdAtMs = 2500, status = "done",
                        model = "gpt-x",
                    ),
                )
            },
            directChats = listOf(
                org.museswitcher.android.data.DirectChatRecord(
                    id = "d1", member = MemberKey("api", "agent-1"),
                    title = "与 外部 的单聊", createdAtMs = 1000, updatedAtMs = 2000,
                    model = "gpt-x",
                    messages = listOf(
                        GroupChatMessage(
                            id = "dm1", role = "assistant",
                            sender = MemberKey("api", "agent-1"), senderName = "外部",
                            content = "单聊回复", createdAtMs = 2000, status = "done",
                            model = "gpt-x",
                        ),
                    ),
                ),
            ),
        )
        val bytes = SyncEngine.exportPackage(enriched, pass, null)
        java.io.File("/tmp/pkg-from-android.musesync").writeBytes(bytes)
        val fromMac = java.io.File("/tmp/pkg-from-mac.musesync")
        org.junit.Assume.assumeTrue("no Mac package present", fromMac.isFile)
        val empty = PersistedAppState(syncState = SyncState(deviceId = "android-test"))
        val (merged, _) = SyncEngine.importPackage(empty, fromMac.readBytes(), pass, null, nowMs = 30_000)
        assertEquals(2, merged.accounts.size)
        assertTrue(merged.groupChats[0].messages.any { it.content == "第二条" })
        // P1 records from Mac (when the package carries them).
        if (merged.directChats.isNotEmpty()) {
            assertEquals("gpt-x", merged.directChats[0].model)
            assertTrue(merged.directChats[0].messages.any { it.model == "gpt-x" })
        }
        if (merged.groupChats[0].brief != null) {
            assertEquals(2, merged.groupChats[0].brief!!.version)
            assertTrue(merged.groupChats[0].memberModels.any { it.model == "gpt-x" })
        }
        // No-op check: re-deriving payloads from the imported state must
        // hash identically to the Mac records (canonical JSON), or every
        // cross-device sync would re-upload unchanged records.
        val derived = SyncEngine.derivePayloads(merged, null)
        for ((recordId, known) in merged.syncState.known) {
            if (known.deleted || recordId.startsWith("artifact:") ||
                recordId.startsWith("artifactChunk:")
            ) continue
            val payload = derived[recordId]?.second
            assertTrue("missing derived $recordId", payload != null)
            assertEquals(
                "canonical hash mismatch for $recordId",
                known.payloadSha256,
                SyncEngine.sha256Hex(payload!!.toByteArray(Charsets.UTF_8)),
            )
        }
        println("CROSS-PLATFORM mac->android package OK (canonical no-op verified)")
    }

    @Test
    fun autoSyncDefaultOffAndNotSynced() {
        // Milestone D: default OFF, device-local (not in settings payload).
        assertFalse(AppSettings().autoSyncEnabled)
        val on = device("mac-test").copy(
            settings = AppSettings(autoSyncEnabled = true)
        )
        val payload = SyncEngine.derivePayloads(on, null)["settings:global"]!!.second
        assertFalse(payload.contains("autoSync"))
    }

    @Test
    fun envelopeIterations600kAndOldBackupStillDecrypts() {
        val bytes = SyncEngine.exportPackage(device("mac-test"), pass, null)
        val header = BackupCrypto.parseEnvelopeHeader(bytes)
        assertEquals("muse-switcher-sync-v2", header.format)
        assertEquals(600_000, header.iterations)
        // Old .musebackup (150k, min 4) unchanged.
        val payload = org.museswitcher.android.data.BackupPayload(
            accounts = listOf(org.museswitcher.android.data.BackupAccountDto(id = "x", alias = "x")),
        )
        val oldJson = BackupCrypto.encryptToJson(payload, "abcd")
        val decoded = BackupCrypto.decryptEnvelopeBytes(oldJson.toByteArray(), "abcd")
        assertEquals(1, decoded.accounts.size)
    }
}
