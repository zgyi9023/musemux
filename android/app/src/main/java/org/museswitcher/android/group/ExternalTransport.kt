package org.museswitcher.android.group

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.museswitcher.android.data.ExternalAgentRecord
import org.museswitcher.android.data.GroupChatAttachment
import org.museswitcher.android.data.MuseJson
import org.museswitcher.android.data.WebDavSync
import org.museswitcher.android.data.chatCompletionsEndpoint
import org.museswitcher.android.data.modelsEndpoint
import org.museswitcher.android.data.parseModelsResponse
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * P1 external API transport (OpenAI-compatible chat completions,
 * streaming). Mirror of macos/Sources/ExternalTransport.swift
 * executeOpenAiApiTurn semantics:
 *  - endpoint = baseUrl (+ /chat/completions unless already present)
 *  - stream:true with stream_options.include_usage, one fallback
 *    without stream_options when the server rejects it
 *  - non-streaming JSON responses are also accepted
 *  - image attachments ride as image_url data URLs; video/file are
 *    rejected by callers before this point (explicit error, no drop)
 * The API key is used only in the Authorization header of this
 * request: never logged, never synced, never put in error text.
 * Cleartext guard: public HTTP is refused (private/loopback allowed
 * for LAN gateways like a NAS Magpie), same rule as WebDAV.
 */
object ExternalTransport {

