package org.museswitcher.android

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.museswitcher.android.data.AccountRecord
import org.museswitcher.android.data.AppSettings
import org.museswitcher.android.data.ArtifactBodyRef
import org.museswitcher.android.data.ChunkMetaRef
import org.museswitcher.android.data.DirectChatRecord
import org.museswitcher.android.data.ExternalAgentRecord
import org.museswitcher.android.data.GroupArtifact
import org.museswitcher.android.data.GroupBrief
import org.museswitcher.android.data.GroupBriefAck
import org.museswitcher.android.data.GroupChatAttachment
import org.museswitcher.android.data.GroupChatMessage
import org.museswitcher.android.data.GroupChatRecord
import org.museswitcher.android.data.GroupMemberModel
import org.museswitcher.android.data.MemberKey
import org.museswitcher.android.data.MuseJson
import org.museswitcher.android.data.PersistedAppState
import org.museswitcher.android.data.QuotaInfo
import org.museswitcher.android.data.SyncEngine
import org.museswitcher.android.data.SyncGroupPayload
import org.museswitcher.android.data.SyncMessagePayload
import org.museswitcher.android.data.SyncRecord
import org.museswitcher.android.data.SyncState
import org.museswitcher.android.data.briefDeliveryFor
import org.museswitcher.android.data.chatCompletionsEndpoint
import org.museswitcher.android.data.classifyAttachmentKind
import org.museswitcher.android.data.editedBrief
import org.museswitcher.android.data.exportGroupJson
import org.museswitcher.android.data.exportGroupMarkdown
import org.museswitcher.android.data.mimeForFileName
import org.museswitcher.android.data.modelsEndpoint
import org.museswitcher.android.data.parseArtifactChunkRecordId
import org.museswitcher.android.data.parseModelsResponse
import org.museswitcher.android.data.planArtifactChunks
import org.museswitcher.android.data.prunePlan
import org.museswitcher.android.data.quotaStaleness
import org.museswitcher.android.data.quotaUsedPercent
import org.museswitcher.android.data.resolveEffectiveModel
import org.museswitcher.android.data.searchGroupMessages
import org.museswitcher.android.data.selectArtifactBodies
import org.museswitcher.android.data.shouldAvoidQuota
import org.museswitcher.android.data.validateAttachmentSet
import org.museswitcher.android.data.verifyArtifactBody
import org.museswitcher.android.data.verifyChunkSet
import org.museswitcher.android.group.DirectDispatcher
import org.museswitcher.android.group.ExternalTransport
import org.museswitcher.android.group.GroupStateAccess
import org.museswitcher.android.group.SidecarRunner
import org.museswitcher.android.protocol.ProtocolChannel
import java.io.BufferedInputStream
import java.io.File
import java.net.ServerSocket
import java.nio.file.Files
import kotlin.concurrent.thread

/**
 * P1 acceptance (JVM): media/brief/quota/search/export/prune/model
 * logic, sync derive/apply for direct chats + brief + member models +
 * artifact chunks, old-record canonical no-op, external config never
 * syncs, API transport streaming/models/fallback, direct-dispatch
 * explicit failures (unconfigured / CLI / API attachment kinds).
 */
class P1Test {

    // ---------- item 1: media ----------

