package org.museswitcher.android.group

import org.museswitcher.android.data.AccountRecord
import org.museswitcher.android.data.AccountRouting
import org.museswitcher.android.data.GroupApprovalOption
import org.museswitcher.android.data.GroupChatAttachment
import org.museswitcher.android.data.GroupChatRecord
import org.museswitcher.android.data.MemberKey
import org.museswitcher.android.data.ExternalAgentRecord
import org.museswitcher.android.data.ProtocolCircuitState
import org.museswitcher.android.data.shouldAvoidQuota

/**
* Pure group-dispatch logic, ported 1:1 from the Mac implementation
* (src/shared/group-engine.ts + src/shared/protocol-channel.ts, mirrored
* by macos/Sources/GroupEngine.swift + ProtocolChannel.swift).
* No Android dependencies: JVM-unit-testable.
*/

data class EligibleMember(val key: MemberKey, val alias: String)

// ---------------------------------------------------------------- mentions

data class MentionParse(
val mentionAll: Boolean,
val mentionedKeys: List<MemberKey>,
val mentionedChannels: List<String>,
)

private fun startsWithIgnoreCase(haystack: String, needle: String): Int? {
if (needle.isEmpty() || haystack.length < needle.length) return null
return if (haystack.substring(0, needle.length).equals(needle, ignoreCase = true)) {
needle.length
} else {
null
}
}

private fun isAsciiAlnum(ch: Char?): Boolean =
ch!= null && ((ch in 'a'..'z') || (ch in 'A'..'Z') || (ch in '0'..'9'))

/** Parses @all / @全体 / @member mentions from message text (Mac parity). */
fun parseAtMentions(content: String, eligibleMembers: List<EligibleMember>): MentionParse {
val sorted = eligibleMembers.sortedByDescending { it.alias.length}
val mentionedKeys = mutableListOf<MemberKey>()
val mentionedChannels = mutableListOf<String>()
var mentionAll = false
val channelAliases = listOf("muse" to "muse", "api" to "api", "cli" to "cli")

var idx = 0
while (idx < content.length) {
val ch = content[idx]
if (ch!= '@' && ch!= '＠') {
idx += 1
continue
}
val prev = if (idx > 0) content[idx - 1] else null
if (isAsciiAlnum(prev)) {
idx += 1
continue
}
val after = content.substring(idx + 1)
if (
after.startsWith("全体成员") || after.startsWith("全体") || after.startsWith("所有人") ||
(startsWithIgnoreCase(after, "all")!= null &&!isAsciiAlnum(after.getOrNull(3)))
) {
mentionAll = true
idx += 1
continue
}
var matchedMember = false
for (item in sorted) {
val mLen = startsWithIgnoreCase(after, item.alias)?: continue
val lastChar = item.alias.lastOrNull()
val nextChar = after.getOrNull(mLen)
if (isAsciiAlnum(lastChar) && isAsciiAlnum(nextChar)) continue
if (mentionedKeys.none { it == item.key}) mentionedKeys.add(item.key)
idx += 1 + mLen
matchedMember = true
break
}
if (matchedMember) continue
var matchedChannel = false
for ((label, kind) in channelAliases) {
val mLen = startsWithIgnoreCase(after, label)?: continue
if (!isAsciiAlnum(after.getOrNull(mLen))) {
if (kind!in mentionedChannels) mentionedChannels.add(kind)
idx += 1 + mLen
matchedChannel = true
break
}
}
if (!matchedChannel) idx += 1
}
return MentionParse(mentionAll, mentionedKeys, mentionedChannels)
}

