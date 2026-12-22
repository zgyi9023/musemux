package org.museswitcher.android.protocol

import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.museswitcher.android.data.AccountRecord
import org.museswitcher.android.data.AccountStore
import org.museswitcher.android.data.MuseJson
import org.museswitcher.android.webview.ProfileWebViewPool
import java.io.File
import java.util.UUID

/**
 * Non-exported verification entry (milestone A). Reachable only from
 * inside the app or via `adb shell run-as <pkg> am start ...` on a
 * debuggable build — other apps cannot trigger sends with the user's
 * cookies.
 *
 * Extras:
 *  - mode=probe    sidecar exec + W^X evidence, no account needed
 *  - mode=selftest full ProtocolSelfTest for the account named by
 *                  the `alias` extra (must already exist and be
 *                  logged in via the normal account UI)
 *
 * Result JSON (counts/session/kind/reply previews only, never cookie
 * names/values) is written to filesDir/protocol-test-result.json.
 */
class ProtocolTestActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val mode = intent?.getStringExtra("mode") ?: "probe"
        val alias = intent?.getStringExtra("alias")
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { execute(mode, alias) }
                    .getOrElse { e ->
                        buildJsonObject {
                            put("passed", false)
                            put("error", "${e.javaClass.simpleName}: ${e.message}")
                        }
                    }
            }
            val text = MuseJson.encodeToString(
                kotlinx.serialization.json.JsonObject.serializer(),
                result,
            )
            runCatching { File(filesDir, RESULT_FILE).writeText(text) }
            Log.i(TAG, "mode=$mode done passed=${result["passed"]}")
            finish()
        }
    }

    private suspend fun execute(mode: String, alias: String?): kotlinx.serialization.json.JsonObject {
        val pool = ProfileWebViewPool(
            context = this,
            onFileChooserRequest = { callback, _ -> callback.onReceiveValue(null) },
            onStatusUpdate = { _, _, _ -> },
            onQuotaUpdate = { _, _ -> },
            onAutoApproved = { _, _ -> },
            onPageProgress = { _, _ -> },
            onToast = {},
        )
        val channel = ProtocolChannel(applicationContext) { account ->
            pool.exportCookiesFromProfile(account)
        }
        return when (mode) {
            "probe" -> probe(channel, pool)
            "selftest" -> {
                val store = AccountStore(applicationContext)
                val account = store.load().accounts.firstOrNull { it.alias == alias }
                    ?: return buildJsonObject {
                        put("passed", false)
                        put("error", "未找到别名为「$alias」的账号：请先在 App 里添加该账号并登录，再运行自测。")
                    }
                ProtocolSelfTest.run(channel, account) { stage ->
                    Log.i(TAG, stage)
                }.json
            }
            else -> buildJsonObject {
                put("passed", false)
                put("error", "unknown mode: $mode")
            }
        }
    }

    /**
     * Route evidence without any login:
     *  - sidecar in nativeLibraryDir execs (usage exit 2 with no args;
     *    ensure-session with an empty profile exits 3, no cookies)
     *  - the same binary copied into filesDir cannot exec (W^X)
     *  - cookie probe on a synthetic empty profile: 0 cookies
     */
    private suspend fun probe(
        channel: ProtocolChannel,
        pool: ProfileWebViewPool,
    ): kotlinx.serialization.json.JsonObject {
        val exe = channel.sidecarFile()
        val synthetic = AccountRecord(id = UUID.randomUUID().toString(), alias = "protocol-probe")
        val summary = channel.cookieSummary(synthetic)

        val noArgs = runRaw(listOf(exe.absolutePath))
        val ensureEmpty = channel.run(
            synthetic,
            listOf("ensure-session", "--account-uuid", synthetic.id, "--title", ProtocolSelfTest.TEST_TITLE),
            timeoutMs = 30_000,
        )

        val copy = File(filesDir, "wx-probe-sidecar")
        val wxResult = try {
            exe.copyTo(copy, overwrite = true)
            copy.setExecutable(true)
            runRaw(listOf(copy.absolutePath))
        } catch (e: Exception) {
            "copy/exec exception: ${e.javaClass.simpleName}: ${e.message}"
        } finally {
            copy.delete()
        }

        val passed = exe.isFile && exe.canExecute() &&
            noArgs.contains("exit=2") &&
            ensureEmpty.exitCode == 3 &&
            !wxResult.contains("exit=2")
        return buildJsonObject {
            put("passed", passed)
            put("mode", "probe")
            put("sidecar_path", exe.absolutePath)
            put("sidecar_exists", exe.isFile)
            put("sidecar_can_execute", exe.canExecute())
            put("sidecar_size", if (exe.isFile) exe.length() else 0)
            put("native_lib_dir_exec", noArgs)
            put("files_dir_exec_wx", wxResult)
            put("ensure_empty_profile_kind", ensureEmpty.kind)
            put("ensure_empty_profile_exit", ensureEmpty.exitCode)
            put("ensure_empty_profile_error", ensureEmpty.errorText ?: "")
            put("cookie_total", summary.total)
            put("cookie_muse_ai_applicable", summary.museAiApplicable)
            put("multi_profile_supported", pool.isMultiProfileSupported)
            put("webview_version", pool.systemWebViewVersion)
        }
    }

    private fun runRaw(command: List<String>): String {
        return try {
            val proc = ProcessBuilder(command).redirectErrorStream(true).start()
            proc.outputStream.close()
            val out = proc.inputStream.bufferedReader().readText()
            val finished = proc.waitFor(15, java.util.concurrent.TimeUnit.SECONDS)
            if (!finished) proc.destroyForcibly()
            "exit=${if (finished) proc.exitValue() else "timeout"} out=${out.take(200).replace("\n", " ")}"
        } catch (e: Exception) {
            "exception: ${e.javaClass.simpleName}: ${e.message}"
        }
    }

    companion object {
        private const val TAG = "ProtocolTest"
        const val RESULT_FILE = "protocol-test-result.json"
    }
}
