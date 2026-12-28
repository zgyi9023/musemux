package org.museswitcher.android.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/** Short label for chat lists: 仅本机·已隔离 / 已隔离 / null. */
fun isolationLabel(isEn: Boolean, sync: Boolean, isolated: Boolean): String? = when {
    !sync -> AppLang.bi(isEn, "仅本机", "Local only") +
        if (isolated) AppLang.bi(isEn, "·已隔离", "·Isolated") else ""
    isolated -> AppLang.bi(isEn, "已隔离", "Isolated")
    else -> null
}

/**
 * 1.13.8 two independent per-chat switches with the platform-memory
 * boundary stated inline. Turning sync off asks keep-vs-delete for
 * the other device's existing copy (default keep).
 */
@Composable
fun IsolationToggles(
    isEn: Boolean,
    sync: Boolean,
    isolated: Boolean,
    onChange: (sync: Boolean?, isolated: Boolean?, deleteRemoteCopy: Boolean?) -> Unit,
) {
    var confirmSyncOff by remember { mutableStateOf(false) }
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(AppLang.bi(isEn, "同步到其他设备", "Sync to other devices"))
                Text(
                    AppLang.bi(
                        isEn,
                        "关=仅本机：另一端不可见，不进跨端快照/记忆备份同步，历史保留本机",
                        "Off = local only: invisible on the other device, excluded from cross-device snapshots and memory-backup sync; history stays here",
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(
                checked = sync,
                onCheckedChange = { v ->
                    if (!v) confirmSyncOff = true else onChange(true, null, null)
                },
            )
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(AppLang.bi(isEn, "记忆隔离", "Memory isolation"))
                Text(
                    AppLang.bi(
                        isEn,
                        "开=不注入共享上下文/简报/技能，独立协议会话；关同步时自动开启，可手动关",
                        "On = no shared context/brief/skills injected, separate protocol session; auto-on when sync is off, may be turned off",
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(
                checked = isolated,
                onCheckedChange = { v -> onChange(null, v, null) },
            )
        }
        Spacer(Modifier.height(4.dp))
        Text(
            AppLang.bi(
                isEn,
                "边界：Mux 层隔离保证不跨设备同步、不串上下文；但消息发给成员 Muse 账号后，平台账号自身记忆是否学习由平台决定，Mux 无法保证账号记忆零污染——如需强隔离建议用专用账号。",
                "Boundary: Mux-level isolation guarantees no cross-device sync and no cross-chat context mixing; once a message reaches a member Muse account, whether the platform account learns from it is up to the platform — Mux cannot guarantee zero account-memory pollution. Use a dedicated account for strong isolation.",
            ),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    if (confirmSyncOff) {
        AlertDialog(
            onDismissRequest = { confirmSyncOff = false },
            title = { Text(AppLang.bi(isEn, "设为仅本机？", "Make local-only?")) },
            text = {
                Text(
                    AppLang.bi(
                        isEn,
                        "本对话只存在本机，另一端不可见；历史保留本机，记忆隔离自动开启（可手动关）。另一端已同步的副本默认保留、不再更新；也可以选择下次同步时删除另一端副本。",
                        "This chat will exist only on this device and be invisible on the other device; history stays here and memory isolation turns on automatically (you may turn it off). The other device's existing copy is kept by default and no longer updated, or you can delete it on the next sync.",
                    ),
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmSyncOff = false
                    onChange(false, null, false)
                }) { Text(AppLang.bi(isEn, "仅本机·保留另一端副本", "Local only · keep other copy")) }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = {
                        confirmSyncOff = false
                        onChange(false, null, true)
                    }) { Text(AppLang.bi(isEn, "删除另一端副本", "Delete other copy")) }
                    TextButton(onClick = { confirmSyncOff = false }) {
                        Text(AppLang.bi(isEn, "取消", "Cancel"))
                    }
                }
            },
        )
    }
}