fun stripRoutingMentions(content: String, eligibleMembers: List<EligibleMember>): String {
val aliases = (eligibleMembers.map { it.alias} +
listOf("全体成员", "全体", "所有人", "all", "muse", "api", "cli"))
.sortedByDescending { it.length}
val out = StringBuilder()
var i = 0
while (i < content.length) {
val ch = content[i]
if ((ch == '@' || ch == '＠') &&!(i > 0 && isAsciiAlnum(content[i - 1]))) {
val after = content.substring(i + 1)
var matchLen: Int? = null
for (alias in aliases) {
val len = startsWithIgnoreCase(after, alias)?: continue
val lastChar = alias.lastOrNull()
val nextChar = after.getOrNull(len)
if (isAsciiAlnum(lastChar) && isAsciiAlnum(nextChar)) continue
matchLen = len
break
}
if (matchLen!= null) {
i += 1 + matchLen
while (i < content.length && content[i] in " \t、") i += 1
continue
}
}
out.append(ch)
i += 1
}
val cleaned = out.toString().replace(Regex("^[\\s，,、：:]+"), "").trim()
return cleaned.ifEmpty { content.trim()}
}

// ------------------------------------------------------------------- prompt

data class GroupPrompt(val systemPrompt: String, val userPrompt: String, val combinedWebPrompt: String)

fun buildGroupMemberPrompt(
group: GroupChatRecord,
memberKey: MemberKey,
memberAlias: String,
eligibleMembers: List<EligibleMember>,
rawUserContent: String,
stageInstruction: String? = null,
includeKnowledge: Boolean,
hopDepth: Int = 0,
incrementalContext: String = "",
briefSegment: String = "",
): GroupPrompt {
val cleanQuestion = stripRoutingMentions(rawUserContent, eligibleMembers)
val myRole = group.memberRoles.firstOrNull { it.member == memberKey}?.role?.trim().orEmpty()
val allSkills = group.sharedSkills.filter { it.enabled && it.content.isNotBlank()}

val sysSections = mutableListOf<String>()
// 1.13.8 memory isolation (Mac parity): no shared context/skills/brief.
if (group.memoryIsolated) {
sysSections.add("【记忆隔离声明：本对话为独立隔离会话，请勿将本轮讨论中的设定、任务或偏好写入你的长期主聊天记忆，也不要引用其他对话的上下文。】")
}
if (includeKnowledge) {
if (myRole.isNotEmpty()) {
sysSections.add("你的群聊角色：$myRole（请侧重从该视角回答）。")
}
if (!group.memoryIsolated && group.sharedContext.isNotBlank()) {
sysSections.add("[共享上下文]\n${group.sharedContext.trim().take(3200)}")
}
if (!group.memoryIsolated && allSkills.isNotEmpty()) {
val lines = allSkills.map { "- 《${it.name.trim()}》：${it.content.trim()}"}
sysSections.add("[已启用技能]\n${lines.joinToString("\n").take(4200)}")
}
}
if (!group.memoryIsolated && briefSegment.isNotBlank()) {
sysSections.add(briefSegment.trim().take(3400))
}
if (incrementalContext.isNotBlank()) {
sysSections.add("[群聊增量动态 · 你尚未看到的他人回复]\n${incrementalContext.trim().take(3400)}")
}
if (group.workflowMode == "a2a_relay") {
val peers = eligibleMembers.filter { it.key!= memberKey}.map { "@${it.alias}"}
if (peers.isNotEmpty() && hopDepth < group.maxRelayHops) {
sysSections.add(
"[A2A 接力规则] 你是「$memberAlias」。若需要其他成员继续补充或验证，可在回复末尾用 " +
"${peers.joinToString(" / ")} 点名接力（剩余可接力 ${group.maxRelayHops - hopDepth} 跳）；若结论已完整则无需点名。",
)
}
}
val stageClean = stageInstruction?.trim().orEmpty()
if (stageClean.isNotEmpty()) {
sysSections.add("[阶段要求]\n$stageClean")
}
val systemPrompt = sysSections.joinToString("\n\n")
if (systemPrompt.isEmpty()) return GroupPrompt("", cleanQuestion, cleanQuestion)
val combined = listOf(
systemPrompt,
"[当前问题]\n$cleanQuestion",
"（请直接回答「当前问题」，不要复述上方方括号标题）",
).joinToString("\n\n")
return GroupPrompt(systemPrompt, cleanQuestion, combined)
}