    @Test
    fun mediaClassifyMimeValidateVerify() {
        assertEquals("video", classifyAttachmentKind("video/mp4", "a.mp4"))
        assertEquals("image", classifyAttachmentKind("image/png", "a.png"))
        assertEquals("file", classifyAttachmentKind("application/pdf", "a.pdf"))
        assertEquals("video/mp4", mimeForFileName("clip.MP4"))
        assertEquals("application/pdf", mimeForFileName("doc.pdf"))
        val many = (1..5).map {
            GroupChatAttachment(id = "a$it", kind = "file", sizeBytes = 10)
        }
        assertNotNull(validateAttachmentSet(many))
        assertNull(validateAttachmentSet(many.take(4)))
        // 1.13.10 phone-local: no size cap, count cap retained.
        val huge = (1..4).map {
            GroupChatAttachment(
                id = "h$it", kind = "file",
                sizeBytes = 500L * 1024 * 1024,
            )
        }
        assertNull(validateAttachmentSet(huge))
        assertNotNull(
            validateAttachmentSet(
                huge + GroupChatAttachment(
                    id = "h5", kind = "file", sizeBytes = 1,
                ),
            ),
        )
        // Hash failure is explicit, never silent.
        assertTrue(
            verifyArtifactBody(100, "aaa", reportedSize = 100, reportedSha256 = "bbb")!!
                .contains("哈希校验失败"),
        )
        assertTrue(
            verifyArtifactBody(100, "aaa", reportedSize = 99)!!.contains("大小校验失败"),
        )
        assertNull(verifyArtifactBody(100, "aaa", 100, "AAA"))
    }

    // ---------- item 3: brief ----------

    @Test
    fun briefVersioningAndIncrementalDelivery() {
        val v1 = editedBrief(null, "目标：交付\n约束：只读", "成员B", 1000)
        assertEquals(1, v1.version)
        assertNull(v1.prevText)
        val v2 = editedBrief(v1, "目标：交付\n约束：只读\n新增：周五前", "成员C", 2000)
        assertEquals(2, v2.version)
        assertEquals(v1.text, v2.prevText)
        // Up to date: nothing.
        assertEquals("", briefDeliveryFor(v2, 2).segment)
        // One behind: changed lines only.
        val inc = briefDeliveryFor(v2, 1)
        assertEquals(2, inc.version)
        assertTrue(inc.segment.contains("新增：周五前"))
        assertFalse(inc.segment.contains("目标：交付"))
        // Far behind: full brief.
        val full = briefDeliveryFor(v2, 0)
        assertTrue(full.segment.contains("目标：交付"))
        assertEquals("", briefDeliveryFor(null, 0).segment)
    }

    // ---------- item 4: quota ----------

    @Test
    fun quotaUsedAvoidStaleness() {
        assertEquals(95, quotaUsedPercent(QuotaInfo(remainingPercent = 5)))
        assertEquals(40, quotaUsedPercent(QuotaInfo(usedPercent = 40, remainingPercent = 5)))
        assertNull(quotaUsedPercent(null))
        val hot = AccountRecord(id = "a", alias = "成员B", quota = QuotaInfo(usedPercent = 92))
        assertTrue(shouldAvoidQuota(hot, 90))
        assertFalse(shouldAvoidQuota(hot, 95))
        val unknown = AccountRecord(id = "b", alias = "成员C")
        assertFalse(shouldAvoidQuota(unknown, 90))
        assertEquals("unknown", quotaStaleness(0, 10_000).level)
        assertEquals("fresh", quotaStaleness(9_000, 10_000).level)
        assertEquals("stale", quotaStaleness(1, 7L * 3600_000).level)
        assertEquals("very_stale", quotaStaleness(1, 25L * 3600_000).level)
        assertTrue(quotaStaleness(1, 25L * 3600_000).label.contains("过期"))
    }

    // ---------- item 5: search / export / prune ----------

