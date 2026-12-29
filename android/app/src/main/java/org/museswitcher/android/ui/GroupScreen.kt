package org.museswitcher.android.ui

import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.museswitcher.android.data.appendVoiceText
import org.museswitcher.android.data.applyGroupIsolation
import org.museswitcher.android.data.AccountRecord
import org.museswitcher.android.data.AppSettings
import org.museswitcher.android.data.GroupChatAttachment
import org.museswitcher.android.data.GroupChatMessage
import org.museswitcher.android.data.GroupChatRecord
import org.museswitcher.android.data.GroupMemberRole
import org.museswitcher.android.data.ExternalAgentRecord
import org.museswitcher.android.data.GroupBrief
import org.museswitcher.android.data.GroupMemberModel
import org.museswitcher.android.data.MemberKey
import org.museswitcher.android.data.editedBrief
import org.museswitcher.android.data.exportGroupJson
import org.museswitcher.android.data.exportGroupMarkdown
import org.museswitcher.android.data.prunePlan
import org.museswitcher.android.data.searchGroupMessages
import org.museswitcher.android.ui.theme.AtelierDanger
import org.museswitcher.android.ui.theme.AtelierOnline
import org.museswitcher.android.ui.theme.AtelierWarn
import java.util.UUID

/**
 * Group chat UI (milestone B): group list, create/edit group with member
 * picker, message stream with @ routing chips, image attachments,
 * artifact previews, protocol/DOM channel badges, streaming partials,
 * and confirmation-card suspension UI (option buttons only — nothing is
 * ever auto-approved here).
 */

private val WORKFLOW_MODES = listOf(
    "parallel" to ("并行" to "Parallel"),
    "commander" to ("指挥官" to "Commander"),
    "review" to ("评审" to "Review"),
    "a2a_relay" to ("接力" to "Relay"),
)

private fun workflowLabel(mode: String, isEn: Boolean): String {
    val hit = WORKFLOW_MODES.firstOrNull { it.first == mode } ?: WORKFLOW_MODES[0]
    return if (isEn) hit.second.second else hit.second.first
}