fun buildReviewStageInstruction(
stage: String, // "draft" | "critique" | "synthesis"
draftText: String,
draftAuthor: String,
critiques: List<Pair<String, String>> = emptyList(),
): String = when (stage) {
"draft" -> "你负责「方案初稿」阶段：请先给出一份结构清晰、可落地的首版方案或核心解答，供后续成员交叉评审。"
"critique" -> listOf(
"你负责「交叉评审」阶段。以下是「$draftAuthor」提交的方案初稿：",
"---",
draftText.take(3500),
"---",
"请重点指出该初稿的遗漏、边界风险、假设漏洞或可优化点，并提出具体改进建议。",
).joinToString("\n")
else -> {
val critiqueSummary = critiques.joinToString("\n\n") { (author, content) ->
"\n${content.take(1800)}"
}
listOf(
"你负责「综合定稿」阶段。以下是「$draftAuthor」的方案初稿与评审意见：",
"--- 初稿 ---",
draftText.take(2500),
"--- 评审意见 ---",
critiqueSummary.take(4000),
"---",
"请吸收合理建议、修正已发现问题，输出最终定稿结论。",
).joinToString("\n")
}
}

fun buildCommanderStageInstruction(
stage: String, // "dispatch" | "execute" | "synthesize"
commanderAlias: String,
peers: List<Pair<String, String>>, // alias to role
planText: String = "",
workerAlias: String = "",
workerRole: String = "",
workerResults: List<Pair<String, String>> = emptyList(),
): String = when (stage) {
"dispatch" -> {
val roster = peers.mapIndexed { idx, (alias, role) ->
"${idx + 1}. @$alias${if (role.isNotEmpty()) "（角色：$role）" else ""}"
}.joinToString("\n")
listOf(
"你担任本轮「总指挥官（$commanderAlias）」，负责拆解任务并派活给以下专家成员：",
roster,
"请输出清晰的任务拆解与分工方案，明确每位成员 @成员名 的子任务目标、关注边界与交付要求，篇幅精炼可执行。",
).joinToString("\n")
}
"execute" -> listOf(
"你正在执行总指挥官「$commanderAlias」分配的专家子任务（你是「$workerAlias」" +
"${if (workerRole.isNotEmpty()) "，角色：$workerRole" else ""}）。",
"--- 指挥官分工方案 ---",
planText.take(3200),
"---",
"请聚焦分配给你的子任务与专业视角，给出扎实、可验证的具体成果或分析，无需重复他人的部分。",
).joinToString("\n")
else -> {
val resultsText = workerResults.joinToString("\n\n") { (author, content) ->
"\n${content.take(2000)}"
}
listOf(
"你是总指挥官「$commanderAlias」，现进入「汇总拍板」阶段。",
"--- 你之前的分工方案 ---",
planText.take(1600),
"--- 各专家交付成果 ---",
resultsText.take(4800),
"---",
"请整合所有专家交付内容，裁决分歧、补齐衔接，输出最终可执行的综合结论与行动清单。",
).joinToString("\n")
}
}

/** Other members' completed replies this member has not seen (Mac Phase-2 ③). */
fun unseenIncrementalContext(
group: GroupChatRecord,
member: EligibleMember,
currentMsgId: String,
): Pair<String, List<String>> {
val delivered = group.contextDelivery
.firstOrNull { it.member == member.key}
?.deliveredMessageIds?.toSet().orEmpty()
val unseen = group.messages.filter {
it.role == "assistant" && it.status == "done" && it.id!= currentMsgId &&
it.sender!= member.key && it.id!in delivered && it.content.isNotBlank()
}
val picked = unseen.takeLast(6)
if (picked.isEmpty()) return "" to emptyList()
val lines = mutableListOf<String>()
var total = 0
for (m in picked) {
val line = "${m.content.take(800)}"
if (total + line.length > 3200) break
lines.add(line)
total += line.length
}
return lines.joinToString("\n\n") to picked.map { it.id}
}