    private fun sampleGroup() = GroupChatRecord(
        id = "g1", name = "群一",
        members = listOf(MemberKey.muse("acc-1"), MemberKey("api", "agent-1")),
        createdAtMs = 1000,
        brief = GroupBrief(version = 2, text = "简报正文", updatedAtMs = 1500),
        messages = listOf(
            GroupChatMessage(
                id = "m1", role = "user", senderName = "我",
                content = "请分析季度报表", createdAtMs = 2000, status = "done",
                attachments = listOf(
                    GroupChatAttachment(
                        id = "att1", kind = "video", mimeType = "video/mp4",
                        dataUrl = "", name = "clip.mp4", sizeBytes = 5_000_000,
                        localPath = "/data/secret/clip.mp4", sha256 = "abc",
                    ),
                ),
            ),
            GroupChatMessage(
                id = "m2", role = "assistant", sender = MemberKey("api", "agent-1"),
                senderName = "外部", content = "报表结论如下", createdAtMs = 3000,
                status = "done", model = "gpt-x",
                artifacts = listOf(
                    GroupArtifact(
                        id = "art1", kind = "video", name = "out.mp4",
                        mimeType = "video/mp4", sizeBytes = 123, sha256 = "def",
                        localPath = "/data/secret/out.mp4",
                    ),
                ),
            ),
        ),
    )

    @Test
    fun searchExportPrune() {
        val hits = searchGroupMessages(listOf(sampleGroup()), "报表")
        assertEquals(2, hits.size)
        assertEquals("m2", hits[0].messageId) // newest first
        assertTrue(searchGroupMessages(listOf(sampleGroup()), "不存在").isEmpty())

        val json = exportGroupJson(sampleGroup(), 9999)
        assertTrue(json.contains("gpt-x"))
        assertTrue(json.contains("clip.mp4"))
        assertFalse(json.contains("/data/secret")) // no local paths
        assertFalse(json.contains("dataUrl"))
        val md = exportGroupMarkdown(sampleGroup())
        assertTrue(md.contains("# 群一"))
        assertTrue(md.contains("团队共享简报 v2"))
        assertTrue(md.contains("gpt-x"))
        assertFalse(md.contains("/data/secret"))

        val now = 200L * 24 * 3600_000
        val msgs = (0 until 10).map { i ->
            GroupChatMessage(
                id = "m$i", role = "user", senderName = "我", content = "x",
                createdAtMs = now - (100 - i) * 24L * 3600_000, status = "done",
            )
        }
        // Both rules: older than 90d AND beyond newest 5.
        val (keep, prune) = prunePlan(msgs, keepDays = 90, keepCount = 5, nowMs = now)
        assertEquals(listOf("m0", "m1", "m2", "m3", "m4"), prune)
        assertEquals(5, keep.size)
        val (_, pruneNone) = prunePlan(msgs, keepDays = 0, keepCount = 0, nowMs = now)
        assertTrue(pruneNone.isEmpty())
    }

    // ---------- item 7: model selector logic ----------

    @Test
    fun modelResolutionAndEndpoints() {
        val muse = resolveEffectiveModel("muse", chosen = "gpt-x")
        assertEquals("默认模型", muse.model)
        assertFalse(muse.selectable)
        assertEquals("gpt-x", resolveEffectiveModel("api", chosen = "gpt-x").model)
        assertEquals(
            "cfg", resolveEffectiveModel("api", chosen = "", configModel = "cfg").model,
        )
        val cliNoPlaceholder = resolveEffectiveModel(
            "cli", chosen = "m1", configModel = "cfg", cliArgs = listOf("--fast"),
        )
        assertFalse(cliNoPlaceholder.selectable)
        assertEquals("cfg", cliNoPlaceholder.model)
        val cliPlaceholder = resolveEffectiveModel(
            "cli", chosen = "m1", configModel = "cfg",
            cliArgs = listOf("--model", "{model}"),
        )
        assertTrue(cliPlaceholder.selectable)
        assertEquals("m1", cliPlaceholder.model)

        assertEquals(
            listOf("a-model", "b-model"),
            parseModelsResponse(
                """{"data":[{"id":"b-model"},{"id":"a-model"},{"id":"a-model"}]}""",
            ),
        )
        assertTrue(parseModelsResponse("not json").isEmpty())
        assertEquals(
            "https://x.example/v1/models",
            modelsEndpoint("https://x.example/v1/chat/completions"),
        )
        assertEquals(
            "https://x.example/v1/chat/completions",
            chatCompletionsEndpoint("https://x.example/v1/"),
        )
    }

