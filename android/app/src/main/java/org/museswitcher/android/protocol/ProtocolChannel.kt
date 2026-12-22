package org.museswitcher.android.protocol

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.museswitcher.android.data.AccountRecord
import org.museswitcher.android.data.CookieSpec
import org.museswitcher.android.data.MuseJson
import java.io.File
import java.util.Base64
import java.util.TimeZone
import java.util.concurrent.TimeUnit

/**
 * Android protocol channel (milestone A): drives the Rust protocol sidecar
 * (protocol-sidecar/, extracted from ldjx7/multi-agent-account-manager
 * v0.9.10, Apache-2.0; see assets/licenses/NOTICE) as a child process.
 *
 * Route choice: the sidecar ships as `libswitcher_protocol.so` in
 * jniLibs/arm64-v8a and is extracted to nativeLibraryDir
 * (packaging.jniLibs.useLegacyPackaging=true). Since targetSdk 29 the
 * W^X policy forbids exec() of files in the app home directory, but
 * nativeLibraryDir stays exec-allowed, so ProcessBuilder can run it
 * there. This keeps the exact Mac contract (stdin JSON envelope,
 * stdout one JSON line, stderr CHECKPOINT/PROGRESS) and gives process
 * isolation: timeout/kill/crash never take the app down, unlike an
 * in-process JNI .so.
 *
 * Cookie discipline (same as Mac ProtocolChannel.swift): cookies are
 * read in-memory from the account's WebView Profile CookieManager via
 * [cookieProvider] and piped to the sidecar over stdin only — never
 * argv/env/disk/log. Only counts/domains are ever reported.
 */
