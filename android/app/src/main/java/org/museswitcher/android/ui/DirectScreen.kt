package org.museswitcher.android.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import org.museswitcher.android.data.appendVoiceText
import org.museswitcher.android.data.applyDirectIsolation
import org.museswitcher.android.data.AccountRecord
import org.museswitcher.android.data.DirectChatRecord
import org.museswitcher.android.data.ExternalAgentRecord
import org.museswitcher.android.data.GroupChatAttachment
import org.museswitcher.android.data.MUSE_DEFAULT_MODEL_LABEL
import org.museswitcher.android.data.MemberKey
import org.museswitcher.android.data.resolveEffectiveModel
import org.museswitcher.android.ui.theme.AtelierDanger
import java.util.UUID

/**
 * P1 direct (1:1) chats: Muse accounts and external API/CLI members
 * side by side. External config/API key is device-local (never
 * synced); a chat whose member is not configured here shows
 * 「成员未在本机配置」 explicitly. CLI members cannot run on Android.
 */
@Composable
fun DirectScreen(
    imeVisible: Boolean = false,
    snackbarHostState: SnackbarHostState,
    accounts: List<AccountRecord>,
    externalAgents: List<ExternalAgentRecord>,
    directChats: List<DirectChatRecord>,
    activeDirectChatId: String?,
    isEn: Boolean,
    onBack: () -> Unit,
    onSelectChat: (String?) -> Unit,
    onCreateChat: (MemberKey) -> Unit,
    onDeleteChat: (String) -> Unit,
    onSaveAgent: (ExternalAgentRecord) -> Unit,
    onDeleteAgent: (String) -> Unit,
    onSend: (chatId: String, content: String, attachments: List<GroupChatAttachment>) -> Unit,
    onStop: (String) -> Unit,
    onDecideApproval: (chatId: String, msgId: String, decision: String) -> Unit,
    onRetry: (chatId: String, msgId: String) -> Unit,
    onSetModel: (chatId: String, model: String?) -> Unit,
    onUpdateChat: (DirectChatRecord) -> Unit = {},
    onShowMessage: (String) -> Unit,
) {
    val activeChat = directChats.firstOrNull { it.id == activeDirectChatId }
    var showNewChat by remember { mutableStateOf(false) }
    var editingAgent by remember { mutableStateOf<ExternalAgentRecord?>(null) }
    var showAgentEditor by remember { mutableStateOf(false) }

    fun memberLabel(member: MemberKey): String = when (member.kind) {
        "muse" -> accounts.firstOrNull { it.id == member.id }?.alias
            ?: AppLang.bi(isEn, "成员未在本机配置", "Member not configured here")
        else -> externalAgents.firstOrNull { it.id == member.id }?.name
            ?: AppLang.bi(isEn, "成员未在本机配置", "Member not configured here")
    }

    if (activeChat == null) {
        Scaffold(
            snackbarHost = { SnackbarHost(snackbarHostState) },
            containerColor = MaterialTheme.colorScheme.background,
            topBar = {
                Surface(color = MaterialTheme.colorScheme.background, tonalElevation = 1.dp) {
                    Column(modifier = Modifier.statusBarsPadding()) {
                        Row(
                            modifier = Modifier.fillMaxWidth().height(54.dp)
                                .padding(horizontal = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            IconButton(onClick = onBack, modifier = Modifier.size(36.dp)) {
                                Icon(
                                    Icons.AutoMirrored.Filled.ArrowBack,
                                    contentDescription = "Back",
                                )
                            }
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    AppLang.bi(isEn, "单聊", "Direct Chats"),
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold,
                                )
                                Text(
                                    AppLang.bi(
                                        isEn,
                                        "${directChats.size} 个单聊 · Muse / API / CLI 成员并列",
                                        "${directChats.size} chats · Muse / API / CLI members",
                                    ),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            IconButton(onClick = { showNewChat = true }) {
                                Icon(
                                    Icons.Default.Add,
                                    contentDescription = AppLang.bi(isEn, "新建单聊", "New chat"),
                                )
                            }
                        }
                        HorizontalDivider(thickness = 0.5.dp)
                    }
                }
            },
        ) { innerPadding ->
            LazyColumn(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .padding(horizontal = 14.dp, vertical = 10.dp),
            ) {
                item {
                    Text(
                        AppLang.bi(
                            isEn,
                            "外部成员配置/API Key 只存本机、不随同步下发；未配置设备上单聊会明示「成员未在本机配置」。",
                            "External config/API keys stay on this device and never sync.",
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { showNewChat = true }, modifier = Modifier.weight(1f)) {
                            Text(AppLang.bi(isEn, "新建单聊", "New Direct Chat"))
                        }
                        OutlinedButton(onClick = {
                            editingAgent = null
                            showAgentEditor = true
                        }) {
                            Text(AppLang.bi(isEn, "添加外部成员", "Add External Member"))
                        }
                    }
                    if (externalAgents.isNotEmpty()) {
                        Spacer(Modifier.height(12.dp))
                        Text(
                            AppLang.bi(isEn, "本机外部成员", "External members on this device"),
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
                items(externalAgents, key = { it.id }) { agent ->
                    Surface(
                        color = MaterialTheme.colorScheme.surface,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .border(
                                0.5.dp, MaterialTheme.colorScheme.outline,
                                RoundedCornerShape(12.dp),
                            )
                            .clickable {
                                editingAgent = agent
                                showAgentEditor = true
                            },
                    ) {
                        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
                            Text(
                                agent.name,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                            )
                            Text(
                                if (agent.kind == "local_cli") {
                                    AppLang.bi(
                                        isEn,
                                        "CLI · ${agent.command} · Android 不可执行",
                                        "CLI · unavailable on Android",
                                    )
                                } else {
                                    "API · ${agent.baseUrl} · ${agent.model}"
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                if (directChats.isNotEmpty()) {
                    item {
                        Spacer(Modifier.height(6.dp))
                        Text(
                            AppLang.bi(isEn, "单聊列表", "Chats"),
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
                items(directChats, key = { it.id }) { chat ->
                    val last = chat.messages.lastOrNull()
                    val configured = when (chat.member.kind) {
                        "muse" -> accounts.any { it.id == chat.member.id }
                        else -> externalAgents.any { it.id == chat.member.id }
                    }
                    Surface(
                        color = MaterialTheme.colorScheme.surface,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .border(
                                0.5.dp, MaterialTheme.colorScheme.outline,
                                RoundedCornerShape(12.dp),
                            )
                            .clickable { onSelectChat(chat.id) },
                    ) {
                        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
                            Text(
                                chat.title.ifBlank { memberLabel(chat.member) },
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                when {
                                    !configured -> AppLang.bi(
                                        isEn,
                                        "成员未在本机配置（${chat.member.kind}）",
                                        "Member not configured here (${chat.member.kind})",
                                    )
                                    chat.member.kind == "muse" ->
                                        "Muse · $MUSE_DEFAULT_MODEL_LABEL"
                                    chat.member.kind == "cli" -> AppLang.bi(
                                        isEn, "CLI · Android 不可执行", "CLI · unavailable",
                                    )
                                    else -> "API · ${chat.model ?: externalAgents.firstOrNull { it.id == chat.member.id }?.model ?: ""}"
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = if (configured) {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                } else {
                                    AtelierDanger
                                },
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
            }
        }
    } else {
        DirectChatPane(
            imeVisible = imeVisible,
            snackbarHostState = snackbarHostState,
            chat = activeChat,
            accounts = accounts,
            externalAgents = externalAgents,
            isEn = isEn,
            onBack = { onSelectChat(null) },
            onDeleteChat = { onDeleteChat(activeChat.id) },
            onSend = { content, atts -> onSend(activeChat.id, content, atts) },
            onStop = { onStop(activeChat.id) },
            onDecideApproval = { msgId, decision ->
                onDecideApproval(activeChat.id, msgId, decision)
            },
            onRetry = { msgId -> onRetry(activeChat.id, msgId) },
            onSetModel = { model -> onSetModel(activeChat.id, model) },
            onUpdateChat = onUpdateChat,
            onShowMessage = onShowMessage,
        )
    }

    if (showNewChat) {
        NewDirectChatDialog(
            accounts = accounts,
            externalAgents = externalAgents,
            isEn = isEn,
            onDismiss = { showNewChat = false },
            onPick = { member ->
                showNewChat = false
                onCreateChat(member)
            },
            onAddAgent = {
                showNewChat = false
                editingAgent = null
                showAgentEditor = true
            },
        )
    }
    if (showAgentEditor) {
        ExternalAgentEditorDialog(
            editing = editingAgent,
            isEn = isEn,
            onDismiss = { showAgentEditor = false },
            onSave = { agent ->
                showAgentEditor = false
                onSaveAgent(agent)
            },
            onDelete = editingAgent?.let { agent ->
                {
                    showAgentEditor = false
                    onDeleteAgent(agent.id)
                }
            },
        )
    }
}

@Composable
private fun NewDirectChatDialog(
    accounts: List<AccountRecord>,
    externalAgents: List<ExternalAgentRecord>,
    isEn: Boolean,
    onDismiss: () -> Unit,
    onPick: (MemberKey) -> Unit,
    onAddAgent: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(AppLang.bi(isEn, "新建单聊", "New Direct Chat")) },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 560.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                Text(
                    AppLang.bi(isEn, "Muse 账号", "Muse accounts"),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                if (accounts.isEmpty()) {
                    Text(
                        AppLang.bi(isEn, "暂无账号", "No accounts"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                accounts.forEach { acc ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onPick(MemberKey.muse(acc.id)) }
                            .padding(vertical = 8.dp),
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(acc.alias, style = MaterialTheme.typography.bodyMedium)
                            Text(
                                "Muse · $MUSE_DEFAULT_MODEL_LABEL",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    HorizontalDivider(thickness = 0.5.dp)
                }
                Spacer(Modifier.height(10.dp))
                Text(
                    AppLang.bi(isEn, "外部成员", "External members"),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                if (externalAgents.isEmpty()) {
                    Text(
                        AppLang.bi(
                            isEn,
                            "暂无外部成员，先添加 API 成员（配置只存本机）",
                            "No external members yet",
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                externalAgents.forEach { agent ->
                    val kind = if (agent.kind == "local_cli") "cli" else "api"
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onPick(MemberKey(kind, agent.id)) }
                            .padding(vertical = 8.dp),
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(agent.name, style = MaterialTheme.typography.bodyMedium)
                            Text(
                                if (kind == "cli") {
                                    AppLang.bi(isEn, "CLI · Android 不可执行", "CLI · unavailable")
                                } else {
                                    "API · ${agent.model}"
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    HorizontalDivider(thickness = 0.5.dp)
                }
                Spacer(Modifier.height(10.dp))
                OutlinedButton(onClick = onAddAgent, modifier = Modifier.fillMaxWidth()) {
                    Text(AppLang.bi(isEn, "添加外部成员", "Add External Member"))
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(AppLang.bi(isEn, "取消", "Cancel"))
            }
        },
    )
}

@Composable
private fun ExternalAgentEditorDialog(
    editing: ExternalAgentRecord?,
    isEn: Boolean,
    onDismiss: () -> Unit,
    onSave: (ExternalAgentRecord) -> Unit,
    onDelete: (() -> Unit)?,
) {
    var kind by remember(editing?.id) { mutableStateOf(editing?.kind ?: "openai_api") }
    var name by remember(editing?.id) { mutableStateOf(editing?.name ?: "") }
    var baseUrl by remember(editing?.id) { mutableStateOf(editing?.baseUrl ?: "") }
    var apiKey by remember(editing?.id) { mutableStateOf(editing?.apiKey ?: "") }
    var model by remember(editing?.id) { mutableStateOf(editing?.model ?: "") }
    var presets by remember(editing?.id) {
        mutableStateOf((editing?.modelPresets ?: emptyList()).joinToString(", "))
    }
    var command by remember(editing?.id) { mutableStateOf(editing?.command ?: "") }
    var args by remember(editing?.id) {
        mutableStateOf((editing?.args ?: emptyList()).joinToString(" "))
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                AppLang.bi(
                    isEn,
                    if (editing == null) "添加外部成员" else "编辑外部成员",
                    if (editing == null) "Add External Member" else "Edit External Member",
                ),
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 560.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(
                        "openai_api" to AppLang.bi(isEn, "API 成员", "API"),
                        "local_cli" to AppLang.bi(isEn, "CLI 成员", "CLI"),
                    ).forEach { (value, label) ->
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(99.dp))
                                .background(
                                    if (kind == value) {
                                        MaterialTheme.colorScheme.primaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.surface
                                    },
                                )
                                .border(
                                    1.dp,
                                    if (kind == value) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.outline
                                    },
                                    RoundedCornerShape(99.dp),
                                )
                                .clickable { kind = value }
                                .padding(horizontal = 14.dp, vertical = 7.dp),
                        ) {
                            Text(label, style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(
                    value = name, onValueChange = { name = it },
                    label = { Text(AppLang.bi(isEn, "名称", "Name")) },
                    singleLine = true, modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                if (kind == "openai_api") {
                    OutlinedTextField(
                        value = baseUrl, onValueChange = { baseUrl = it },
                        label = {
                            Text(
                                AppLang.bi(
                                    isEn,
                                    "Base URL（如 https://…/v1 或局域网 http://…:3425/v1）",
                                    "Base URL",
                                ),
                            )
                        },
                        singleLine = true, modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = apiKey, onValueChange = { apiKey = it },
                        label = {
                            Text(
                                AppLang.bi(
                                    isEn,
                                    "API Key（只存本机，不同步、不进日志）",
                                    "API Key (device-local, never synced/logged)",
                                ),
                            )
                        },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = model, onValueChange = { model = it },
                        label = { Text(AppLang.bi(isEn, "默认模型", "Default model")) },
                        singleLine = true, modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    Text(
                        AppLang.bi(
                            isEn,
                            "Android 无本地 CLI 运行时：CLI 成员可保存配置与模型预设（随 Mac 同步的单聊/群聊记录可查看），但在本机派活会明示不可用，不会假装执行。",
                            "No local CLI runtime on Android; CLI members are shown unavailable.",
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = AtelierDanger,
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = command, onValueChange = { command = it },
                        label = { Text(AppLang.bi(isEn, "命令", "Command")) },
                        singleLine = true, modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = args, onValueChange = { args = it },
                        label = {
                            Text(
                                AppLang.bi(
                                    isEn,
                                    "参数（空格分隔，可含 {model} 占位）",
                                    "Args (space separated, {model} placeholder)",
                                ),
                            )
                        },
                        singleLine = true, modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = model, onValueChange = { model = it },
                        label = { Text(AppLang.bi(isEn, "配置模型", "Config model")) },
                        singleLine = true, modifier = Modifier.fillMaxWidth(),
                    )
                }
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = presets, onValueChange = { presets = it },
                    label = {
                        Text(
                            AppLang.bi(
                                isEn,
                                "模型预设（逗号分隔，模型选择器用）",
                                "Model presets (comma separated)",
                            ),
                        )
                    },
                    singleLine = true, modifier = Modifier.fillMaxWidth(),
                )
                if (onDelete != null) {
                    Spacer(Modifier.height(12.dp))
                    OutlinedButton(onClick = onDelete, modifier = Modifier.fillMaxWidth()) {
                        Text(
                            AppLang.bi(isEn, "删除该外部成员", "Delete member"),
                            color = AtelierDanger,
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = name.isNotBlank() &&
                    (kind != "openai_api" || baseUrl.isNotBlank()),
                onClick = {
                    onSave(
                        ExternalAgentRecord(
                            id = editing?.id
                                ?: UUID.randomUUID().toString().lowercase(),
                            kind = kind,
                            name = name.trim(),
                            baseUrl = baseUrl.trim(),
                            apiKey = apiKey.trim(),
                            model = model.trim(),
                            modelPresets = presets.split(",")
                                .map { it.trim() }.filter { it.isNotEmpty() },
                            command = command.trim(),
                            args = args.split(Regex("\\s+"))
                                .map { it.trim() }.filter { it.isNotEmpty() },
                            workdir = editing?.workdir,
                            createdAtMs = editing?.createdAtMs
                                ?: System.currentTimeMillis(),
                        ),
                    )
                },
            ) { Text(AppLang.bi(isEn, "保存", "Save")) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(AppLang.bi(isEn, "取消", "Cancel"))
            }
        },
    )
}

@Composable
private fun DirectChatPane(
    imeVisible: Boolean = false,
    snackbarHostState: SnackbarHostState,
    chat: DirectChatRecord,
    accounts: List<AccountRecord>,
    externalAgents: List<ExternalAgentRecord>,
    isEn: Boolean,
    onBack: () -> Unit,
    onDeleteChat: () -> Unit,
    onSend: (String, List<GroupChatAttachment>) -> Unit,
    onStop: () -> Unit,
    onDecideApproval: (String, String) -> Unit,
    onRetry: (String) -> Unit,
    onSetModel: (String?) -> Unit,
    onUpdateChat: (DirectChatRecord) -> Unit = {},
    onShowMessage: (String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var composer by remember(chat.id) { mutableStateOf("") }
    val pendingAttachments = remember(chat.id) { mutableStateListOf<GroupChatAttachment>() }
    var menuExpanded by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    var showModelPicker by remember { mutableStateOf(false) }
    var showIsolation by remember { mutableStateOf(false) }

    val agent = externalAgents.firstOrNull { it.id == chat.member.id }
    val account = accounts.firstOrNull { it.id == chat.member.id }
    val configured = if (chat.member.kind == "muse") account != null else agent != null
    val memberLabel = when (chat.member.kind) {
        "muse" -> account?.alias ?: AppLang.bi(isEn, "成员未在本机配置", "Unconfigured")
        else -> agent?.name ?: AppLang.bi(isEn, "成员未在本机配置", "Unconfigured")
    }
    val effective = resolveEffectiveModel(
        kind = chat.member.kind, chosen = chat.model,
        configModel = agent?.model, cliArgs = agent?.args ?: emptyList(),
    )
    val anyRunning = chat.messages.any {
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
    LaunchedEffect(chat.messages.size, chat.messages.lastOrNull()?.content?.length) {
        if (chat.messages.isNotEmpty()) {
            listState.animateScrollToItem(chat.messages.size - 1)
        }
    }
    ScrollToLatestOnIme(listState, chat.messages.size, imeVisible)

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            Surface(color = MaterialTheme.colorScheme.background, tonalElevation = 1.dp) {
                Column(modifier = Modifier.statusBarsPadding()) {
                    Row(
                        modifier = Modifier.fillMaxWidth().height(54.dp)
                            .padding(horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        IconButton(onClick = onBack, modifier = Modifier.size(36.dp)) {
                            Icon(
                                Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = "Back",
                            )
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                chat.title.ifBlank { memberLabel },
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                when {
                                    !configured -> AppLang.bi(
                                        isEn,
                                        "成员未在本机配置",
                                        "Member not configured here",
                                    )
                                    chat.member.kind == "cli" -> AppLang.bi(
                                        isEn,
                                        "CLI · Android 不可执行",
                                        "CLI · unavailable on Android",
                                    )
                                    else -> "${chat.member.kind.uppercase()} · ${effective.model}" +
                                        (isolationLabel(
                                            isEn, chat.syncToOtherDevices, chat.memoryIsolated,
                                        )?.let { " · $it" } ?: "")
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = if (configured) {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                } else {
                                    AtelierDanger
                                },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (anyRunning) {
                            IconButton(onClick = onStop) {
                                Icon(
                                    Icons.Default.Stop,
                                    contentDescription = AppLang.bi(isEn, "停止生成", "Stop"),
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
                                    text = {
                                        Text(
                                            AppLang.bi(
                                                isEn,
                                                "模型：${effective.model.ifBlank { "未配置" }}",
                                                "Model: ${effective.model}",
                                            ),
                                        )
                                    },
                                    onClick = {
                                        menuExpanded = false
                                        showModelPicker = true
                                    },
                                )
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            AppLang.bi(isEn, "对话隔离设置", "Chat isolation") +
                                                (isolationLabel(
                                                    isEn, chat.syncToOtherDevices,
                                                    chat.memoryIsolated,
                                                )?.let { " · $it" } ?: ""),
                                        )
                                    },
                                    onClick = {
                                        menuExpanded = false
                                        showIsolation = true
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text(AppLang.bi(isEn, "删除单聊", "Delete chat")) },
                                    onClick = {
                                        menuExpanded = false
                                        confirmDelete = true
                                    },
                                )
                            }
                        }
                    }
                    HorizontalDivider(thickness = 0.5.dp)
                }
            }
        },
        bottomBar = {
            Surface(color = MaterialTheme.colorScheme.background, tonalElevation = 2.dp) {
                Column(
                    modifier = Modifier
                        .navigationBarsPadding()
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                ) {
                    if (!configured) {
                        Text(
                            AppLang.bi(
                                isEn,
                                "成员未在本机配置：外部成员配置/API Key 不随同步下发，请先在单聊列表添加该成员后再发送。历史消息可正常查看。",
                                "Member not configured here; add the member first. History remains readable.",
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = AtelierDanger,
                            modifier = Modifier.padding(bottom = 6.dp),
                        )
                    }
                    if (chat.member.kind == "cli" && configured) {
                        Text(
                            AppLang.bi(
                                isEn,
                                "Android 不支持本地 CLI 成员执行，发送会明示失败；请改用 API 成员或在 Mac 上使用。",
                                "CLI members cannot run on Android.",
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = AtelierDanger,
                            modifier = Modifier.padding(bottom = 6.dp),
                        )
                    }
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(bottom = 6.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(99.dp))
                                .background(MaterialTheme.colorScheme.surface)
                                .border(
                                    1.dp, MaterialTheme.colorScheme.outline,
                                    RoundedCornerShape(99.dp),
                                )
                                .clickable { showModelPicker = true }
                                .padding(horizontal = 10.dp, vertical = 5.dp),
                        ) {
                            Text(
                                AppLang.bi(
                                    isEn,
                                    "模型：${effective.model.ifBlank { "未配置" }}" +
                                        if (!effective.selectable) "（不可选）" else "",
                                    "Model: ${effective.model}",
                                ),
                                style = MaterialTheme.typography.labelMedium,
                            )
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
                                                .background(
                                                    MaterialTheme.colorScheme.surfaceVariant,
                                                )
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
                                contentDescription = AppLang.bi(
                                    isEn, "添加附件", "Attach",
                                ),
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
                                        "发消息给 $memberLabel…",
                                        "Message $memberLabel…",
                                    ),
                                )
                            },
                            modifier = Modifier.weight(1f).heightIn(max = 120.dp),
                            maxLines = 5,
                        )
                        Spacer(Modifier.width(6.dp))
                        Button(
                            enabled = composer.isNotBlank() ||
                                pendingAttachments.isNotEmpty(),
                            onClick = {
                                val text = composer
                                val atts = pendingAttachments.toList()
                                composer = ""
                                pendingAttachments.clear()
                                onSend(text, atts)
                            },
                        ) {
                            Icon(
                                Icons.AutoMirrored.Filled.Send,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(Modifier.width(4.dp))
                            Text(AppLang.bi(isEn, "发送", "Send"))
                        }
                    }
                    Text(
                        AppLang.bi(
                            isEn,
                            "附件 ≤4 个、不限制大小（大文件可能耗时，官方页面自身上限除外）",
                            "Attachments: max 4, no size limit (large files may take a while; official page limits still apply)",
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
            }
        },
    ) { innerPadding ->
        if (chat.messages.isEmpty()) {
            Box(
                modifier = Modifier.fillMaxSize().padding(innerPadding),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    AppLang.bi(
                        isEn,
                        "发第一条消息开始单聊（上下文与群聊隔离）",
                        "Send the first message (context isolated from groups)",
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 32.dp),
                )
            }
        } else {
            LazyColumn(
                state = listState,
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
            ) {
                items(chat.messages, key = { it.id }) { msg ->
                    MessageBubble(
                        msg = msg,
                        isEn = isEn,
                        onDecideApproval = { decision ->
                            onDecideApproval(msg.id, decision)
                        },
                        onRetry = { onRetry(msg.id) },
                        onOpenSender = {},
                        onShowMessage = onShowMessage,
                    )
                }
            }
        }
    }

    if (showModelPicker) {
        ModelSelectorDialog(
            memberKind = chat.member.kind,
            memberLabel = memberLabel,
            chosenModel = chat.model,
            agent = agent,
            isEn = isEn,
            onDismiss = { showModelPicker = false },
            onPick = { model ->
                showModelPicker = false
                onSetModel(model)
            },
        )
    }
    if (showIsolation) {
        AlertDialog(
            onDismissRequest = { showIsolation = false },
            title = { Text(AppLang.bi(isEn, "对话隔离", "Chat isolation")) },
            text = {
                IsolationToggles(
                    isEn = isEn,
                    sync = chat.syncToOtherDevices,
                    isolated = chat.memoryIsolated,
                    onChange = { sync, isolated, deleteRemote ->
                        onUpdateChat(
                            applyDirectIsolation(chat, sync, isolated, deleteRemote),
                        )
                    },
                )
            },
            confirmButton = {
                TextButton(onClick = { showIsolation = false }) {
                    Text(AppLang.bi(isEn, "完成", "Done"))
                }
            },
        )
    }
    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text(AppLang.bi(isEn, "删除单聊", "Delete chat")) },
            text = {
                Text(
                    AppLang.bi(
                        isEn,
                        "确认删除「${chat.title}」及全部消息？删除将随同步以墓碑传播。",
                        "Delete this chat and all messages?",
                    ),
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    onDeleteChat()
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