    // ---------- item 2: chunk logic ----------

    @Test
    fun chunkPlanSelectVerify() {
        val plan = planArtifactChunks("sha", 600L * 1024)
        assertEquals(2, plan.chunkCount)
        assertEquals(512 * 1024, plan.chunkBytes)
        assertEquals("sha" to 1, parseArtifactChunkRecordId("artifactChunk:sha:1"))
        assertNull(parseArtifactChunkRecordId("artifact:sha"))

        val (selected, skipped) = selectArtifactBodies(
            listOf(
                ArtifactBodyRef("a", 100),
                ArtifactBodyRef("a", 100), // dedupe
                ArtifactBodyRef("b", 10_000),
                ArtifactBodyRef("c", 950),
            ),
            maxFileBytes = 1000, maxTotalBytes = 1000,
        )
        assertEquals(listOf("a"), selected.map { it.sha256 })
        assertEquals(2, skipped.size)

        assertNull(
            verifyChunkSet(
                "sha", 600, 2,
                listOf(ChunkMetaRef(0, 512, 2), ChunkMetaRef(1, 88, 2)),
                reassembledSha256 = "sha",
            ),
        )
        assertTrue(
            verifyChunkSet("sha", 600, 2, listOf(ChunkMetaRef(0, 512, 2)))!!
                .contains("不完整"),
        )
        assertTrue(
            verifyChunkSet(
                "sha", 600, 2,
                listOf(ChunkMetaRef(0, 512, 2), ChunkMetaRef(1, 88, 2)),
                reassembledSha256 = "other",
            )!!.contains("哈希校验失败"),
        )
    }

    // ---------- sync derive/apply: brief, models, direct ----------

    private fun p1State(): PersistedAppState {
        val group = sampleGroup().copy(
            briefAcks = listOf(
                GroupBriefAck(MemberKey.muse("acc-1"), version = 2, updatedAtMs = 1600),
            ),
            memberModels = listOf(
                GroupMemberModel(MemberKey("api", "agent-1"), "gpt-x", 1700),
            ),
        )
        val direct = DirectChatRecord(
            id = "d1", member = MemberKey("api", "agent-1"),
            title = "与 外部 的单聊", createdAtMs = 1000, updatedAtMs = 2000,
            model = "gpt-x",
            messages = listOf(
                GroupChatMessage(
                    id = "dm1", role = "assistant", sender = MemberKey("api", "agent-1"),
                    senderName = "外部", content = "单聊回复", createdAtMs = 2000,
                    status = "done", model = "gpt-x",
                ),
            ),
        )
        return PersistedAppState(
            accounts = listOf(AccountRecord(id = "acc-1", alias = "成员B", createdAtMs = 1000)),
            groupChats = listOf(group),
            directChats = listOf(direct),
            activeDirectChatId = "d1",
            externalAgents = listOf(
                ExternalAgentRecord(
                    id = "agent-1", kind = "openai_api", name = "外部",
                    baseUrl = "https://api.example/v1", apiKey = "sk-secret-key",
                    model = "gpt-x", modelPresets = listOf("gpt-x"),
                ),
            ),
            syncState = SyncState(deviceId = "android-test"),
        )
    }

    private fun recordsOf(state: PersistedAppState, filesDir: File?): List<SyncRecord> =
        SyncEngine.derivePayloads(state, filesDir).entries.mapIndexed { i, (id, kindPayload) ->
            SyncRecord(
                recordId = id, kind = kindPayload.first, syncUpdatedAtMs = 5000,
                syncDeviceId = "mac-test", syncSeq = i.toLong(),
                payloadJson = kindPayload.second,
                payloadSha256 = SyncEngine.sha256Hex(
                    kindPayload.second.toByteArray(Charsets.UTF_8),
                ),
            )
        }