@Composable
fun GroupScreen(
    imeVisible: Boolean = false,
    snackbarHostState: SnackbarHostState,
    accounts: List<AccountRecord>,
    externalAgents: List<ExternalAgentRecord> = emptyList(),
    groups: List<GroupChatRecord>,
    activeGroupId: String?,
    settings: AppSettings,
    isEn: Boolean,
    onBack: () -> Unit,
    onSelectGroup: (String?) -> Unit,
    onCreateGroup: (name: String, members: List<MemberKey>, workflowMode: String) -> Unit,
    onUpdateGroup: (GroupChatRecord) -> Unit,
    onDeleteGroup: (String) -> Unit,
    onSend: (groupId: String, content: String, attachments: List<GroupChatAttachment>) -> Unit,
    onDecideApproval: (groupId: String, msgId: String, decision: String) -> Unit,
    onRetry: (groupId: String, msgId: String) -> Unit,
    onStop: (groupId: String) -> Unit,
    onToggleGlobalProtocol: (Boolean) -> Unit,
    onToggleAccountProtocol: (accountId: String, enabled: Boolean) -> Unit,
    onOpenAccount: (AccountRecord) -> Unit,
    onShowMessage: (String) -> Unit,
) {
    val activeGroup = groups.firstOrNull { it.id == activeGroupId }
    var showCreate by remember { mutableStateOf(false) }
    var showSearch by remember { mutableStateOf(false) }

    if (activeGroup == null) {
        Scaffold(
            snackbarHost = { SnackbarHost(snackbarHostState) },
            containerColor = MaterialTheme.colorScheme.background,
            topBar = {
                GroupTopBar(
                    title = AppLang.bi(isEn, "群聊", "Group Chats"),
                    subtitle = AppLang.bi(
                        isEn,
                        "${groups.size} 个群 · 协议优先，DOM 回退",
                        "${groups.size} groups · protocol first, DOM fallback",
                    ),
                    onBack = onBack,
                    actions = {
                        IconButton(onClick = { showSearch = true }) {
                            Icon(
                                Icons.Default.Search,
                                contentDescription = AppLang.bi(isEn, "搜索群消息", "Search messages"),
                            )
                        }
                        IconButton(onClick = { showCreate = true }) {
                            Icon(Icons.Default.Add, contentDescription = AppLang.bi(isEn, "建群", "New group"))
                        }
                    },
                )
            },
        ) { innerPadding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .padding(horizontal = 14.dp, vertical = 10.dp),
            ) {
                if (accounts.isEmpty()) {
                    Text(
                        AppLang.bi(isEn, "先添加至少一个账号，再建群派活。", "Add an account first, then create a group."),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (groups.isEmpty() && accounts.isNotEmpty()) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(top = 48.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Icon(
                            Icons.Default.Groups,
                            contentDescription = null,
                            modifier = Modifier.size(44.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(10.dp))
                        Text(
                            AppLang.bi(isEn, "还没有群聊", "No groups yet"),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                        )
                        Text(
                            AppLang.bi(
                                isEn,
                                "建群选成员后，一条消息可 @全体或指定成员派活。",
                                "Create a group, then dispatch with @all or @member.",
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(14.dp))
                        Button(onClick = { showCreate = true }) {
                            Text(AppLang.bi(isEn, "新建群聊", "New Group"))
                        }
                    }
                }
                LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(groups, key = { it.id }) { group ->
                        GroupListCard(
                            group = group,
                            accounts = accounts,
                            isEn = isEn,
                            onClick = { onSelectGroup(group.id) },
                        )
                    }
                }
            }
        }
    } else {
        GroupChatPane(
            imeVisible = imeVisible,
            snackbarHostState = snackbarHostState,
            group = activeGroup,
            accounts = accounts,
            externalAgents = externalAgents,
            settings = settings,
            isEn = isEn,
            onBack = { onSelectGroup(null) },
            onUpdateGroup = onUpdateGroup,
            onDeleteGroup = { onDeleteGroup(activeGroup.id) },
            onSend = { content, attachments -> onSend(activeGroup.id, content, attachments) },
            onDecideApproval = { msgId, decision ->
                onDecideApproval(activeGroup.id, msgId, decision)
            },
            onRetry = { msgId -> onRetry(activeGroup.id, msgId) },
            onStop = { onStop(activeGroup.id) },
            onToggleGlobalProtocol = onToggleGlobalProtocol,
            onToggleAccountProtocol = onToggleAccountProtocol,
            onOpenAccount = onOpenAccount,
            onShowMessage = onShowMessage,
        )
    }

    if (showCreate) {
        CreateGroupDialog(
            accounts = accounts,
            externalAgents = externalAgents,
            isEn = isEn,
            onDismiss = { showCreate = false },
            onCreate = { name, members, mode ->
                showCreate = false
                onCreateGroup(name, members, mode)
            },
        )
    }
    if (showSearch) {
        GroupSearchDialog(
            groups = groups,
            isEn = isEn,
            onDismiss = { showSearch = false },
            onOpenGroup = { id ->
                showSearch = false
                onSelectGroup(id)
            },
        )
    }
}

@Composable
private fun GroupSearchDialog(
    groups: List<GroupChatRecord>,
    isEn: Boolean,
    onDismiss: () -> Unit,
    onOpenGroup: (String) -> Unit,
) {
    var query by remember { mutableStateOf("") }
    val hits = remember(query, groups) { searchGroupMessages(groups, query) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(AppLang.bi(isEn, "搜索群消息（跨群）", "Search group messages")) },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 560.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    label = { Text(AppLang.bi(isEn, "关键词", "Keyword")) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                if (query.isNotBlank() && hits.isEmpty()) {
                    Text(
                        AppLang.bi(isEn, "无匹配消息", "No matches"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                hits.forEach { hit ->
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onOpenGroup(hit.groupId) }
                            .padding(vertical = 6.dp),
                    ) {
                        Text(
                            "${hit.groupName} · ${hit.senderName} · " +
                                java.text.SimpleDateFormat(
                                    "MM-dd HH:mm", java.util.Locale.getDefault(),
                                ).format(java.util.Date(hit.createdAtMs)),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(hit.snippet, style = MaterialTheme.typography.bodySmall)
                    }
                    HorizontalDivider(thickness = 0.5.dp)
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(AppLang.bi(isEn, "关闭", "Close"))
            }
        },
    )
}

@Composable
private fun GroupTopBar(
    title: String,
    subtitle: String,
    onBack: () -> Unit,
    actions: @Composable () -> Unit = {},
) {
    Surface(color = MaterialTheme.colorScheme.background, tonalElevation = 1.dp) {
        Column(modifier = Modifier.statusBarsPadding()) {
            Row(
                modifier = Modifier.fillMaxWidth().height(54.dp).padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = onBack, modifier = Modifier.size(36.dp)) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        subtitle,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                actions()
            }
            HorizontalDivider(thickness = 0.5.dp)
        }
    }
}

@Composable
private fun GroupListCard(
    group: GroupChatRecord,
    accounts: List<AccountRecord>,
    isEn: Boolean,
    onClick: () -> Unit,
) {
    val memberNames = group.members.map { m ->
        if (m.kind == "muse") {
            accounts.firstOrNull { it.id == m.id }?.alias ?: AppLang.bi(isEn, "已删除账号", "Deleted")
        } else {
            "${m.kind} ${AppLang.bi(isEn, "成员", "member")}"
        }
    }
    val last = group.messages.lastOrNull()
    val waiting = group.messages.count { it.status == "waiting_approval" }
    Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier
            .fillMaxWidth()
            .border(0.5.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(12.dp))
            .clickable { onClick() },
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    group.name.ifBlank { AppLang.bi(isEn, "未命名群聊", "Untitled group") },
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                BadgeChip(workflowLabel(group.workflowMode, isEn), MaterialTheme.colorScheme.primary)
                isolationLabel(isEn, group.syncToOtherDevices, group.memoryIsolated)?.let {
                    Spacer(Modifier.width(6.dp))
                    BadgeChip(it, AtelierDanger)
                }
                if (waiting > 0) {
                    Spacer(Modifier.width(6.dp))
                    BadgeChip(
                        AppLang.bi(isEn, "待确认 $waiting", "$waiting approval"),
                        AtelierWarn,
                    )
                }
            }
            Spacer(Modifier.height(3.dp))
            Text(
                memberNames.joinToString("、"),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (last != null) {
                Spacer(Modifier.height(4.dp))
                Text(
                    "${last.senderName}：${last.content.replace("\n", " ").take(80)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun BadgeChip(text: String, color: Color) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(99.dp))
            .background(color.copy(alpha = 0.14f))
            .padding(horizontal = 7.dp, vertical = 2.dp),
    ) {
        Text(
            text,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            color = color,
        )
    }
}

@Composable
private fun CreateGroupDialog(
    accounts: List<AccountRecord>,
    externalAgents: List<ExternalAgentRecord> = emptyList(),
    isEn: Boolean,
    onDismiss: () -> Unit,
    onCreate: (String, List<MemberKey>, String) -> Unit,
) {
    var name by remember { mutableStateOf("") }
    var mode by remember { mutableStateOf("parallel") }
    val selected = remember { mutableStateListOf<String>() }
    val selectedExternal = remember { mutableStateListOf<MemberKey>() }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(AppLang.bi(isEn, "新建群聊", "New Group")) },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 520.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(AppLang.bi(isEn, "群名", "Group name")) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(10.dp))
                Text(
                    AppLang.bi(isEn, "选择成员（Muse 账号）", "Members (Muse accounts)"),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                accounts.forEach { acc ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                if (acc.id in selected) selected.remove(acc.id) else selected.add(acc.id)
                            }
                            .padding(vertical = 2.dp),
                    ) {
                        Checkbox(
                            checked = acc.id in selected,
                            onCheckedChange = { checked ->
                                if (checked) selected.add(acc.id) else selected.remove(acc.id)
                            },
                        )
                        Column {
                            Text(acc.alias, style = MaterialTheme.typography.bodyMedium)
                            Text(
                                acc.authState,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                if (externalAgents.isNotEmpty()) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        AppLang.bi(isEn, "外部成员（API 可派活，CLI 在 Android 明示不可用）", "External members"),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    externalAgents.forEach { agent ->
                        val key = MemberKey(
                            kind = if (agent.kind == "local_cli") "cli" else "api",
                            id = agent.id,
                        )
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    if (key in selectedExternal) {
                                        selectedExternal.remove(key)
                                    } else {
                                        selectedExternal.add(key)
                                    }
                                }
                                .padding(vertical = 2.dp),
                        ) {
                            Checkbox(
                                checked = key in selectedExternal,
                                onCheckedChange = { checked ->
                                    if (checked) selectedExternal.add(key)
                                    else selectedExternal.remove(key)
                                },
                            )
                            Column {
                                Text(agent.name, style = MaterialTheme.typography.bodyMedium)
                                Text(
                                    if (agent.kind == "local_cli") {
                                        AppLang.bi(isEn, "CLI · Android 不可执行", "CLI · unavailable on Android")
                                    } else {
                                        "API · ${agent.model}"
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
                Spacer(Modifier.height(10.dp))
                Text(
                    AppLang.bi(isEn, "派活模式", "Workflow"),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.height(6.dp))
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                ) {
                    WORKFLOW_MODES.forEach { (value, labels) ->
                        val label = if (isEn) labels.second else labels.first
                        val isSelected = mode == value
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(99.dp))
                                .background(
                                    if (isSelected) {
                                        MaterialTheme.colorScheme.primaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.surface
                                    },
                                )
                                .border(
                                    1.dp,
                                    if (isSelected) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.outline
                                    },
                                    RoundedCornerShape(99.dp),
                                )
                                .clickable { mode = value }
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                        ) {
                            Text(label, style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
                Text(
                    AppLang.bi(
                        isEn,
                        "指挥官：首位成员拆解派活→专家执行→指挥官拍板；评审：初稿→交叉评审→定稿；接力：成员回复中 @他人 继续。",
                        "Commander: first member dispatches; Review: draft→critique→synthesis; Relay: @mentions chain.",
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 6.dp),
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = name.isNotBlank() &&
                    (selected.isNotEmpty() || selectedExternal.isNotEmpty()),
                onClick = {
                    onCreate(
                        name.trim(),
                        selected.map { MemberKey.muse(it) } + selectedExternal.toList(),
                        mode,
                    )
                },
            ) { Text(AppLang.bi(isEn, "创建", "Create")) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(AppLang.bi(isEn, "取消", "Cancel")) }
        },
    )
}

@Composable
private fun GroupChatPane(
    imeVisible: Boolean = false,
    snackbarHostState: SnackbarHostState,
    group: GroupChatRecord,
    accounts: List<AccountRecord>,
    externalAgents: List<ExternalAgentRecord> = emptyList(),
    settings: AppSettings,
    isEn: Boolean,
    onBack: () -> Unit,
    onUpdateGroup: (GroupChatRecord) -> Unit,
    onDeleteGroup: () -> Unit,
    onSend: (String, List<GroupChatAttachment>) -> Unit,
    onDecideApproval: (String, String) -> Unit,
    onRetry: (String) -> Unit,
    onStop: () -> Unit,
    onToggleGlobalProtocol: (Boolean) -> Unit,
    onToggleAccountProtocol: (String, Boolean) -> Unit,
    onOpenAccount: (AccountRecord) -> Unit,
    onShowMessage: (String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var composer by remember(group.id) { mutableStateOf("") }
    val pendingAttachments = remember(group.id) { mutableStateListOf<GroupChatAttachment>() }
    var showSettings by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    var menuExpanded by remember { mutableStateOf(false) }
    var showBrief by remember { mutableStateOf(false) }
    var showArchive by remember { mutableStateOf(false) }
    var pendingExport by remember { mutableStateOf<Pair<String, String>?>(null) }
    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("*/*"),
    ) { uri ->
        val pending = pendingExport
        pendingExport = null
        if (uri != null && pending != null) {
            scope.launch {
                val ok = withContext(Dispatchers.IO) {
                    runCatching {
                        context.contentResolver.openOutputStream(uri)?.use { out ->
                            out.write(pending.second.toByteArray(Charsets.UTF_8))
                        } ?: throw IllegalStateException("无法写入目标文件")
                    }
                }
                onShowMessage(
                    ok.fold(
                        onSuccess = {
                            AppLang.bi(isEn, "已导出 ${pending.first}", "Exported ${pending.first}")
                        },
                        onFailure = { e ->
                            AppLang.bi(isEn, "导出失败：${e.message}", "Export failed: ${e.message}")
                        },
                    ),
                )
            }
        }
    }

    val memberAccounts = group.members.filter { it.kind == "muse" }
        .mapNotNull { m -> accounts.firstOrNull { it.id == m.id } }
    val anyRunning = group.messages.any {
        it.status in setOf("queued", "sending", "streaming")
    }

    val attachmentLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.GetMultipleContents(),
    ) { uris: List<Uri> ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        scope.launch {
            val room = 4 - pendingAttachments.size
            if (room <= 0) {
                onShowMessage(AppLang.bi(isEn, "单条消息最多附带 4 个附件", "Max 4 attachments"))
                return@launch
            }
            for (uri in uris.take(room)) {
                intakeAttachment(context, uri)
                    .onSuccess { pendingAttachments.add(it) }
                    .onFailure { e ->
                        onShowMessage(
                            AppLang.bi(
                                isEn,
                                "附件读取失败：${e.message}",
                                "Attachment failed: ${e.message}",
                            ),
                        )
                    }
            }
        }
    }

    val listState = rememberLazyListState()
    LaunchedEffect(group.messages.size, group.messages.lastOrNull()?.content?.length) {
        if (group.messages.isNotEmpty()) {
            listState.animateScrollToItem(group.messages.size - 1)
        }
    }
    ScrollToLatestOnIme(listState, group.messages.size, imeVisible)

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            GroupTopBar(
                title = group.name.ifBlank { AppLang.bi(isEn, "群聊", "Group") },
                subtitle = "${memberAccounts.joinToString("、") { it.alias }} · " +
                    workflowLabel(group.workflowMode, isEn) +
                    if (settings.protocolGroupEnabled) {
                        AppLang.bi(isEn, " · 协议优先", " · protocol first")
                    } else {
                        AppLang.bi(isEn, " · DOM", " · DOM")
                    } +
                    (isolationLabel(isEn, group.syncToOtherDevices, group.memoryIsolated)
                        ?.let { " · $it" } ?: ""),
                onBack = onBack,
                actions = {
                    if (anyRunning) {
                        IconButton(onClick = onStop) {
                            Icon(
                                Icons.Default.Stop,
                                contentDescription = AppLang.bi(isEn, "停止本轮", "Stop"),
                                tint = AtelierDanger,
                            )
                        }
                    }
                    Box {
                        IconButton(onClick = { menuExpanded = true }) {
                            Icon(Icons.Default.MoreVert, contentDescription = "More")
                        }
                        DropdownMenu(
                            expanded = menuExpanded,
                            onDismissRequest = { menuExpanded = false },
                        ) {
                            DropdownMenuItem(
                                text = { Text(AppLang.bi(isEn, "群设置与通道开关", "Group settings & channels")) },
                                onClick = {
                                    menuExpanded = false
                                    showSettings = true
                                },
                            )
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        AppLang.bi(
                                            isEn,
                                            "团队共享简报" + (group.brief?.let { " v${it.version}" } ?: ""),
                                            "Team brief" + (group.brief?.let { " v${it.version}" } ?: ""),
                                        ),
                                    )
                                },
                                onClick = {
                                    menuExpanded = false
                                    showBrief = true
                                },
                            )
                            DropdownMenuItem(
                                text = { Text(AppLang.bi(isEn, "导出 Markdown", "Export Markdown")) },
                                onClick = {
                                    menuExpanded = false
                                    pendingExport = "Markdown" to exportGroupMarkdown(group)
                                    exportLauncher.launch("${group.name}.md")
                                },
                            )
                            DropdownMenuItem(
                                text = { Text(AppLang.bi(isEn, "导出 JSON", "Export JSON")) },
                                onClick = {
                                    menuExpanded = false
                                    pendingExport = "JSON" to exportGroupJson(
                                        group, System.currentTimeMillis(),
                                    )
                                    exportLauncher.launch("${group.name}.json")
                                },
                            )
                            DropdownMenuItem(
                                text = { Text(AppLang.bi(isEn, "归档修剪旧消息", "Archive-prune")) },
                                onClick = {
                                    menuExpanded = false
                                    showArchive = true
                                },
                            )
                            DropdownMenuItem(
                                text = { Text(AppLang.bi(isEn, "删除群聊", "Delete group")) },
                                onClick = {
                                    menuExpanded = false
                                    confirmDelete = true
                                },
                            )
                        }
                    }
                },
            )
        },
        bottomBar = {
            Surface(color = MaterialTheme.colorScheme.background, tonalElevation = 2.dp) {
                Column(
                    modifier = Modifier
                        .navigationBarsPadding()
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                ) {
                    // @ routing chips: insert mention text (routing is parsed from text, Mac parity)
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(bottom = 6.dp),
                    ) {
                        MentionChip(AppLang.bi(isEn, "@全体", "@all")) {
                            composer = insertMention(composer, AppLang.bi(isEn, "全体", "all"))
                        }
                        memberAccounts.forEach { acc ->
                            MentionChip("@${acc.alias}") {
                                composer = insertMention(composer, acc.alias)
                            }
                        }
                        group.members.filter { it.kind != "muse" }.forEach { m ->
                            val agent = externalAgents.firstOrNull { it.id == m.id }
                            val label = agent?.name ?: AppLang.bi(isEn, "未配置成员", "Unconfigured")
                            MentionChip("@$label") {
                                composer = insertMention(composer, label)
                            }
                        }
                    }
                    if (pendingAttachments.isNotEmpty()) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState())
                                .padding(bottom = 6.dp),
                        ) {
                            pendingAttachments.forEach { att ->
                                Box {
                                    if (att.effectiveKind == "image" && att.dataUrl.isNotBlank()) {
                                        DataUrlImageView(
                                            dataUrl = att.dataUrl,
                                            modifier = Modifier
                                                .size(56.dp)
                                                .clip(RoundedCornerShape(8.dp)),
                                        )
                                    } else {
                                        Box(
                                            modifier = Modifier
                                                .size(56.dp)
                                                .clip(RoundedCornerShape(8.dp))
                                                .background(MaterialTheme.colorScheme.surfaceVariant)
                                                .padding(4.dp),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Text(
                                                "${att.name ?: att.effectiveKind}\n${formatBytes(att.sizeBytes)}",
                                                style = MaterialTheme.typography.labelSmall,
                                                maxLines = 3,
                                            )
                                        }
                                    }
                                    IconButton(
                                        onClick = { pendingAttachments.remove(att) },
                                        modifier = Modifier
                                            .size(20.dp)
                                            .align(Alignment.TopEnd)
                                            .background(
                                                MaterialTheme.colorScheme.surface.copy(alpha = 0.85f),
                                                RoundedCornerShape(99.dp),
                                            ),
                                    ) {
                                        Icon(
                                            Icons.Default.Close,
                                            contentDescription = "Remove",
                                            modifier = Modifier.size(13.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }
                    Row(verticalAlignment = Alignment.Bottom) {
                        IconButton(
                            onClick = { attachmentLauncher.launch("*/*") },
                            enabled = pendingAttachments.size < 4,
                        ) {
                            Icon(
                                Icons.Default.AttachFile,
                                contentDescription = AppLang.bi(isEn, "添加附件（图片/视频/文件）", "Attach file"),
                            )
                        }
                        VoiceInputButton(
                            isEn = isEn,
                            onText = { spoken -> composer = appendVoiceText(composer, spoken) },
                        )
                        OutlinedTextField(
                            value = composer,
                            onValueChange = { composer = it },
                            placeholder = {
                                Text(
                                    AppLang.bi(
                                        isEn,
                                        "发消息派活，@成员 指定，默认全体…",
                                        "Message the group, @member to target…",
                                    ),
                                )
                            },
                            modifier = Modifier.weight(1f).heightIn(max = 120.dp),
                            maxLines = 5,
                        )
                        Spacer(Modifier.width(6.dp))
                        Button(
                            enabled = composer.isNotBlank() || pendingAttachments.isNotEmpty(),
                            onClick = {
                                val text = composer
                                val atts = pendingAttachments.toList()
                                composer = ""
                                pendingAttachments.clear()
                                onSend(text, atts)
                            },
                        ) {
                            Icon(Icons.AutoMirrored.Filled.Send, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(AppLang.bi(isEn, "发送", "Send"))
                        }
                    }
                    Text(
                        AppLang.bi(
                            isEn,
                            "图片/视频/文件均可附（≤4 个、不限制大小，大文件可能耗时，官方页面自身上限除外）；>2MB 与视频走协议分片上传，API 成员仅图片",
                            "Image/video/file attachments (max 4, no size limit; large files may take a while, official page limits still apply); large/video via chunked protocol upload",
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
            }
        },
    ) { innerPadding ->
        if (group.messages.isEmpty()) {
            Box(
                modifier = Modifier.fillMaxSize().padding(innerPadding),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    AppLang.bi(
                        isEn,
                        "发第一条消息开始派活（默认全体成员）",
                        "Send the first message to dispatch (all members by default)",
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 32.dp),
                )
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
            ) {
                group.brief?.takeIf { it.text.isNotBlank() }?.let { brief ->
                    Surface(
                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { showBrief = true }
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                    ) {
                        Text(
                            AppLang.bi(
                                isEn,
                                "团队共享简报 v${brief.version}：${brief.text.replace("\n", " ").take(80)}",
                                "Team brief v${brief.version}: ${brief.text.take(80)}",
                            ),
                            style = MaterialTheme.typography.labelSmall,
                            maxLines = 2,
                        )
                    }
                }
            LazyColumn(
                state = listState,
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 12.dp, vertical = 10.dp),
            ) {
                items(group.messages, key = { it.id }) { msg ->
                    MessageBubble(
                        msg = msg,
                        isEn = isEn,
                        onDecideApproval = { decision -> onDecideApproval(msg.id, decision) },
                        onRetry = { onRetry(msg.id) },
                        onOpenSender = {
                            val acc = msg.sender?.let { s ->
                                accounts.firstOrNull { it.id == s.id }
                            }
                            if (acc != null) onOpenAccount(acc)
                        },
                        onShowMessage = onShowMessage,
                    )
                }
            }
            }
        }
    }

    if (showBrief) {
        BriefDialog(
            group = group,
            accounts = accounts,
            externalAgents = externalAgents,
            isEn = isEn,
            onDismiss = { showBrief = false },
            onSave = { updated ->
                showBrief = false
                onUpdateGroup(updated)
                onShowMessage(
                    AppLang.bi(
                        isEn,
                        "简报已更新为 v${updated.brief?.version}，成员下次派活时增量收到变更段",
                        "Brief updated; members get the changed segment next dispatch",
                    ),
                )
            },
        )
    }
    if (showArchive) {
        ArchiveDialog(
            group = group,
            keepDays = settings.groupArchiveKeepDays,
            keepCount = settings.groupArchiveKeepMessagesPerGroup,
            isEn = isEn,
            onDismiss = { showArchive = false },
            onExportFirst = {
                pendingExport = "JSON" to exportGroupJson(group, System.currentTimeMillis())
                exportLauncher.launch("${group.name}-archive-backup.json")
            },
            onPrune = { prunedIds ->
                showArchive = false
                val keptIds = group.messages.map { it.id }.toSet() - prunedIds.toSet()
                onUpdateGroup(
                    group.copy(
                        messages = group.messages.filter { it.id in keptIds },
                        contextDelivery = group.contextDelivery.map { d ->
                            d.copy(
                                deliveredMessageIds = d.deliveredMessageIds
                                    .filter { it in keptIds },
                            )
                        },
                    ),
                )
                onShowMessage(
                    AppLang.bi(
                        isEn,
                        "已归档修剪 ${prunedIds.size} 条旧消息（同步将以墓碑传播删除）",
                        "Pruned ${prunedIds.size} old messages",
                    ),
                )
            },
        )
    }
    if (showSettings) {
        GroupSettingsDialog(
            group = group,
            accounts = accounts,
            externalAgents = externalAgents,
            settings = settings,
            isEn = isEn,
            onDismiss = { showSettings = false },
            onSave = { updated ->
                showSettings = false
                onUpdateGroup(updated)
            },
            onToggleGlobalProtocol = onToggleGlobalProtocol,
            onToggleAccountProtocol = onToggleAccountProtocol,
        )
    }
    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text(AppLang.bi(isEn, "删除群聊", "Delete group")) },
            text = {
                Text(
                    AppLang.bi(
                        isEn,
                        "确认删除「${group.name}」及全部群消息？成员账号本身不受影响。",
                        "Delete \"${group.name}\" and all its messages? Accounts are unaffected.",
                    ),
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    onDeleteGroup()
                }) { Text(AppLang.bi(isEn, "确认删除", "Delete")) }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = false }) {
                    Text(AppLang.bi(isEn, "取消", "Cancel"))
                }
            },
        )
    }
}