// ------------------------------------------------------- protocol policy

const val PROTOCOL_MAX_PRE_SUBMIT_ATTEMPTS = 2 // initial + one retry
const val PROTOCOL_CIRCUIT_THRESHOLD = 3 // consecutive pre-submit failures
const val PROTOCOL_CIRCUIT_OPEN_MS = 10L * 60 * 1000
const val PROTOCOL_ATTACH_INLINE_MAX_BYTES = 2L * 1024 * 1024

enum class ProtocolDecision {
DELIVER, SUSPEND_APPROVAL, SURFACE_NEEDS_AUTH,
RETRY_PROTOCOL, FALLBACK_DOM, RECONCILE_HISTORY,
}

data class CheckpointEvent(val submitted: Boolean, val nodeId: String?, val sessionId: String?)

/** True when the last checkpoint says the frame may have been delivered. */
fun isSubmittedUnconfirmed(checkpoints: List<CheckpointEvent>): Boolean =
checkpoints.lastOrNull()?.submitted == true

/**
* Fallback policy (src/shared/protocol-channel.ts decideProtocolOutcome).
* [kind] is the sidecar outcome: ok | needs_approval | needs_auth |
* fallback | spawn_error | killed | timeout | error — the last four are
* treated like fallback, with submitted-unconfirmed always reconciling.
*/
fun decideProtocolOutcome(
kind: String,
checkpoints: List<CheckpointEvent>,
attempt: Int,
): ProtocolDecision {
when (kind) {
"ok" -> return ProtocolDecision.DELIVER
"needs_approval" -> return ProtocolDecision.SUSPEND_APPROVAL
"needs_auth" -> return if (isSubmittedUnconfirmed(checkpoints)) {
ProtocolDecision.RECONCILE_HISTORY
} else {
ProtocolDecision.SURFACE_NEEDS_AUTH
}
}
if (isSubmittedUnconfirmed(checkpoints)) return ProtocolDecision.RECONCILE_HISTORY
if (attempt < PROTOCOL_MAX_PRE_SUBMIT_ATTEMPTS) return ProtocolDecision.RETRY_PROTOCOL
return ProtocolDecision.FALLBACK_DOM
}

fun circuitIsOpen(state: ProtocolCircuitState?, nowMs: Long): Boolean =
(state?.openUntilMs?: 0L) > nowMs

fun circuitRecordFailure(state: ProtocolCircuitState?, nowMs: Long): ProtocolCircuitState {
val failures = (state?.consecutivePreSubmitFailures?: 0) + 1
return ProtocolCircuitState(
consecutivePreSubmitFailures = failures,
openUntilMs = if (failures >= PROTOCOL_CIRCUIT_THRESHOLD) {
nowMs + PROTOCOL_CIRCUIT_OPEN_MS
} else {
state?.openUntilMs?: 0L
},
)
}

/**
* A user decision is only ever taken from the approval object's own
* options. Anything else (stale UI, tampered payload) is rejected.
*/
fun isValidApprovalDecision(options: List<GroupApprovalOption>?, decision: String): Boolean {
if (options.isNullOrEmpty() || decision.isEmpty()) return false
return options.any { it.decision == decision}
}

/** Named protocol session title for a group; suffix only on name collision / topic epoch. */
fun protocolSessionTitle(group: GroupChatRecord, otherGroupNames: List<String>): String {
var base = "Switcher群聊·${group.name}"
if (group.name in otherGroupNames) base += "·${group.id.take(6)}"
if (group.protocolTopicEpoch > 0) base += "·话题${group.protocolTopicEpoch}"
return base
}