    @Test
    fun syncDeriveApplyP1RecordsAndNoCredentials() {
        val state = p1State()
        val payloads = SyncEngine.derivePayloads(state, null)
        // External config / API key never enters sync.
        for ((_, kindPayload) in payloads) {
            assertFalse(kindPayload.second.contains("sk-secret-key"))
            assertFalse(kindPayload.second.contains("api.example"))
        }
        assertTrue(payloads.containsKey("directChat:d1"))
        assertTrue(payloads.containsKey("directMessage:d1:dm1"))
        val groupJson = payloads["group:g1"]!!.second
        assertTrue(groupJson.contains("\"brief\""))
        assertTrue(groupJson.contains("\"briefAcks\""))
        assertTrue(groupJson.contains("\"memberModels\""))
        assertTrue(groupJson.contains("gpt-x"))
        val msgJson = payloads["message:g1:m2"]!!.second
        assertTrue(msgJson.contains("\"model\":\"gpt-x\""))
        assertTrue(msgJson.contains("\"name\":\"out.mp4\""))
        val attJson = payloads["message:g1:m1"]!!.second
        assertTrue(attJson.contains("\"kind\":\"video\""))
        assertFalse(attJson.contains("/data/secret")) // localPath never syncs

        val empty = PersistedAppState(syncState = SyncState(deviceId = "other"))
        val (applied, warnings) =
            SyncEngine.applyRecordsWithWarnings(empty, recordsOf(state, null), null)
        assertTrue(warnings.isEmpty())
        val g = applied.groupChats.single()
        assertEquals(2, g.brief?.version)
        assertEquals(1, g.briefAcks.size)
        assertEquals("gpt-x", g.memberModels.single().model)
        assertEquals("gpt-x", g.messages.first { it.id == "m2" }.model)
        assertEquals("video", g.messages.first { it.id == "m1" }
            .attachments!!.single().effectiveKind)
        val d = applied.directChats.single()
        assertEquals("gpt-x", d.model)
        assertEquals("单聊回复", d.messages.single().content)
        // Unconfigured on this device: member dangles, config not invented.
        assertTrue(applied.externalAgents.isEmpty())
    }

    @Test
    fun oldRecordsCanonicalNoOpAndDecode() {
        // Pre-P1 group (no brief/acks/models) derives without the new
        // keys, so old Mac records hash identically (canonical no-op).
        val old = PersistedAppState(
            groupChats = listOf(
                GroupChatRecord(
                    id = "g-old", name = "旧群",
                    members = listOf(MemberKey.muse("acc-1")), createdAtMs = 1000,
                ),
            ),
            syncState = SyncState(deviceId = "android-test"),
        )
        val groupJson = SyncEngine.derivePayloads(old, null)["group:g-old"]!!.second
        assertFalse(groupJson.contains("briefAcks"))
        assertFalse(groupJson.contains("memberModels"))
        assertFalse(groupJson.contains("\"brief\""))
        // Old payloads decode with defaults.
        val decodedGroup = MuseJson.decodeFromString(
            SyncGroupPayload.serializer(),
            """{"id":"g-old","name":"旧群","members":[],"createdAtMs":1000}""",
        )
        assertNull(decodedGroup.brief)
        assertTrue(decodedGroup.briefAcks.isEmpty())
        val decodedMsg = MuseJson.decodeFromString(
            SyncMessagePayload.serializer(),
            """{"groupId":"g-old","id":"m1","content":"hi"}""",
        )
        assertNull(decodedMsg.model)
        assertTrue(decodedMsg.attachments.isEmpty())
    }

    // ---------- item 2: artifact chunk sync round trip ----------

