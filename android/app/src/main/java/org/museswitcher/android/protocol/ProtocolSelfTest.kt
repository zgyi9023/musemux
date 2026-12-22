package org.museswitcher.android.protocol

import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.museswitcher.android.data.AccountRecord

/**
* Milestone-A acceptance sequence for one account, title
* 「Switcher群聊·测试」:
* 1. cookie probe (counts/domains only)
* 2. ensure-session twice inside the sidecar -> same session_id
* 3. five consecutive send/reply rounds
* 4. history-check: last marker appears exactly once (no duplicate)
* 5. interrupt: kill a send right after its submitted checkpoint,
* then reconcile via history-check by node_id/marker (exactly once,
* never resend)
*
* Stops immediately on needs_auth / HTTP 403 / account anomaly signals.
* The report never contains cookie names or values.
*/
object ProtocolSelfTest {
const val TEST_TITLE = "Switcher群聊·测试"

data class Report(
val passed: Boolean,
val summary: String,
val json: JsonObject,
)

suspend fun run(
channel: ProtocolChannel,
account: AccountRecord,
onStage: (String) -> Unit = {},
): Report {
val lines = mutableListOf<String>()
val steps = mutableListOf<JsonObject>()
var passed = true
fun log(line: String) {
lines.add(line)
onStage(line)
}
fun step(name: String, result: ProtocolChannel.SidecarResult, extra: Map<String, String> = emptyMap()) {
steps.add(
buildJsonObject {
put("step", name)
put("kind", result.kind)
put("exit_code", result.exitCode)
put("elapsed_ms", result.elapsedMs)
put("checkpoints", result.checkpoints.size)
result.json?.get("session_id")?.jsonPrimitive?.contentOrNull?.let { put("session_id", it)}
result.json?.get("reply_text")?.jsonPrimitive?.contentOrNull?.let {
put("reply_len", it.length)
put("reply_preview", it.take(80))
}
result.errorText?.let { put("error", it.take(300))}
for ((k, v) in extra) put(k, v)
},
)
}
fun finish(): Report = Report(
passed = passed,
summary = lines.joinToString("\n"),
json = buildJsonObject {
put("passed", passed)
put("account_alias", account.alias)
put("title", TEST_TITLE)
putJsonArray("steps") { steps.forEach { add(it)}}
put("summary", lines.joinToString("\n"))
},
)
fun fatal(result: ProtocolChannel.SidecarResult): Boolean {
val err = result.errorText.orEmpty()
return result.kind == "needs_auth" || err.contains("403") ||
err.contains("NeedsAuth") || err.contains("CVM") || err.contains("captcha", true)
}

// 1. Cookie probe
val summary = channel.cookieSummary(account)
log("Cookie 探针：共 ${summary.total} 条，适用于 muse.ai ${summary.museAiApplicable} 条，域名 ${summary.domains}")
steps.add(
buildJsonObject {
put("step", "cookie_probe")
put("total", summary.total)
put("muse_ai_applicable", summary.museAiApplicable)
putJsonArray("domains") { summary.domains.forEach { add(kotlinx.serialization.json.JsonPrimitive(it))}}
},
)
if (summary.museAiApplicable == 0) {
passed = false
log("✗ 该账号容器里没有 muse.ai 登录 Cookie：请先在账号页登录后再自测。")
return finish()
}

// 2. ensure-session (sidecar calls it twice internally)
onStage("ensure-session …")
val ensure = channel.run(
account,
listOf("ensure-session", "--account-uuid", account.id, "--title", TEST_TITLE),
timeoutMs = 120_000,
)
step("ensure_session", ensure)
val sessionId = ensure.json?.get("session_id")?.jsonPrimitive?.contentOrNull
val same = ensure.json?.get("same")?.jsonPrimitive?.contentOrNull == "true"
log("ensure-session：kind=${ensure.kind} session_id=$sessionId 两次一致=$same（${ensure.elapsedMs}ms）")
if (ensure.kind!= "ok" || sessionId.isNullOrBlank() ||!same) {
passed = false
log("✗ ensure-session 未通过：${ensure.errorText}")
return finish()
}
if (fatal(ensure)) {
passed = false
log("✗ 出现登录/风控信号，已停止。")
return finish()
}

// 3. Five consecutive sends
val runTag = "SWTEST-${System.currentTimeMillis() / 1000}"
var lastMarker = ""
for (i in 1..5) {
lastMarker = "$runTag-$i"
onStage("send $i/5 …")
val res = channel.run(
account,
listOf("send", "--account-uuid", account.id, "--title", TEST_TITLE),
prompt = "请只回复：收到 $i/5",
timeoutMs = 300_000,
)
step("send_$i", res, mapOf("marker" to lastMarker))
val reply = res.json?.get("reply_text")?.jsonPrimitive?.contentOrNull.orEmpty()
val resSession = res.lastSessionId
log(
"send $i/5：kind=${res.kind} session 一致=${resSession == null || resSession == sessionId} " +
"回复「${reply.take(40)}」（${res.elapsedMs}ms）",
)
if (fatal(res)) {
passed = false
log("✗ 出现登录/风控信号（${res.kind}），已停止，不再发送。")
return finish()
}
if (res.kind!= "ok" || reply.isBlank()) {
passed = false
log("✗ send $i 未拿到回复：${res.errorText}")
return finish()
}
}

// 4. history-check last marker exactly once
onStage("history-check（防重复）…")
val hist = channel.run(
account,
listOf("history-check", "--account-uuid", account.id, "--title", TEST_TITLE),
marker = lastMarker,
timeoutMs = 120_000,
)
step("history_check_marker", hist, mapOf("marker" to lastMarker))
val markerCount = hist.json?.get("marker_user_count")?.jsonPrimitive?.intOrNull
log("history-check：marker_user_count=$markerCount（期望 1）")
if (hist.kind!= "ok" || markerCount!= 1) {
passed = false
log("✗ history-check 未通过：${hist.errorText}")
return finish()
}

// 5. Interrupt reconciliation: kill after submitted checkpoint
val killMarker = "$runTag-kill"
onStage("中断对账：发送后立即杀进程 …")
val killed = channel.run(
account,
listOf("send", "--account-uuid", account.id, "--title", TEST_TITLE),
prompt = "请从 1 数到 200，每行一个数字，不要省略。",
timeoutMs = 300_000,
killAfterCheckpoint = true,
)
step("interrupt_send", killed, mapOf("marker" to killMarker))
log(
"中断发送：kind=${killed.kind} killed=${killed.killedAfterCheckpoint} " +
"node_id=${killed.lastNodeId} checkpoints=${killed.checkpoints.size}",
)
if (killed.kind == "ok") {
log("（回复在杀进程前已完成，本次中断未真正发生；仍做对账检查。）")
} else if (!killed.killedAfterCheckpoint &&!killed.submittedUnconfirmed) {
passed = false
log("✗ 中断发送在提交前失败：${killed.errorText}")
return finish()
}

var reconciled = false
var lastHist: ProtocolChannel.SidecarResult? = null
for (attempt in 1..6) {
delay(if (attempt == 1) 3_000 else 10_000)
val args = mutableListOf("history-check", "--account-uuid", account.id, "--title", TEST_TITLE)
val nodeId = killed.lastNodeId
if (!nodeId.isNullOrBlank()) {
args.add("--node-id")
args.add(nodeId)
}
val h = channel.run(account, args, marker = killMarker, timeoutMs = 120_000)
lastHist = h
val nodeCount = h.json?.get("node_user_count")?.jsonPrimitive?.intOrNull
val mCount = h.json?.get("marker_user_count")?.jsonPrimitive?.intOrNull
log("对账 #$attempt：node_user_count=$nodeCount marker_user_count=$mCount reply_status=${h.json?.get("reply_status")?.jsonPrimitive?.contentOrNull}")
if (h.kind == "ok" && (nodeCount == 1 || mCount == 1)) {
reconciled = true
break
}
if (fatal(h)) break
}
lastHist?.let { step("interrupt_history_check", it, mapOf("marker" to killMarker))}
if (!reconciled) {
passed = false
log("✗ 中断对账未确认消息恰好出现一次（未重发）。")
return finish()
}

log("✓ 里程碑 A 自测通过：同一 session、5 次收发、中断对账无重复。")
return finish()
}
}