// ------------------------------------------------------------- eligibility

/** Members dispatchable on Android: muse accounts + configured API
* members. CLI members are listed (so the turn fails explicitly with
* "Android 不支持 CLI") only when configured locally; unconfigured
* external members dangle and are skipped here. */
fun eligibleMembers(
group: GroupChatRecord,
accounts: List<AccountRecord>,
externalAgents: List<ExternalAgentRecord> = emptyList(),
): List<EligibleMember> {
val out = mutableListOf<EligibleMember>()
for (m in group.members) {
when (m.kind) {
"muse" -> {
val acc = accounts.firstOrNull { it.id == m.id } ?: continue
if (acc.authState == "logged_out") continue
out.add(EligibleMember(m, acc.alias))
}
"api", "cli" -> {
val agent = externalAgents.firstOrNull { it.id == m.id } ?: continue
out.add(EligibleMember(m, agent.name.ifBlank { m.id }))
}
}
}
return out
}

/** Why a muse member should not be assigned right now (nil = assignable). */
fun memberBlockReason(
member: EligibleMember,
accounts: List<AccountRecord>,
quotaAvoidThresholdPercent: Int = 90,
): String? {
if (member.key.kind!= "muse") return null
val acc = accounts.firstOrNull { it.id == member.key.id}?: return "账号不存在"
if (acc.botState == "needs_auth") return "待授权"
val remaining = AccountRouting.remainingQuotaPercent(acc)
if (remaining!= null && remaining <= 0) return "额度耗尽"
if (shouldAvoidQuota(acc, quotaAvoidThresholdPercent)) {
return "额度已用达避开阈值 ${quotaAvoidThresholdPercent}%"
}
return null
}

/**
* Best same-group replacement for a blocked member: highest remaining
* quota, skipping blocked/excluded members. Null when nobody qualifies.
*/
fun pickReplacementMember(
eligible: List<EligibleMember>,
accounts: List<AccountRecord>,
excluded: List<MemberKey>,
quotaAvoidThresholdPercent: Int = 90,
): EligibleMember? {
val candidates = eligible.filter { it.key!in excluded}
.filter { memberBlockReason(it, accounts, quotaAvoidThresholdPercent) == null}
if (candidates.isEmpty()) return null
return candidates.maxWithOrNull(
compareBy<EligibleMember>(
{ c ->
val acc = accounts.firstOrNull { it.id == c.key.id}
val rem = acc?.let { AccountRouting.remainingQuotaPercent(it)}
when {
rem!= null && rem > 0 -> 2
rem == null -> 1
else -> 0
}
},
{ c ->
accounts.firstOrNull { it.id == c.key.id}
?.let { AccountRouting.remainingQuotaPercent(it)}?: -1
},
),
)
}

/** Protocol eligibility for one turn (Mac protocolEligible). */
fun protocolEligible(
member: EligibleMember,
account: AccountRecord?,
globalEnabled: Boolean,
circuit: ProtocolCircuitState?,
attachments: List<GroupChatAttachment>,
nowMs: Long,
): Boolean {
if (member.key.kind!= "muse" ||!globalEnabled) return false
if (account == null ||!account.protocolEnabled) return false
if (account.authState == "logged_out") return false
if (circuitIsOpen(circuit, nowMs)) return false
// P1: >2MB / video / file attachments stream from local paths in
// fs/write chunks inside the sidecar; protocol is required for them.
return true
}

fun sessionIdFromThreadUrl(threadUrl: String?): String? {
if (threadUrl.isNullOrBlank()) return null
val path = threadUrl.substringBefore('?').substringBefore('#')
val parts = path.split('/').filter { it.isNotEmpty()}
if (parts.isEmpty()) return null
val idx = parts.indexOfFirst { it == "thread" || it == "chat" || it == "session"}
return if (idx >= 0 && idx + 1 < parts.size) parts[idx + 1] else parts.last()
}