    @Test
    fun artifactChunkSyncRoundTripIncompleteAndCorrupt() {
        val dir = Files.createTempDirectory("p1-artifact").toFile()
        try {
            val body = ByteArray(600 * 1024) { (it % 251).toByte() }
            val bodyFile = File(dir, "out.mp4").apply { writeBytes(body) }
            val sha = SyncEngine.sha256Hex(body)
            val group = sampleGroup().copy(
                messages = listOf(
                    GroupChatMessage(
                        id = "m2", role = "assistant", senderName = "外部",
                        content = "done", createdAtMs = 3000, status = "done",
                        artifacts = listOf(
                            GroupArtifact(
                                id = "art1", kind = "video", name = "out.mp4",
                                mimeType = "video/mp4", sizeBytes = body.size.toLong(),
                                sha256 = sha, localPath = bodyFile.absolutePath,
                            ),
                        ),
                    ),
                ),
            )
            val sender = PersistedAppState(
                groupChats = listOf(group),
                settings = AppSettings(artifactSyncEnabled = true),
                syncState = SyncState(deviceId = "sender"),
            )
            val payloads = SyncEngine.derivePayloads(sender, dir)
            assertTrue(payloads.containsKey("artifact:$sha"))
            assertTrue(payloads.containsKey("artifactChunk:$sha:0"))
            assertTrue(payloads.containsKey("artifactChunk:$sha:1"))
            // Wire sizeBytes is the whole-body size.
            assertTrue(
                payloads["artifactChunk:$sha:1"]!!.second
                    .contains("\"sizeBytes\":${body.size}"),
            )

            val receiverDir = File(dir, "receiver").apply { mkdirs() }
            val empty = PersistedAppState(syncState = SyncState(deviceId = "receiver"))
            val (applied, warnings) = SyncEngine.applyRecordsWithWarnings(
                empty, recordsOf(sender, dir), receiverDir,
            )
            assertTrue("warnings: $warnings", warnings.isEmpty())
            val restored = File(receiverDir, "sync-artifacts/$sha")
            assertTrue(restored.isFile)
            assertEquals(sha, SyncEngine.sha256Hex(restored.readBytes()))

            // Incomplete chunk set: explicit warning, no partial body.
            val incompleteDir = File(dir, "incomplete").apply { mkdirs() }
            val incomplete = recordsOf(sender, dir)
                .filterNot { it.recordId == "artifactChunk:$sha:1" }
            val (_, incWarnings) =
                SyncEngine.applyRecordsWithWarnings(empty, incomplete, incompleteDir)
            assertTrue(incWarnings.isNotEmpty())
            assertFalse(File(incompleteDir, "sync-artifacts/$sha").isFile)

            // Switch off: no artifact records derived, and a known chunk
            // becomes a placeholder, never a tombstone.
            val off = sender.copy(settings = AppSettings(artifactSyncEnabled = false))
            val offPayloads = SyncEngine.derivePayloads(off, dir)
            assertFalse(offPayloads.keys.any { it.startsWith("artifact") })
            val known = SyncState(
                deviceId = "sender",
                known = mapOf(
                    "artifactChunk:$sha:0" to
                        org.museswitcher.android.data.SyncKnownEntry(
                            payloadSha256 = "knownhash", syncUpdatedAtMs = 100,
                            syncDeviceId = "sender", syncSeq = 1,
                        ),
                ),
            )
            val (stamped, _) = SyncEngine.stampLocal(offPayloads, known, nowMs = 9999)
            val placeholder = stamped.single { it.recordId == "artifactChunk:$sha:0" }
            assertFalse(placeholder.deleted)
            assertEquals("", placeholder.payloadJson)
        } finally {
            dir.deleteRecursively()
        }
    }

    // ---------- item 6/7: API transport ----------