    private val client: OkHttpClient = OkHttpClient.Builder()
        .addInterceptor(WebDavSync.cleartextGuardInterceptor)
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(300, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    data class HistoryTurn(val role: String, val content: String)

    private fun buildMessages(
        systemPrompt: String,
        history: List<HistoryTurn>,
        userPrompt: String,
        attachments: List<GroupChatAttachment>,
    ): JsonArray = buildJsonArray {
        if (systemPrompt.isNotBlank()) {
            add(buildJsonObject {
                put("role", "system")
                put("content", systemPrompt)
            })
        }
        for (turn in history) {
            if (turn.content.isBlank()) continue
            add(buildJsonObject {
                put("role", if (turn.role == "user") "user" else "assistant")
                put("content", turn.content)
            })
        }
        val images = attachments.filter {
            it.effectiveKind == "image" && it.dataUrl.startsWith("data:image/")
        }
        add(buildJsonObject {
            put("role", "user")
            if (images.isEmpty()) {
                put("content", userPrompt)
            } else {
                put("content", buildJsonArray {
                    add(buildJsonObject {
                        put("type", "text")
                        put("text", userPrompt)
                    })
                    for (img in images) {
                        add(buildJsonObject {
                            put("type", "image_url")
                            put("image_url", buildJsonObject { put("url", img.dataUrl) })
                        })
                    }
                })
            }
        })
    }

    private fun requestBody(
        model: String,
        messages: JsonArray,
        includeUsage: Boolean,
    ): String = buildJsonObject {
        put("model", model)
        put("stream", true)
        if (includeUsage) {
            put("stream_options", buildJsonObject { put("include_usage", true) })
        }
        put("messages", messages)
    }.toString()

    /**
     * One streaming API turn. [onProgress] receives cumulative text.
     * Throws IOException with an explicit, key-free message on failure.
     * Cancellation: coroutine cancellation aborts the HTTP call.
     */
    suspend fun executeApiTurn(
        agent: ExternalAgentRecord,
        model: String,
        systemPrompt: String,
        history: List<HistoryTurn>,
        userPrompt: String,
        attachments: List<GroupChatAttachment>,
        onProgress: (String) -> Unit,
    ): String = withContext(Dispatchers.IO) {
        require(agent.baseUrl.isNotBlank()) { "API 成员未配置 Base URL" }
        require(model.isNotBlank()) { "API 成员未配置模型（请在模型选择器中选择或手输）" }
        val endpoint = chatCompletionsEndpoint(agent.baseUrl)
        val messages = buildMessages(systemPrompt, history, userPrompt, attachments)
        var includeUsage = true
        var attempt = 0
        while (true) {
            attempt++
            try {
                return@withContext executeOnce(
                    agent, endpoint, requestBody(model, messages, includeUsage), onProgress,
                )
            } catch (e: ApiHttpException) {
                // Some gateways reject stream_options; retry once without.
                if (includeUsage && attempt == 1 &&
                    e.body.lowercase().contains("stream_options")
                ) {
                    includeUsage = false
                    continue
                }
                throw IOException(e.message)
            }
        }
        @Suppress("UNREACHABLE_CODE")
        throw IOException("API 请求失败")
    }

    private class ApiHttpException(val code: Int, val body: String) :
        Exception("API 请求失败（HTTP $code）：${body.take(300)}")

    private suspend fun executeOnce(
        agent: ExternalAgentRecord,
        endpoint: String,
        bodyJson: String,
        onProgress: (String) -> Unit,
    ): String {
        val builder = Request.Builder()
            .url(endpoint)
            .post(bodyJson.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .header("Accept", "text/event-stream, application/json")
        if (agent.apiKey.isNotBlank()) {
            builder.header("Authorization", "Bearer ${agent.apiKey.trim()}")
        }
        val call = client.newCall(builder.build())
        // Abort the socket when the coroutine is cancelled (stop button).
        val job = currentCoroutineContext()[kotlinx.coroutines.Job]
        val handle = job?.invokeOnCompletion { cause ->
            if (cause != null) runCatching { call.cancel() }
        }
        try {
            call.execute().use { resp ->
                val contentType = resp.header("Content-Type")?.lowercase().orEmpty()
                if (!resp.isSuccessful) {
                    val errBody = resp.body?.string().orEmpty()
                    throw ApiHttpException(resp.code, errBody)
                }
                val source = resp.body?.source()
                    ?: throw IOException("API 返回空响应")
                if (!contentType.contains("event-stream") &&
                    contentType.contains("json")
                ) {
                    val text = source.readUtf8()
                    return parseNonStreamingReply(text)
                        ?: throw IOException("API 返回无法解析：${text.take(300)}")
                }
                val sb = StringBuilder()
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val line = source.readUtf8Line() ?: break
                    val trimmed = line.trim()
                    if (!trimmed.startsWith("data:")) continue
                    val data = trimmed.removePrefix("data:").trim()
                    if (data == "[DONE]") break
                    val delta = parseStreamDelta(data) ?: continue
                    if (delta.isNotEmpty()) {
                        sb.append(delta)
                        onProgress(sb.toString())
                    }
                }
                if (sb.isEmpty()) throw IOException("API 流式响应无内容")
                return sb.toString()
            }
        } catch (e: ApiHttpException) {
            throw e
        } catch (e: IOException) {
            if (call.isCanceled()) throw kotlinx.coroutines.CancellationException("已停止生成")
            throw IOException("API 请求失败：${e.message ?: e.javaClass.simpleName}")
        } finally {
            handle?.dispose()
        }
    }

    /** choices[0].delta.content (string or text parts) from one SSE chunk. */
    internal fun parseStreamDelta(data: String): String? {
        val root = runCatching { MuseJson.parseToJsonElement(data) }.getOrNull()
            as? JsonObject ?: return null
        val choices = root["choices"] as? JsonArray ?: return null
        val first = choices.firstOrNull() as? JsonObject ?: return null
        val delta = first["delta"] as? JsonObject
            ?: first["message"] as? JsonObject ?: return null
        return contentText(delta["content"])
    }

    internal fun parseNonStreamingReply(text: String): String? {
        val root = runCatching { MuseJson.parseToJsonElement(text) }.getOrNull()
            as? JsonObject ?: return null
        val choices = root["choices"] as? JsonArray ?: return null
        val first = choices.firstOrNull() as? JsonObject ?: return null
        val message = first["message"] as? JsonObject ?: return null
        return contentText(message["content"])?.takeIf { it.isNotEmpty() }
    }

    private fun contentText(el: kotlinx.serialization.json.JsonElement?): String? =
        when (el) {
            is JsonPrimitive -> el.contentOrNull
            is JsonArray -> el.mapNotNull { part ->
                ((part as? JsonObject)?.get("text") as? JsonPrimitive)?.contentOrNull
            }.joinToString("").takeIf { it.isNotEmpty() }
            else -> null
        }

    /**
     * GET /models for the selector. Throws with an explicit message on
     * failure; the UI falls back to manual input.
     */
    suspend fun fetchModels(agent: ExternalAgentRecord): List<String> =
        withContext(Dispatchers.IO) {
            require(agent.baseUrl.isNotBlank()) { "API 成员未配置 Base URL" }
            val builder = Request.Builder()
                .url(modelsEndpoint(agent.baseUrl))
                .get()
                .header("Accept", "application/json")
            if (agent.apiKey.isNotBlank()) {
                builder.header("Authorization", "Bearer ${agent.apiKey.trim()}")
            }
            client.newCall(builder.build()).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    throw IOException("拉取模型列表失败（HTTP ${resp.code}）：${text.take(200)}")
                }
                val models = parseModelsResponse(text)
                if (models.isEmpty()) {
                    throw IOException("模型列表为空或格式不支持，可手输模型名")
                }
                models
            }
        }
}