private fun insertMention(current: String, alias: String): String {
    val mention = "@$alias "
    return if (current.isBlank() || current.endsWith(" ") || current.endsWith("\n")) {
        current + mention
    } else {
        "$current $mention"
    }
}

@Composable
private fun MentionChip(label: String, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(99.dp))
            .background(MaterialTheme.colorScheme.surface)
            .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(99.dp))
            .clickable { onClick() }
            .padding(horizontal = 10.dp, vertical = 5.dp),
    ) {
        Text(label, style = MaterialTheme.typography.labelMedium)
    }
}

@Composable
internal fun MessageBubble(
    msg: GroupChatMessage,
    isEn: Boolean,
    onDecideApproval: (String) -> Unit,
    onRetry: () -> Unit,
    onOpenSender: () -> Unit,
    onShowMessage: (String) -> Unit = {},
) {
    val isUser = msg.role == "user"
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 2.dp),
        horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start,
    ) {
        Column(
            modifier = Modifier.widthIn(max = 320.dp),
            horizontalAlignment = if (isUser) Alignment.End else Alignment.Start,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    msg.senderName,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = if (!isUser && msg.sender != null) {
                        Modifier.clickable { onOpenSender() }
                    } else {
                        Modifier
                    },
                )
                msg.stageLabel?.let { BadgeChip(it, MaterialTheme.colorScheme.secondary) }
                msg.model?.takeIf { it.isNotBlank() }?.let {
                    BadgeChip(it, MaterialTheme.colorScheme.tertiary)
                }
                when (msg.channel) {
                    "protocol" -> BadgeChip(
                        AppLang.bi(isEn, "协议", "Protocol"),
                        AtelierOnline,
                    )
                    "dom" -> BadgeChip("DOM", AtelierWarn)
                }
                StatusBadge(msg.status, isEn)
            }
            Spacer(Modifier.height(4.dp))
            Surface(
                color = if (isUser) {
                    MaterialTheme.colorScheme.primaryContainer
                } else {
                    MaterialTheme.colorScheme.surface
                },
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.border(
                    0.5.dp,
                    MaterialTheme.colorScheme.outline,
                    RoundedCornerShape(12.dp),
                ),
            ) {
                Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
                    msg.attachments.orEmpty().forEach { att ->
                        AttachmentPreview(att = att, isEn = isEn, onShowMessage = onShowMessage)
                        Spacer(Modifier.height(6.dp))
                    }
                    if (msg.content.isNotBlank()) {
                        Text(msg.content, style = MaterialTheme.typography.bodyMedium)
                    } else if (msg.status in setOf("queued", "sending", "streaming")) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(8.dp))
                            Text(
                                when (msg.status) {
                                    "queued" -> AppLang.bi(isEn, "排队中…", "Queued…")
                                    "sending" -> AppLang.bi(isEn, "发送中…", "Sending…")
                                    else -> AppLang.bi(isEn, "生成中…", "Generating…")
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    msg.artifacts.orEmpty().forEach { art ->
                        Spacer(Modifier.height(6.dp))
                        ArtifactPreview(art = art, isEn = isEn, onShowMessage = onShowMessage)
                    }
                    if (!msg.error.isNullOrBlank()) {
                        Spacer(Modifier.height(6.dp))
                        Text(
                            msg.error,
                            style = MaterialTheme.typography.bodySmall,
                            color = AtelierDanger,
                        )
                    }
                }
            }
            val approval = msg.protocolApproval
            if (msg.status == "waiting_approval" && approval != null) {
                Spacer(Modifier.height(6.dp))
                Surface(
                    color = AtelierWarn.copy(alpha = 0.12f),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(1.dp, AtelierWarn.copy(alpha = 0.5f), RoundedCornerShape(12.dp)),
                ) {
                    Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
                        Text(
                            AppLang.bi(isEn, "需要你确认（不会自动批准）", "Your confirmation needed (never auto-approved)"),
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold,
                            color = AtelierWarn,
                        )
                        if (approval.summary.isNotBlank()) {
                            Spacer(Modifier.height(4.dp))
                            Text(approval.summary, style = MaterialTheme.typography.bodySmall)
                        }
                        approval.displayHint?.takeIf { it.isNotBlank() }?.let { hint ->
                            Spacer(Modifier.height(2.dp))
                            Text(
                                hint,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Spacer(Modifier.height(8.dp))
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                        ) {
                            approval.options.forEach { option ->
                                if (option.destructive == true) {
                                    OutlinedButton(onClick = { onDecideApproval(option.decision) }) {
                                        Text(option.label, color = AtelierDanger)
                                    }
                                } else {
                                    Button(onClick = { onDecideApproval(option.decision) }) {
                                        Text(option.label)
                                    }
                                }
                            }
                        }
                    }
                }
            }
            if (msg.status == "error" || msg.status == "needs_auth" || msg.status == "stopped") {
                Spacer(Modifier.height(4.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedButton(onClick = onRetry) {
                        Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(14.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(AppLang.bi(isEn, "重试本条", "Retry"))
                    }
                    if (msg.status == "needs_auth" && msg.sender != null) {
                        OutlinedButton(onClick = onOpenSender) {
                            Text(AppLang.bi(isEn, "打开账号登录", "Open account"))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StatusBadge(status: String, isEn: Boolean) {
    val (label, color) = when (status) {
        "queued" -> AppLang.bi(isEn, "排队", "Queued") to Color.Gray
        "sending" -> AppLang.bi(isEn, "发送中", "Sending") to MaterialTheme.colorScheme.primary
        "streaming" -> AppLang.bi(isEn, "生成中", "Streaming") to MaterialTheme.colorScheme.primary
        "waiting_approval" -> AppLang.bi(isEn, "待确认", "Approval") to AtelierWarn
        "needs_auth" -> AppLang.bi(isEn, "待登录", "Needs login") to AtelierDanger
        "error" -> AppLang.bi(isEn, "失败", "Error") to AtelierDanger
        "stopped" -> AppLang.bi(isEn, "已停止", "Stopped") to Color.Gray
        else -> return
    }
    BadgeChip(label, color)
}

@Composable
private fun GroupSettingsDialog(
    group: GroupChatRecord,
    accounts: List<AccountRecord>,
    externalAgents: List<ExternalAgentRecord> = emptyList(),
    settings: AppSettings,
    isEn: Boolean,
    onDismiss: () -> Unit,
    onSave: (GroupChatRecord) -> Unit,
    onToggleGlobalProtocol: (Boolean) -> Unit,
    onToggleAccountProtocol: (String, Boolean) -> Unit,
) {
    var name by remember(group.id) { mutableStateOf(group.name) }
    var mode by remember(group.id) { mutableStateOf(group.workflowMode) }
    var sharedContext by remember(group.id) { mutableStateOf(group.sharedContext) }
    var isoSync by remember(group.id) { mutableStateOf(group.syncToOtherDevices) }
    var isoMem by remember(group.id) { mutableStateOf(group.memoryIsolated) }
    var isoDeleteRemote by remember(group.id) {
        mutableStateOf<Boolean?>(null)
    }
    val selected = remember(group.id) {
        mutableStateListOf<String>().apply {
            addAll(group.members.filter { it.kind == "muse" }.map { it.id })
        }
    }
    val roles = remember(group.id) {
        mutableStateListOf<Pair<String, String>>().apply {
            group.members.filter { it.kind == "muse" }.forEach { m ->
                add(m.id to (group.memberRoles.firstOrNull { it.member == m }?.role ?: ""))
            }
        }
    }
    val selectedExternal = remember(group.id) {
        mutableStateListOf<MemberKey>().apply {
            addAll(group.members.filter { it.kind != "muse" })
        }
    }
    var modelPickerFor by remember { mutableStateOf<MemberKey?>(null) }
    val memberModels = remember(group.id) {
        mutableStateListOf<GroupMemberModel>().apply { addAll(group.memberModels) }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(AppLang.bi(isEn, "群设置", "Group Settings")) },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 560.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(AppLang.bi(isEn, "群名", "Group name")) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    AppLang.bi(isEn, "派活模式", "Workflow"),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.height(6.dp))
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                ) {
                    WORKFLOW_MODES.forEach { (value, labels) ->
                        val label = if (isEn) labels.second else labels.first
                        val isSelected = mode == value
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(99.dp))
                                .background(
                                    if (isSelected) {
                                        MaterialTheme.colorScheme.primaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.surface
                                    },
                                )
                                .border(
                                    1.dp,
                                    if (isSelected) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.outline
                                    },
                                    RoundedCornerShape(99.dp),
                                )
                                .clickable { mode = value }
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                        ) { Text(label, style = MaterialTheme.typography.labelMedium) }
                    }
                }
                Spacer(Modifier.height(10.dp))
                Text(
                    AppLang.bi(isEn, "成员与角色", "Members & roles"),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                accounts.forEach { acc ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                    ) {
                        Checkbox(
                            checked = acc.id in selected,
                            onCheckedChange = { checked ->
                                if (checked) {
                                    selected.add(acc.id)
                                    if (roles.none { it.first == acc.id }) roles.add(acc.id to "")
                                } else {
                                    selected.remove(acc.id)
                                }
                            },
                        )
                        Text(acc.alias, modifier = Modifier.width(84.dp), maxLines = 1)
                        val roleIdx = roles.indexOfFirst { it.first == acc.id }
                        OutlinedTextField(
                            value = if (roleIdx >= 0) roles[roleIdx].second else "",
                            onValueChange = { v ->
                                if (roleIdx >= 0) roles[roleIdx] = acc.id to v
                                else roles.add(acc.id to v)
                            },
                            placeholder = { Text(AppLang.bi(isEn, "角色（可选）", "Role (optional)")) },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
                if (externalAgents.isNotEmpty() || selectedExternal.isNotEmpty()) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        AppLang.bi(isEn, "外部成员", "External members"),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    externalAgents.forEach { agent ->
                        val key = MemberKey(
                            kind = if (agent.kind == "local_cli") "cli" else "api",
                            id = agent.id,
                        )
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                        ) {
                            Checkbox(
                                checked = key in selectedExternal,
                                onCheckedChange = { checked ->
                                    if (checked) selectedExternal.add(key)
                                    else selectedExternal.remove(key)
                                },
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(agent.name, style = MaterialTheme.typography.bodyMedium)
                                Text(
                                    if (agent.kind == "local_cli") {
                                        AppLang.bi(isEn, "CLI · Android 不可执行", "CLI · unavailable on Android")
                                    } else {
                                        "API · " + (
                                            memberModels.firstOrNull { it.member == key }?.model
                                                ?: agent.model
                                            )
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            if (key in selectedExternal) {
                                TextButton(onClick = { modelPickerFor = key }) {
                                    Text(AppLang.bi(isEn, "模型", "Model"))
                                }
                            }
                        }
                    }
                    // Dangling external members (not configured here) stay
                    // visible and removable, never silently dropped.
                    selectedExternal
                        .filter { key -> externalAgents.none { it.id == key.id } }
                        .forEach { key ->
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                            ) {
                                Checkbox(
                                    checked = true,
                                    onCheckedChange = { selectedExternal.remove(key) },
                                )
                                Text(
                                    AppLang.bi(
                                        isEn,
                                        "${key.kind} 成员未在本机配置",
                                        "${key.kind} member not configured here",
                                    ),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = AtelierDanger,
                                )
                            }
                        }
                }
                // Muse members: model is fixed (protocol has no model field).
                if (selected.isNotEmpty()) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        AppLang.bi(
                            isEn,
                            "Muse 成员模型：默认模型（协议通道不支持指定模型）",
                            "Muse members: default model (protocol has no model field)",
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(
                    value = sharedContext,
                    onValueChange = { sharedContext = it },
                    label = { Text(AppLang.bi(isEn, "共享上下文", "Shared context")) },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 72.dp),
                    maxLines = 5,
                )
                Spacer(Modifier.height(12.dp))
                HorizontalDivider()
                Spacer(Modifier.height(10.dp))
                Text(
                    AppLang.bi(isEn, "对话隔离", "Chat isolation"),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                IsolationToggles(
                    isEn = isEn,
                    sync = isoSync,
                    isolated = isoMem,
                    onChange = { sync, isolated, deleteRemote ->
                        if (sync != null) {
                            isoSync = sync
                            if (!sync && isolated == null) isoMem = true
                            isoDeleteRemote = deleteRemote
                        }
                        if (isolated != null) isoMem = isolated
                    },
                )
                Spacer(Modifier.height(12.dp))
                HorizontalDivider()
                Spacer(Modifier.height(10.dp))
                Text(
                    AppLang.bi(isEn, "协议通道开关", "Protocol channel"),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(AppLang.bi(isEn, "全局：群聊协议优先", "Global: protocol first"))
                        Text(
                            AppLang.bi(
                                isEn,
                                "关掉后所有群成员走 DOM 通道",
                                "Off = all members use DOM",
                            ),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = settings.protocolGroupEnabled,
                        onCheckedChange = onToggleGlobalProtocol,
                    )
                }
                accounts.filter { it.id in selected }.forEach { acc ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                    ) {
                        Text(
                            AppLang.bi(isEn, "「${acc.alias}」协议通道", "\"${acc.alias}\" protocol"),
                            modifier = Modifier.weight(1f),
                        )
                        Switch(
                            checked = acc.protocolEnabled,
                            onCheckedChange = { onToggleAccountProtocol(acc.id, it) },
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = name.isNotBlank() &&
                    (selected.isNotEmpty() || selectedExternal.isNotEmpty()),
                onClick = {
                    onSave(
                        applyGroupIsolation(
                            group.copy(
                            name = name.trim(),
                            members = selected.map { MemberKey.muse(it) } +
                                selectedExternal.toList(),
                            memberModels = memberModels.toList(),
                            workflowMode = mode,
                            sharedContext = sharedContext,
                            memberRoles = roles
                                .filter { it.first in selected && it.second.isNotBlank() }
                                .map { GroupMemberRole(MemberKey.muse(it.first), it.second.trim()) },
                            ),
                            sync = isoSync,
                            isolated = isoMem,
                            deleteRemoteCopy = isoDeleteRemote,
                        ),
                    )
                },
            ) { Text(AppLang.bi(isEn, "保存", "Save")) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(AppLang.bi(isEn, "取消", "Cancel")) }
        },
    )
    val pickerMember = modelPickerFor
    if (pickerMember != null) {
        val agent = externalAgents.firstOrNull { it.id == pickerMember.id }
        ModelSelectorDialog(
            memberKind = pickerMember.kind,
            memberLabel = agent?.name ?: pickerMember.id,
            chosenModel = memberModels.firstOrNull { it.member == pickerMember }?.model,
            agent = agent,
            isEn = isEn,
            onDismiss = { modelPickerFor = null },
            onPick = { model ->
                modelPickerFor = null
                memberModels.removeAll { it.member == pickerMember }
                if (!model.isNullOrBlank()) {
                    memberModels.add(
                        GroupMemberModel(
                            member = pickerMember, model = model,
                            updatedAtMs = System.currentTimeMillis(),
                        ),
                    )
                }
            },
        )
    }
}

@Composable
private fun BriefDialog(
    group: GroupChatRecord,
    accounts: List<AccountRecord>,
    externalAgents: List<ExternalAgentRecord>,
    isEn: Boolean,
    onDismiss: () -> Unit,
    onSave: (GroupChatRecord) -> Unit,
) {
    var text by remember(group.id, group.brief?.version) {
        mutableStateOf(group.brief?.text ?: "")
    }
    fun memberLabel(member: MemberKey): String = when (member.kind) {
        "muse" -> accounts.firstOrNull { it.id == member.id }?.alias ?: member.id
        else -> externalAgents.firstOrNull { it.id == member.id }?.name
            ?: AppLang.bi(isEn, "成员未在本机配置", "Unconfigured member")
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                AppLang.bi(
                    isEn,
                    "团队共享简报" + (group.brief?.let { " v${it.version}" } ?: "（未设置）"),
                    "Team brief" + (group.brief?.let { " v${it.version}" } ?: ""),
                ),
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 560.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                Text(
                    AppLang.bi(
                        isEn,
                        "简报随群同步；成员下次派活时只收到变更段并回 ack。保存即生成新版本。",
                        "Synced with the group; members receive only the changed segment and ack it.",
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    label = { Text(AppLang.bi(isEn, "简报内容", "Brief text")) },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 120.dp),
                    maxLines = 10,
                )
                if (group.members.isNotEmpty()) {
                    Spacer(Modifier.height(10.dp))
                    Text(
                        AppLang.bi(isEn, "成员确认状态", "Member acks"),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    group.members.forEach { member ->
                        val ack = group.briefAcks.firstOrNull { it.member == member }?.version
                            ?: group.contextDelivery
                                .firstOrNull { it.member == member }?.briefVersion
                            ?: 0
                        val current = group.brief?.version ?: 0
                        Text(
                            "· ${memberLabel(member)}：" + when {
                                current == 0 -> AppLang.bi(isEn, "无简报", "no brief")
                                ack >= current -> AppLang.bi(isEn, "已确认 v$ack", "acked v$ack")
                                else -> AppLang.bi(
                                    isEn,
                                    "待投递（已确认 v$ack / 当前 v$current）",
                                    "pending (acked v$ack / current v$current)",
                                )
                            },
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = text.trim() != (group.brief?.text ?: ""),
                onClick = {
                    onSave(
                        group.copy(
                            brief = editedBrief(
                                current = group.brief,
                                newText = text.trim(),
                                updatedBy = "android",
                                nowMs = System.currentTimeMillis(),
                            ),
                        ),
                    )
                },
            ) { Text(AppLang.bi(isEn, "保存新版本", "Save new version")) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(AppLang.bi(isEn, "取消", "Cancel"))
            }
        },
    )
}

@Composable
private fun ArchiveDialog(
    group: GroupChatRecord,
    keepDays: Int,
    keepCount: Int,
    isEn: Boolean,
    onDismiss: () -> Unit,
    onExportFirst: () -> Unit,
    onPrune: (List<String>) -> Unit,
) {
    var exported by remember(group.id) { mutableStateOf(false) }
    val (_, pruneIds) = remember(group.id, group.messages.size, keepDays, keepCount) {
        prunePlan(group.messages, keepDays, keepCount, System.currentTimeMillis())
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(AppLang.bi(isEn, "归档修剪旧消息", "Archive-prune")) },
        text = {
            Column {
                Text(
                    AppLang.bi(
                        isEn,
                        "保留策略：最近 $keepDays 天且每群最新 $keepCount 条（两者都超出才修剪）。" +
                            "当前 ${group.messages.size} 条，符合修剪 ${pruneIds.size} 条。" +
                            "修剪后删除将随同步以墓碑传播到其他设备。",
                        "Retention: last $keepDays days and newest $keepCount per group. " +
                            "${pruneIds.size} of ${group.messages.size} messages would be pruned.",
                    ),
                    style = MaterialTheme.typography.bodySmall,
                )
                Spacer(Modifier.height(10.dp))
                OutlinedButton(
                    onClick = {
                        exported = true
                        onExportFirst()
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        AppLang.bi(
                            isEn,
                            if (exported) "已发起备份导出（可再次导出）" else "先导出 JSON 备份（修剪前必须）",
                            "Export JSON backup first (required)",
                        ),
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = exported && pruneIds.isNotEmpty(),
                onClick = { onPrune(pruneIds) },
            ) {
                Text(
                    AppLang.bi(
                        isEn,
                        "修剪 ${pruneIds.size} 条",
                        "Prune ${pruneIds.size}",
                    ),
                    color = AtelierDanger,
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(AppLang.bi(isEn, "取消", "Cancel"))
            }
        },
    )
}