    private class TinyHttpServer(
        val handler: (path: String, body: String) -> Triple<Int, String, String>,
    ) {
        val socket = ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"))
        @Volatile var running = true
        val requests = mutableListOf<Pair<String, String>>()

        init {
            thread(isDaemon = true) {
                while (running) {
                    val s = try { socket.accept() } catch (_: Exception) { break }
                    thread(isDaemon = true) { handle(s) }
                }
            }
        }

        val baseUrl: String get() = "http://127.0.0.1:${socket.localPort}/v1"

        fun close() {
            running = false
            runCatching { socket.close() }
        }

        private fun handle(sock: java.net.Socket) {
            sock.use {
                val input = BufferedInputStream(it.getInputStream())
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
                val path = header.lines().first().split(" ")[1]
                val len = header.lines()
                    .firstOrNull { l -> l.lowercase().startsWith("content-length:") }
                    ?.substringAfter(':')?.trim()?.toIntOrNull() ?: 0
                val body = if (len > 0) {
                    input.readNBytes(len).toString(Charsets.UTF_8)
                } else {
                    ""
                }
                synchronized(requests) { requests += path to body }
                val (code, contentType, payload) = handler(path, body)
                val bytes = payload.toByteArray(Charsets.UTF_8)
                val head = "HTTP/1.1 $code OK\r\nContent-Type: $contentType\r\n" +
                    "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
                it.getOutputStream().write(head.toByteArray(Charsets.UTF_8))
                it.getOutputStream().write(bytes)
                it.getOutputStream().flush()
            }
        }
    }

    @Test
    fun apiTransportStreamingModelsAndFallback() {
        val server = TinyHttpServer { path, body ->
            when {
                path.endsWith("/models") -> Triple(
                    200, "application/json",
                    """{"data":[{"id":"m-b"},{"id":"m-a"}]}""",
                )
                body.contains("stream_options") -> Triple(
                    400, "application/json",
                    """{"error":{"message":"stream_options unsupported"}}""",
                )
                else -> Triple(
                    200, "text/event-stream",
                    "data: {\"choices\":[{\"delta\":{\"content\":\"你\"}}]}\n\n" +
                        "data: {\"choices\":[{\"delta\":{\"content\":\"好\"}}]}\n\n" +
                        "data: [DONE]\n\n",
                )
            }
        }
        try {
            val agent = ExternalAgentRecord(
                id = "agent-1", kind = "openai_api", name = "外部",
                baseUrl = server.baseUrl, apiKey = "sk-test", model = "m-a",
            )
            val progress = mutableListOf<String>()
            val reply = runBlocking {
                ExternalTransport.executeApiTurn(
                    agent, "m-a", "sys", emptyList(), "hi", emptyList(),
                ) { progress += it }
            }
            assertEquals("你好", reply)
            assertEquals(listOf("你", "你好"), progress)
            // First attempt carried stream_options, retry dropped it.
            val chatBodies = server.requests
                .filter { it.first.endsWith("/chat/completions") }.map { it.second }
            assertEquals(2, chatBodies.size)
            assertTrue(chatBodies[0].contains("stream_options"))
            assertFalse(chatBodies[1].contains("stream_options"))
            val models = runBlocking { ExternalTransport.fetchModels(agent) }
            assertEquals(listOf("m-a", "m-b"), models)
        } finally {
            server.close()
        }
    }

    @Test
    fun apiTransportNonStreamingJson() {
        val server = TinyHttpServer { _, _ ->
            Triple(
                200, "application/json",
                """{"choices":[{"message":{"content":"整段回复"}}]}""",
            )
        }
        try {
            val agent = ExternalAgentRecord(
                id = "agent-1", kind = "openai_api", name = "外部",
                baseUrl = server.baseUrl, model = "m-a",
            )
            val reply = runBlocking {
                ExternalTransport.executeApiTurn(
                    agent, "m-a", "", emptyList(), "hi", emptyList(),
                ) {}
            }
            assertEquals("整段回复", reply)
        } finally {
            server.close()
        }
    }

    // ---------- item 6: direct dispatch explicit failures ----------

    private class FakeStateAccess(initial: PersistedAppState) : GroupStateAccess {
        var state: PersistedAppState = initial
        override fun snapshot(): PersistedAppState = state
        override fun update(
            persist: Boolean,
            transform: (PersistedAppState) -> PersistedAppState,
        ) {
            state = transform(state)
        }
    }