class ProtocolChannel(
    private val context: Context,
    private val cookieProvider: (AccountRecord) -> List<CookieSpec>,
) {
    data class Checkpoint(val submitted: Boolean, val nodeId: String?, val sessionId: String?)

    data class SidecarResult(
        /** ok | needs_approval | needs_auth | fallback | spawn_error | killed | timeout | error */
        val kind: String,
        val exitCode: Int,
        val json: JsonObject?,
        val checkpoints: List<Checkpoint>,
        /** Non-marker stderr lines (sidecar guarantees no cookie material). */
        val stderrOther: List<String>,
        val elapsedMs: Long,
        val killedAfterCheckpoint: Boolean = false,
    ) {
        val submittedUnconfirmed: Boolean get() = checkpoints.lastOrNull()?.submitted == true
        val lastNodeId: String? get() = checkpoints.lastOrNull { it.submitted }?.nodeId
        val lastSessionId: String? get() = checkpoints.lastOrNull { it.submitted }?.sessionId
        val errorText: String?
            get() = json?.get("error")?.jsonPrimitive?.contentOrNull
                ?: stderrOther.lastOrNull { it.isNotBlank() }
    }

    data class CookieSummary(
        val total: Int,
        val museAiApplicable: Int,
        val domains: List<String>,
    )

    fun sidecarFile(): File =
        File(context.applicationInfo.nativeLibraryDir, SIDECAR_LIB_NAME)

    /** Counts/domains only — never cookie names or values. */
    fun cookieSummary(account: AccountRecord): CookieSummary {
        val cookies = cookieProvider(account)
        return CookieSummary(
            total = cookies.size,
            museAiApplicable = cookies.count { appliesToMuseAi(it) },
            domains = cookies.map { it.domain.trim().lowercase() }.distinct().sorted(),
        )
    }

    /**
     * Run one sidecar subcommand for [account]. [args] carries only
     * ids/titles/paths (plus --proxy when the account configures one,
     * same as Mac); cookies/prompt/marker travel over stdin.
     *
     * With [killAfterCheckpoint] the child is destroyed as soon as a
     * submitted=true checkpoint arrives (interrupt-reconciliation test).
     */
    suspend fun run(
        account: AccountRecord,
        args: List<String>,
        prompt: String? = null,
        marker: String? = null,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        killAfterCheckpoint: Boolean = false,
        onProgress: ((String) -> Unit)? = null,
        onCheckpoint: ((Checkpoint) -> Unit)? = null,
    ): SidecarResult = withContext(Dispatchers.IO) {
        val started = System.currentTimeMillis()
        val exe = sidecarFile()
        if (!exe.isFile || !exe.canExecute()) {
            return@withContext SidecarResult(
                kind = "spawn_error",
                exitCode = -1,
                json = buildJsonObject { put("error", "协议 sidecar 不可用: ${exe.absolutePath}") },
                checkpoints = emptyList(),
                stderrOther = emptyList(),
                elapsedMs = System.currentTimeMillis() - started,
            )
        }

        val fullArgs = mutableListOf(exe.absolutePath).apply {
            addAll(args)
            val proxy = account.proxyUrl?.trim().orEmpty()
            if (proxy.isNotEmpty() && "--proxy" !in args) {
                add("--proxy")
                add(proxy)
            }
        }

        val envelopeBytes = buildEnvelope(cookieProvider(account), prompt, marker)
        try {
            val proc = ProcessBuilder(fullArgs).apply {
                environment().clear()
                environment()["PATH"] = "/system/bin"
                environment()["TMPDIR"] = context.cacheDir.absolutePath
                environment()["TZ"] = TimeZone.getDefault().id
                redirectErrorStream(false)
            }.start()

            coroutineScope {
                val checkpoints = mutableListOf<Checkpoint>()
                val stderrOther = mutableListOf<String>()
                var killed = false

                val stderrJob = async(Dispatchers.IO) {
                    proc.errorStream.bufferedReader().forEachLine { line ->
                        when {
                            line.startsWith("CHECKPOINT ") -> {
                                val obj = runCatching {
                                    MuseJson.parseToJsonElement(line.removePrefix("CHECKPOINT ")).jsonObject
                                }.getOrNull()
                                if (obj != null) {
                                    val cp = Checkpoint(
                                        submitted = obj["submitted"]?.jsonPrimitive?.contentOrNull == "true",
                                        nodeId = obj["node_id"]?.jsonPrimitive?.contentOrNull,
                                        sessionId = obj["session_id"]?.jsonPrimitive?.contentOrNull,
                                    )
                                    synchronized(checkpoints) { checkpoints.add(cp) }
                                    // Milestone B: live checkpoint hook so the
                                    // dispatcher can persist submitted-unconfirmed
                                    // state before the turn resolves (crash safety).
                                    runCatching { onCheckpoint?.invoke(cp) }
                                    if (killAfterCheckpoint && cp.submitted && proc.isAlive) {
                                        killed = true
                                        proc.destroyForcibly()
                                    }
                                }
                            }
                            line.startsWith("PROGRESS ") -> {
                                if (onProgress != null) {
                                    runCatching {
                                        String(
                                            Base64.getDecoder().decode(line.removePrefix("PROGRESS ").trim()),
                                            Charsets.UTF_8,
                                        )
                                    }.getOrNull()?.let(onProgress)
                                }
                            }
                            else -> synchronized(stderrOther) {
                                if (stderrOther.size < 50) stderrOther.add(line.take(500))
                            }
                        }
                    }
                }
                val stdoutJob = async(Dispatchers.IO) {
                    proc.inputStream.bufferedReader().readText()
                }
                val stdinJob = async(Dispatchers.IO) {
                    runCatching {
                        proc.outputStream.use { it.write(envelopeBytes) }
                    }
                }

                val finished = proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
                if (!finished) {
                    proc.destroyForcibly()
                    proc.waitFor(5, TimeUnit.SECONDS)
                }
                val exitCode = if (proc.isAlive) -1 else proc.exitValue()
                val stdout = runCatching { stdoutJob.await() }.getOrDefault("")
                runCatching { stderrJob.await() }
                runCatching { stdinJob.await() }

                val json = stdout.lineSequence()
                    .map { it.trim() }
                    .lastOrNull { it.startsWith("{") }
                    ?.let { runCatching { MuseJson.parseToJsonElement(it).jsonObject }.getOrNull() }
                val kind = when {
                    killed -> "killed"
                    !finished -> "timeout"
                    else -> json?.get("kind")?.jsonPrimitive?.contentOrNull
                        ?: when (exitCode) {
                            0 -> "ok"
                            10 -> "needs_approval"
                            11 -> "needs_auth"
                            12 -> "fallback"
                            else -> "error"
                        }
                }
                Log.i(
                    TAG,
                    "sidecar cmd=${args.firstOrNull()} kind=$kind exit=$exitCode " +
                        "elapsedMs=${System.currentTimeMillis() - started}",
                )
                SidecarResult(
                    kind = kind,
                    exitCode = exitCode,
                    json = json,
                    checkpoints = synchronized(checkpoints) { checkpoints.toList() },
                    stderrOther = synchronized(stderrOther) { stderrOther.toList() },
                    elapsedMs = System.currentTimeMillis() - started,
                    killedAfterCheckpoint = killed,
                )
            }
        } catch (e: Exception) {
            SidecarResult(
                kind = "spawn_error",
                exitCode = -1,
                json = buildJsonObject { put("error", "sidecar 启动失败: ${e.javaClass.simpleName}: ${e.message}") },
                checkpoints = emptyList(),
                stderrOther = emptyList(),
                elapsedMs = System.currentTimeMillis() - started,
            )
        } finally {
            envelopeBytes.fill(0)
        }
    }

    private fun buildEnvelope(
        cookies: List<CookieSpec>,
        prompt: String?,
        marker: String?,
    ): ByteArray {
        val envelope = buildJsonObject {
            putJsonArray("cookies") {
                for (c in cookies) {
                    add(
                        buildJsonObject {
                            put("name", c.name)
                            put("value", c.value)
                            put("domain", c.domain)
                            put("path", c.path.ifBlank { "/" })
                        },
                    )
                }
            }
            if (prompt != null) put("prompt", prompt)
            if (marker != null) put("marker", marker)
        }
        return MuseJson.encodeToString(JsonObject.serializer(), envelope)
            .toByteArray(Charsets.UTF_8)
    }

    companion object {
        private const val TAG = "ProtocolChannel"
        const val SIDECAR_LIB_NAME = "libswitcher_protocol.so"
        const val DEFAULT_TIMEOUT_MS = 600_000L

        /** Mirror of sidecar cookie_header_for_muse_ai domain/path match. */
        fun appliesToMuseAi(cookie: CookieSpec): Boolean {
            val host = "muse.ai"
            val domain = cookie.domain.trim().lowercase()
            val domainMatches = if (domain.startsWith(".")) {
                val d = domain.removePrefix(".")
                host == d || host.endsWith(".$d")
            } else {
                host == domain
            }
            if (!domainMatches) return false
            val path = cookie.path.ifBlank { "/" }
            return path == "/" || "/".startsWith(path)
        }
    }
}
