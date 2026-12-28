package org.museswitcher.android.ui

import android.widget.FrameLayout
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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Forward
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Backup
import androidx.compose.material.icons.filled.BarChart
import androidx.compose.material.icons.filled.Chat
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Science
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.DrawerState
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import org.museswitcher.android.R
import org.museswitcher.android.data.AccountRecord
import org.museswitcher.android.data.AccountRouting
import org.museswitcher.android.data.ReleaseUpdateInfo
import org.museswitcher.android.ui.theme.AtelierDanger
import org.museswitcher.android.ui.theme.AtelierOnline
import org.museswitcher.android.ui.theme.AtelierPrimaryLight
import org.museswitcher.android.ui.theme.AtelierWarn

@Composable
fun MainScreen(
    drawerState: DrawerState,
    snackbarHostState: SnackbarHostState,
    accounts: List<AccountRecord>,
    syncedLoginAccountIds: Set<String> = emptySet(),
    activeAccountId: String?,
    pageProgress: Int,
    multiProfileSupported: Boolean,
    systemWebViewVersion: String,
    isEn: Boolean,
    updateInfo: ReleaseUpdateInfo?,
    webViewContainer: FrameLayout,
    onOpenDrawer: () -> Unit,
    onSelectAccount: (AccountRecord) -> Unit,
    onAddAccount: () -> Unit,
    onEditAccount: (AccountRecord) -> Unit,
    onTogglePin: (AccountRecord) -> Unit,
    onDeleteAccount: (AccountRecord) -> Unit,
    onSwitchBestQuota: () -> Unit,
    onContinueHandoff: () -> Unit,
    onOpenQuickPrompts: () -> Unit,
    onOpenUpdateDialog: () -> Unit,
    onReload: () -> Unit,
    onGoHome: () -> Unit,
    onNewChat: () -> Unit = {},
    onOpenSettings: () -> Unit,
    onQuickImportBackup: () -> Unit,
    onProtocolSelfTest: () -> Unit,
    onOpenGroups: () -> Unit = {},
    onOpenDirect: () -> Unit = {},
    onOpenQuota: () -> Unit = {},
    onOpenMemoryBackup: () -> Unit = {},
    onOpenRemote: () -> Unit = {},
) {
    val sortedAccounts = accounts.sortedWith(
        compareByDescending<AccountRecord> { it.pinned }.thenBy { it.createdAtMs }
    )
    val activeAccount = sortedAccounts.firstOrNull { it.id == activeAccountId }
    var moreMenuExpanded by remember { mutableStateOf(false) }

    ModalNavigationDrawer(
        drawerState = drawerState,
        gesturesEnabled = drawerState.isOpen,
        drawerContent = {
            ModalDrawerSheet(
                drawerContainerColor = MaterialTheme.colorScheme.background,
                modifier = Modifier.width(304.dp),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .statusBarsPadding()
                        .navigationBarsPadding()
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column {
                            Text(
                                text = "MuseMux",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                            )
                            Text(
                                text = AppLang.bi(
                                    isEn,
                                    "${accounts.size} 个隔离账号",
                                    "${accounts.size} isolated containers",
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        IconButton(onClick = onOpenSettings) {
                            Icon(
                                Icons.Default.Settings,
                                contentDescription = AppLang.bi(isEn, "设置", "Settings"),
                            )
                        }
                    }

                    if (updateInfo?.hasUpdate == true) {
                        Spacer(Modifier.height(8.dp))
                        Surface(
                            color = MaterialTheme.colorScheme.primaryContainer,
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onOpenUpdateDialog() },
                        ) {
                            Text(
                                text = AppLang.bi(
                                    isEn,
                                    "新版本 ${updateInfo.tagName} 可用 · 点击更新",
                                    "Update ${updateInfo.tagName} available · Tap to install",
                                ),
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                            )
                        }
                    }

                    Spacer(Modifier.height(10.dp))

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Button(onClick = onAddAccount, modifier = Modifier.weight(1f)) {
                            Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(AppLang.bi(isEn, "新增账号", "Add"))
                        }
                        OutlinedButton(onClick = onQuickImportBackup) {
                            Icon(Icons.Default.CloudDownload, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(AppLang.bi(isEn, "导入", "Import"))
                        }
                    }

                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(onClick = onOpenGroups, modifier = Modifier.fillMaxWidth()) {
                        Icon(Icons.Default.Groups, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(AppLang.bi(isEn, "群聊派活", "Group Dispatch"))
                    }

                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(onClick = onOpenDirect, modifier = Modifier.fillMaxWidth()) {
                        Icon(Icons.Default.Chat, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(AppLang.bi(isEn, "单聊（Muse / API / CLI）", "Direct Chat"))
                    }

                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(onClick = onOpenQuota, modifier = Modifier.fillMaxWidth()) {
                        Icon(Icons.Default.BarChart, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(AppLang.bi(isEn, "额度看板", "Quota Dashboard"))
                    }

                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(onClick = onOpenRemote, modifier = Modifier.fillMaxWidth()) {
                        Icon(Icons.Default.Computer, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(AppLang.bi(isEn, "返回远程主机模式（Mac 账号）", "Back to remote host (Mac accounts)"))
                    }

                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(onClick = onOpenMemoryBackup, modifier = Modifier.fillMaxWidth()) {
                        Icon(Icons.Default.Backup, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(AppLang.bi(isEn, "记忆备份", "Memory Backup"))
                    }

                    Spacer(Modifier.height(12.dp))
                    HorizontalDivider()
                    Spacer(Modifier.height(8.dp))

                    LazyColumn(
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.weight(1f),
                    ) {
                        items(sortedAccounts, key = { it.id }) { acc ->
                            DrawerAccountCard(
                                account = acc,
                                isSyncedLogin = acc.id in syncedLoginAccountIds,
                                isActive = acc.id == activeAccountId,
                                isEn = isEn,
                                onSelect = { onSelectAccount(acc) },
                                onEdit = { onEditAccount(acc) },
                                onTogglePin = { onTogglePin(acc) },
                                onDelete = { onDeleteAccount(acc) },
                            )
                        }
                    }
                }
            }
        },
    ) {
        Scaffold(
            snackbarHost = { SnackbarHost(snackbarHostState) },
            containerColor = MaterialTheme.colorScheme.background,
            topBar = {
                Surface(
                    color = MaterialTheme.colorScheme.background,
                    tonalElevation = 1.dp,
                ) {
                    Column(modifier = Modifier.statusBarsPadding()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(54.dp)
                                .padding(horizontal = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            IconButton(
                                onClick = onOpenDrawer,
                                modifier = Modifier.size(36.dp),
                            ) {
                                Icon(
                                    Icons.Default.Menu,
                                    contentDescription = AppLang.bi(isEn, "账号列表", "Accounts"),
                                )
                            }

                            Box(
                                modifier = Modifier
                                    .size(30.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(MaterialTheme.colorScheme.surface)
                                    .border(0.5.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(8.dp))
                                    .clickable { onOpenDrawer() },
                                contentAlignment = Alignment.Center,
                            ) {
                                Image(
                                    painter = painterResource(id = R.mipmap.ic_launcher_foreground),
                                    contentDescription = "MuseMux",
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .graphicsLayer(scaleX = 1.0f, scaleY = 1.0f),
                                )
                            }
                            Spacer(Modifier.width(7.dp))

                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .clickable { onOpenDrawer() },
                            ) {
                                Text(
                                    text = "MuseMux",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (activeAccount != null) {
                                    val sub = buildAccountSubtitle(activeAccount, isEn)
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                                    ) {
                                        Row(
                                            modifier = Modifier
                                                .widthIn(max = if (sub.isNotEmpty()) 116.dp else 190.dp)
                                                .clip(RoundedCornerShape(99.dp))
                                                .background(MaterialTheme.colorScheme.primaryContainer)
                                                .padding(horizontal = 6.dp, vertical = 1.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Box(
                                                modifier = Modifier
                                                    .size(5.5.dp)
                                                    .clip(CircleShape)
                                                    .background(statusDotColor(activeAccount))
                                            )
                                            Spacer(Modifier.width(4.dp))
                                            Text(
                                                text = activeAccount.alias,
                                                style = MaterialTheme.typography.labelSmall,
                                                fontWeight = FontWeight.SemiBold,
                                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                        if (sub.isNotEmpty()) {
                                            Text(
                                                text = sub,
                                                modifier = Modifier.weight(1f, fill = false),
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                }
                            }

                            if (sortedAccounts.size >= 2) {
                                IconButton(
                                    onClick = onSwitchBestQuota,
                                    modifier = Modifier.size(34.dp),
                                ) {
                                    Icon(
                                        Icons.Default.Bolt,
                                        contentDescription = AppLang.bi(isEn, "最充裕号", "Best Quota"),
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(20.dp),
                                    )
                                }
                            }
                            if (activeAccount != null) {
                                IconButton(
                                    onClick = onOpenQuickPrompts,
                                    modifier = Modifier.size(34.dp),
                                ) {
                                    Icon(
                                        Icons.Default.AutoAwesome,
                                        contentDescription = AppLang.bi(isEn, "快捷指令", "Quick Prompts"),
                                        modifier = Modifier.size(19.dp),
                                    )
                                }
                            }
                            IconButton(
                                onClick = onOpenGroups,
                                modifier = Modifier.size(34.dp),
                            ) {
                                Icon(
                                    Icons.Default.Groups,
                                    contentDescription = AppLang.bi(isEn, "群聊派活", "Group Dispatch"),
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(20.dp),
                                )
                            }
                            Box {
                                IconButton(
                                    onClick = { moreMenuExpanded = true },
                                    modifier = Modifier.size(34.dp),
                                ) {
                                    Icon(
                                        Icons.Default.MoreVert,
                                        contentDescription = AppLang.bi(isEn, "更多", "More"),
                                        modifier = Modifier.size(20.dp),
                                    )
                                }
                                DropdownMenu(
                                    expanded = moreMenuExpanded,
                                    onDismissRequest = { moreMenuExpanded = false },
                                ) {
                                    if (sortedAccounts.size >= 2 && activeAccount != null) {
                                        DropdownMenuItem(
                                            leadingIcon = {
                                                Icon(Icons.AutoMirrored.Filled.Forward, contentDescription = null, modifier = Modifier.size(18.dp))
                                            },
                                            text = { Text(AppLang.bi(isEn, "跨号续聊（Continue）", "Continue on Best Account")) },
                                            onClick = {
                                                moreMenuExpanded = false
                                                onContinueHandoff()
                                            },
                                        )
                                    }
                                    if (activeAccount != null) {
                                        DropdownMenuItem(
                                            leadingIcon = {
                                                Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                                            },
                                            text = { Text(AppLang.bi(isEn, "新建会话", "New chat")) },
                                            onClick = {
                                                moreMenuExpanded = false
                                                onNewChat()
                                            },
                                        )
                                    }
                                    DropdownMenuItem(
                                        leadingIcon = {
                                            Icon(Icons.Default.Home, contentDescription = null, modifier = Modifier.size(18.dp))
                                        },
                                        text = { Text(AppLang.bi(isEn, "返回 muse.ai 主页", "Muse Home")) },
                                        onClick = {
                                            moreMenuExpanded = false
                                            onGoHome()
                                        },
                                    )
                                    DropdownMenuItem(
                                        leadingIcon = {
                                            Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                                        },
                                        text = { Text(AppLang.bi(isEn, "刷新当前页面", "Reload Page")) },
                                        onClick = {
                                            moreMenuExpanded = false
                                            onReload()
                                        },
                                    )
                                    if (activeAccount != null) {
                                        DropdownMenuItem(
                                            leadingIcon = {
                                                Icon(Icons.Default.Science, contentDescription = null, modifier = Modifier.size(18.dp))
                                            },
                                            text = { Text(AppLang.bi(isEn, "协议群聊自测（当前账号）", "Protocol Self-Test (Current Account)")) },
                                            onClick = {
                                                moreMenuExpanded = false
                                                onProtocolSelfTest()
                                            },
                                        )
                                    }
                                    DropdownMenuItem(
                                        leadingIcon = {
                                            Icon(Icons.Default.Backup, contentDescription = null, modifier = Modifier.size(18.dp))
                                        },
                                        text = { Text(AppLang.bi(isEn, "记忆备份", "Memory Backup")) },
                                        onClick = {
                                            moreMenuExpanded = false
                                            onOpenMemoryBackup()
                                        },
                                    )
                                    DropdownMenuItem(
                                        leadingIcon = {
                                            Icon(Icons.Default.Settings, contentDescription = null, modifier = Modifier.size(18.dp))
                                        },
                                        text = { Text(AppLang.bi(isEn, "设置与跨端同步", "Settings & Sync")) },
                                        onClick = {
                                            moreMenuExpanded = false
                                            onOpenSettings()
                                        },
                                    )
                                }
                            }
                        }

                        if (pageProgress in 1..99) {
                            LinearProgressIndicator(
                                progress = { pageProgress / 100f },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(2.dp),
                            )
                        } else {
                            HorizontalDivider(thickness = 0.5.dp)
                        }

                        if (!multiProfileSupported) {
                            Surface(
                                color = AtelierWarn.copy(alpha = 0.14f),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    text = AppLang.bi(
                                        isEn,
                                        "系统 WebView 版本偏旧（$systemWebViewVersion），已启用 Cookie 快照隔离模式；建议升级「Android System WebView」至 119+ 以获得完整网页排版与原生多容器秒切。",
                                        "Legacy WebView ($systemWebViewVersion) detected; using Cookie snapshot fallback. Update Android System WebView to 119+ for native multi-profile isolation.",
                                    ),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = AtelierWarn,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                )
                            }
                        }
                    }
                }
            },
            bottomBar = {
                if (sortedAccounts.size >= 2) {
                    Surface(
                        color = MaterialTheme.colorScheme.background,
                        tonalElevation = 2.dp,
                    ) {
                        Column(modifier = Modifier.navigationBarsPadding()) {
                            HorizontalDivider(thickness = 0.5.dp)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState())
                                    .padding(horizontal = 10.dp, vertical = 7.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                sortedAccounts.forEach { acc ->
                                    val selected = acc.id == activeAccountId
                                    val bg = if (selected) {
                                        MaterialTheme.colorScheme.primaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.surface
                                    }
                                    val borderCol = if (selected) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.outline
                                    }
                                    Row(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(99.dp))
                                            .background(bg)
                                            .border(1.dp, borderCol, RoundedCornerShape(99.dp))
                                            .clickable { onSelectAccount(acc) }
                                            .padding(horizontal = 10.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .size(7.dp)
                                                .clip(CircleShape)
                                                .background(statusDotColor(acc))
                                        )
                                        Spacer(Modifier.width(6.dp))
                                        Text(
                                            text = acc.alias + if (
                                                acc.id in syncedLoginAccountIds
                                            ) {
                                                AppLang.bi(isEn, " · 同步", " · synced")
                                            } else {
                                                ""
                                            },
                                            style = MaterialTheme.typography.labelMedium,
                                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                            color = if (selected) {
                                                MaterialTheme.colorScheme.onPrimaryContainer
                                            } else {
                                                MaterialTheme.colorScheme.onSurface
                                            },
                                            maxLines = 1,
                                        )
                                        AccountRouting.remainingQuotaPercent(acc)?.let { rem ->
                                            Spacer(Modifier.width(5.dp))
                                            Text(
                                                text = "$rem%",
                                                style = MaterialTheme.typography.labelSmall,
                                                fontWeight = FontWeight.SemiBold,
                                                color = when {
                                                    rem <= 15 -> AtelierDanger
                                                    rem >= 60 -> AtelierOnline
                                                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                                                },
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            },
        ) { innerPadding ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
            ) {
                if (activeAccount == null) {
                    EmptyAccountsView(
                        isEn = isEn,
                        onAddAccount = onAddAccount,
                        onImportBackup = onQuickImportBackup,
                        onOpenRemote = onOpenRemote,
                    )
                } else {
                    AndroidView(
                        factory = {
                            (webViewContainer.parent as? android.view.ViewGroup)?.removeView(webViewContainer)
                            webViewContainer
                        },
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }
    }
}

@Composable
private fun DrawerAccountCard(
    account: AccountRecord,
    isSyncedLogin: Boolean = false,
    isActive: Boolean,
    isEn: Boolean,
    onSelect: () -> Unit,
    onEdit: () -> Unit,
    onTogglePin: () -> Unit,
    onDelete: () -> Unit,
) {
    val bg = if (isActive) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f) else MaterialTheme.colorScheme.surface
    val border = if (isActive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(bg)
            .border(1.dp, border, RoundedCornerShape(12.dp))
            .clickable { onSelect() }
            .padding(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            AccountAvatar(
                alias = account.alias,
                colorHex = account.avatarColor,
                statusColor = statusDotColor(account),
                sizeDp = 34,
            )
            Spacer(Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = account.alias,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val baseSub = buildAccountSubtitle(account, isEn)
                    .ifEmpty { account.email ?: AppLang.bi(isEn, "点击进入登录", "Tap to sign in") }
                val sub = if (isSyncedLogin) {
                    AppLang.bi(isEn, "同步登录 · ", "Synced login · ") + baseSub
                } else {
                    baseSub
                }
                Text(
                    text = sub,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        if (isActive) {
            Spacer(Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = onTogglePin, modifier = Modifier.size(32.dp)) {
                    Icon(
                        Icons.Default.PushPin,
                        contentDescription = AppLang.bi(isEn, "置顶", "Pin"),
                        tint = if (account.pinned) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp),
                    )
                }
                IconButton(onClick = onEdit, modifier = Modifier.size(32.dp)) {
                    Icon(
                        Icons.Default.Edit,
                        contentDescription = AppLang.bi(isEn, "编辑", "Edit"),
                        modifier = Modifier.size(16.dp),
                    )
                }
                IconButton(onClick = onDelete, modifier = Modifier.size(32.dp)) {
                    Icon(
                        Icons.Default.Delete,
                        contentDescription = AppLang.bi(isEn, "删除", "Delete"),
                        tint = AtelierDanger,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun AccountAvatar(
    alias: String,
    colorHex: String,
    statusColor: Color,
    sizeDp: Int,
) {
    val bgColor = try {
        Color(android.graphics.Color.parseColor(colorHex))
    } catch (_: Exception) {
        AtelierPrimaryLight
    }
    Box(modifier = Modifier.size(sizeDp.dp)) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .clip(RoundedCornerShape(9.dp))
                .background(bgColor),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = alias.trim().take(1).uppercase().ifEmpty { "M" },
                color = Color.White,
                fontWeight = FontWeight.Bold,
                style = MaterialTheme.typography.labelLarge,
            )
        }
        Box(
            modifier = Modifier
                .size(9.dp)
                .align(Alignment.BottomEnd)
                .clip(CircleShape)
                .background(statusColor)
                .border(1.5.dp, MaterialTheme.colorScheme.surface, CircleShape),
        )
    }
}

@Composable
private fun EmptyAccountsView(
    isEn: Boolean,
    onAddAccount: () -> Unit,
    onImportBackup: () -> Unit,
    onOpenRemote: () -> Unit = {},
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(28.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = "MuseMux for Android",
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = AppLang.bi(
                isEn,
                "这是本机登录模式：多个 Muse 账号在本机隔离登录、互不串号，数据只存手机。" +
                    "想直接用 Mac 上的账号（不用逐个登录），返回远程主机模式绑定 Mac 即可。",
                "This is local login mode: accounts sign in isolated on this phone and data stays here. " +
                    "To use the Mac's accounts directly (no per-account login), go back to remote-host mode and pair your Mac.",
            ),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = AppLang.bi(
                isEn,
                "已有桌面端账号？导入 .musebackup 加密备份即可迁移，导入时需输入备份口令，登录态只存本机。",
                "Already set up on desktop? Import an encrypted .musebackup to migrate — " +
                    "your backup passphrase is required and sessions stay on this device.",
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(20.dp))
        Button(onClick = onAddAccount, modifier = Modifier.fillMaxWidth()) {
            Icon(Icons.Default.Add, contentDescription = null)
            Spacer(Modifier.width(6.dp))
            Text(AppLang.bi(isEn, "新建第一个 Muse 账号", "Add First Muse Account"))
        }
        Spacer(Modifier.height(10.dp))
        OutlinedButton(onClick = onImportBackup, modifier = Modifier.fillMaxWidth()) {
            Icon(Icons.Default.CloudDownload, contentDescription = null)
            Spacer(Modifier.width(6.dp))
            Text(AppLang.bi(isEn, "导入桌面端 .musebackup 加密备份", "Import Desktop .musebackup"))
        }
        Spacer(Modifier.height(10.dp))
        TextButton(onClick = onOpenRemote, modifier = Modifier.fillMaxWidth()) {
            Icon(Icons.Default.Computer, contentDescription = null, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text(AppLang.bi(isEn, "返回远程主机模式（绑定 Mac，用电脑上的账号）", "Back to remote host (pair Mac)"))
        }
    }
}

private fun statusDotColor(acc: AccountRecord): Color = when {
    acc.authState == "logged_out" -> AtelierDanger
    acc.botState == "needs_auth" -> AtelierWarn
    acc.botState == "working" -> AtelierPrimaryLight
    acc.authState == "ok" || acc.authState == "authenticated" -> AtelierOnline
    else -> Color(0xFF94A3B8)
}

private fun buildAccountSubtitle(acc: AccountRecord, isEn: Boolean): String {
    val parts = mutableListOf<String>()
    if (acc.authState == "logged_out") {
        parts.add(AppLang.bi(isEn, "需登录", "Sign in"))
    } else if (acc.botState == "needs_auth") {
        parts.add(AppLang.bi(isEn, "待批准权限", "Approval needed"))
    } else if (acc.botState == "working") {
        parts.add(AppLang.bi(isEn, "回复中…", "Replying…"))
    }
    AccountRouting.remainingQuotaPercent(acc)?.let {
        parts.add(AppLang.bi(isEn, "剩余 $it%", "$it% left"))
    }
    if (parts.isEmpty() && !acc.email.isNullOrBlank()) {
        parts.add(acc.email)
    }
    return parts.joinToString(" · ")
}