    private val noSidecar = object : SidecarRunner {
        override suspend fun run(
            account: AccountRecord,
            args: List<String>,
            prompt: String?,
            marker: String?,
            timeoutMs: Long,
            onProgress: ((String) -> Unit)?,
            onCheckpoint: ((ProtocolChannel.Checkpoint) -> Unit)?,
        ): ProtocolChannel.SidecarResult =
            throw AssertionError("sidecar must not run in this test")
    }

    @Test
    fun directDispatchExplicitFailures() {
        val dir = Files.createTempDirectory("p1-direct").toFile()
        try {
            // Unconfigured member: create + send both explicit.
            val dangling = DirectChatRecord(
                id = "dangling1", member = MemberKey("api", "ghost"),
                title = "x", createdAtMs = 1, updatedAtMs = 1,
            )
            val access1 = FakeStateAccess(
                PersistedAppState(directChats = listOf(dangling)),
            )
            val d1 = DirectDispatcher(access1, noSidecar, dir)
            assertTrue(
                d1.createDirectChat(MemberKey("api", "ghost"))!!
                    .contains("成员未在本机配置"),
            )
            val sendErr = runBlocking { d1.sendDirectMessage("dangling1", "hi") }
            assertTrue(sendErr!!.contains("成员未在本机配置"))

            // CLI member: Android unavailable, never faked.
            val cliAgent = ExternalAgentRecord(
                id = "cli-1", kind = "local_cli", name = "本地CLI",
                command = "claude", modelPresets = listOf("sonnet"),
            )
            val cliChat = DirectChatRecord(
                id = "clichat1", member = MemberKey("cli", "cli-1"),
                title = "x", createdAtMs = 1, updatedAtMs = 1,
            )
            val d2 = DirectDispatcher(
                FakeStateAccess(
                    PersistedAppState(
                        directChats = listOf(cliChat),
                        externalAgents = listOf(cliAgent),
                    ),
                ),
                noSidecar, dir,
            )
            val cliErr = runBlocking { d2.sendDirectMessage("clichat1", "hi") }
            assertTrue(cliErr!!.contains("Android 不支持本地 CLI"))

            // API member with a video attachment: explicit rejection.
            val videoFile = File(dir, "clip.mp4").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val apiAgent = ExternalAgentRecord(
                id = "agent-1", kind = "openai_api", name = "外部",
                baseUrl = "http://127.0.0.1:9/v1", model = "m-a",
            )
            val apiChat = DirectChatRecord(
                id = "apichat1", member = MemberKey("api", "agent-1"),
                title = "x", createdAtMs = 1, updatedAtMs = 1,
            )
            val d3 = DirectDispatcher(
                FakeStateAccess(
                    PersistedAppState(
                        directChats = listOf(apiChat),
                        externalAgents = listOf(apiAgent),
                        accounts = listOf(AccountRecord(id = "acc-1", alias = "成员B")),
                    ),
                ),
                noSidecar, dir,
            )
            val attErr = runBlocking {
                d3.sendDirectMessage(
                    "apichat1", "看视频",
                    listOf(
                        GroupChatAttachment(
                            id = "att1", kind = "video", mimeType = "video/mp4",
                            name = "clip.mp4", localPath = videoFile.absolutePath,
                            sizeBytes = 3,
                        ),
                    ),
                )
            }
            assertTrue(attErr!!.contains("仅支持图片附件"))

            // Muse direct protocol title is namespaced per chat.
            val museChat = DirectChatRecord(
                id = "abcdef123456", member = MemberKey.muse("acc-1"),
                title = "x", createdAtMs = 1, updatedAtMs = 1,
            )
            assertEquals("Switcher单聊·成员B·abcdef", d3.directProtocolTitle(museChat))
        } finally {
            dir.deleteRecursively()
        }
    }
}
