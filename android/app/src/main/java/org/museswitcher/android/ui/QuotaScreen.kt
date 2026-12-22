package org.museswitcher.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import org.museswitcher.android.data.AccountRecord
import org.museswitcher.android.data.quotaStaleness
import org.museswitcher.android.data.quotaUsedPercent
import org.museswitcher.android.data.shouldAvoidQuota
import org.museswitcher.android.ui.theme.AtelierDanger
import org.museswitcher.android.ui.theme.AtelierOnline
import org.museswitcher.android.ui.theme.AtelierWarn

/**
 * P1 quota dashboard: every account on one screen (weekly used %,
 * reset text, plan, extra quota), avoid-threshold marking, and
 * staleness called out explicitly instead of presenting old data
 * as current.
 */
@Composable
fun QuotaScreen(
    snackbarHostState: SnackbarHostState,
    accounts: List<AccountRecord>,
    quotaAvoidThresholdPercent: Int,
    isEn: Boolean,
    onBack: () -> Unit,
    onOpenAccount: (AccountRecord) -> Unit,
) {
    val nowMs = System.currentTimeMillis()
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
                                AppLang.bi(isEn, "额度看板", "Quota Dashboard"),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                            )
                            Text(
                                AppLang.bi(
                                    isEn,
                                    "${accounts.size} 个账号一屏 · 已用 ≥${quotaAvoidThresholdPercent}% 派活避开",
                                    "${accounts.size} accounts · avoid at >=${quotaAvoidThresholdPercent}% used",
                                ),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    HorizontalDivider(thickness = 0.5.dp)
                }
            }
        },
    ) { innerPadding ->
        if (accounts.isEmpty()) {
            Box(
                modifier = Modifier.fillMaxSize().padding(innerPadding),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    AppLang.bi(isEn, "暂无账号", "No accounts"),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            LazyColumn(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .padding(horizontal = 14.dp, vertical = 10.dp),
            ) {
                items(accounts, key = { it.id }) { acc ->
                    QuotaCard(
                        account = acc,
                        threshold = quotaAvoidThresholdPercent,
                        nowMs = nowMs,
                        isEn = isEn,
                        onClick = { onOpenAccount(acc) },
                    )
                }
            }
        }
    }
}

@Composable
private fun QuotaCard(
    account: AccountRecord,
    threshold: Int,
    nowMs: Long,
    isEn: Boolean,
    onClick: () -> Unit,
) {
    val quota = account.quota
    val used = quotaUsedPercent(quota)
    val avoid = shouldAvoidQuota(account, threshold)
    val depleted = used != null && used >= 100
    val staleness = quotaStaleness(quota?.updatedAtMs ?: 0L, nowMs)
    val barColor = when {
        depleted || avoid -> AtelierDanger
        used != null && used >= 70 -> AtelierWarn
        else -> AtelierOnline
    }
    Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier
            .fillMaxWidth()
            .border(0.5.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(12.dp)),
        onClick = onClick,
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    account.alias,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f),
                )
                if (depleted) {
                    QuotaBadge(AppLang.bi(isEn, "额度耗尽", "Depleted"), AtelierDanger)
                } else if (avoid) {
                    QuotaBadge(
                        AppLang.bi(isEn, "派活避开（≥$threshold%）", "Avoid dispatch"),
                        AtelierDanger,
                    )
                }
                if (account.authState == "logged_out" || account.botState == "needs_auth") {
                    Spacer(Modifier.size(6.dp))
                    QuotaBadge(AppLang.bi(isEn, "待登录", "Needs login"), AtelierWarn)
                }
            }
            Spacer(Modifier.height(6.dp))
            if (used == null) {
                Text(
                    AppLang.bi(
                        isEn,
                        "额度未知（打开账号页刷新后显示）",
                        "Quota unknown (open the account to refresh)",
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(8.dp)
                            .clip(RoundedCornerShape(99.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant),
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(used / 100f)
                                .height(8.dp)
                                .clip(RoundedCornerShape(99.dp))
                                .background(barColor),
                        )
                    }
                    Spacer(Modifier.size(8.dp))
                    Text(
                        AppLang.bi(isEn, "已用 $used%", "$used% used"),
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.SemiBold,
                        color = barColor,
                    )
                }
            }
            val detailLines = mutableListOf<String>()
            quota?.planName?.takeIf { it.isNotBlank() }?.let {
                detailLines += AppLang.bi(isEn, "套餐：$it", "Plan: $it")
            }
            quota?.resetText?.takeIf { it.isNotBlank() }?.let {
                detailLines += AppLang.bi(isEn, "重置：$it", "Reset: $it")
            }
            quota?.extraRemainingPercent?.let {
                detailLines += AppLang.bi(isEn, "额外额度剩余 $it%", "Extra remaining $it%")
            }
            if (detailLines.isNotEmpty()) {
                Spacer(Modifier.height(4.dp))
                Text(
                    detailLines.joinToString(" · "),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(2.dp))
            Text(
                staleness.label,
                style = MaterialTheme.typography.labelSmall,
                color = when (staleness.level) {
                    "very_stale" -> AtelierDanger
                    "stale", "unknown" -> AtelierWarn
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
        }
    }
}

@Composable
private fun QuotaBadge(text: String, color: androidx.compose.ui.graphics.Color) {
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
