package com.aistudio.proxyhelper.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.OpenInBrowser
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.aistudio.proxyhelper.data.AccountSummary
import com.aistudio.proxyhelper.data.ErrorCodeRules
import com.aistudio.proxyhelper.data.ErrorKind
import com.aistudio.proxyhelper.data.ModelDailyQuotaDetail
import com.aistudio.proxyhelper.data.ProxyHealthState
import com.aistudio.proxyhelper.data.QuotaPolicyResolver
import com.aistudio.proxyhelper.data.QuotaPolicySnapshot
import com.aistudio.proxyhelper.data.RecentRequest
import com.aistudio.proxyhelper.data.ServiceStatus
import com.aistudio.proxyhelper.data.TavernRecordsAvailability
import com.aistudio.proxyhelper.overlay.OverlayState
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val FALLBACK_DISPLAY_MODELS = listOf(
    "gemini-4-hydrogen",
    "gemini-4-argon",
    "gemini-4-neon",
    "gemini-3.8-flash",
    "gemini-3.7-flash",
    "gemini-3.5-flash-lite",
    "gemini-3.1-pro-preview",
    "gemini-3.6-flash",
    "gemini-3.5-flash",
    "gemini-3.1-flash-image",
    "gemini-3-pro-image",
    "gemma-4-31b-it",
    "veo-3.1-generate-preview",
    "gemini-omni-1.1-flash"
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AccountsScreen(
    uiState: MainUiState,
    onSetUsageRecording: (Boolean) -> Unit,
    onRefreshQuota: () -> Unit,
    onSetQuotaAccountsExpanded: (Set<String>, Boolean) -> Unit,
    onOpenConsole: () -> Unit,
    onActivateAccount: (String) -> Unit,
    onToggleAccount: (String, Boolean?) -> Unit,
    /** 批量启用 / 停用全部账号；参数为 true 时全部启用 */
    onToggleAllAccounts: (Boolean) -> Unit,
    onDetectAccount: (String) -> Unit,
    onForceNextAccount: () -> Unit,
    onDeleteAccount: (String) -> Unit,
    onGoToImport: () -> Unit
) {
    var pendingDeleteAccount by remember { mutableStateOf<AccountSummary?>(null) }
    val policy = uiState.service.quotaPolicy ?: remember { QuotaPolicyResolver.builtInDefaultPolicy() }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        TavernRecentRecords(uiState.service, uiState.savingUsageRecording, onSetUsageRecording)

        val lastFinding = uiState.lastError
        val lastFindingAt = uiState.lastErrorAt
        if (lastFinding != null && lastFindingAt != null && lastFindingAt > 0L) {
            Text(
                text = ErrorCodeRules.formatSummaryLine(lastFinding, lastFindingAt),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        // ── 1. 实时额度检测与管理台同步总览 ──
        QuotaDetectionOverviewCard(
            uiState = uiState,
            policy = policy,
            onRefreshQuota = onRefreshQuota,
            onForceNextAccount = onForceNextAccount,
            onOpenConsole = onOpenConsole,
            onToggleAllAccounts = onToggleAllAccounts,
            onGoToImport = onGoToImport
        )

        // ── 2. 已导入账号：可用模型与今日实时配额明细 ──
        AccountsQuotaSectionCard(
            uiState = uiState,
            policy = policy,
            onSetQuotaAccountsExpanded = onSetQuotaAccountsExpanded,
            onActivateAccount = onActivateAccount,
            onToggleAccount = onToggleAccount,
            onDetectAccount = onDetectAccount,
            onRequestDeleteAccount = { pendingDeleteAccount = it },
            onGoToImport = onGoToImport
        )

        // ── 3. 每日额度对照表（与 AI Studio Proxy 管理平台同步）──
        DailyQuotaTableCard(
            uiState = uiState,
            policy = policy
        )

        Spacer(modifier = Modifier.height(8.dp))
    }

    pendingDeleteAccount?.let { acc ->
        val label = acc.email ?: acc.name
        AlertDialog(
            onDismissRequest = { pendingDeleteAccount = null },
            title = { Text("确认删除账号") },
            text = {
                Text("确定要删除账号「$label」(u/${acc.authUser}) 吗？此操作会从本地反代凭据库中移除，不可撤销。")
            },
            confirmButton = {
                Button(
                    onClick = {
                        pendingDeleteAccount = null
                        onDeleteAccount(acc.id)
                    }
                ) {
                    Text("确认删除")
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDeleteAccount = null }) {
                    Text("取消")
                }
            }
        )
    }
}

@Composable
private fun TavernRecentRecords(
    service: ServiceStatus,
    saving: Boolean,
    onSetUsageRecording: (Boolean) -> Unit
) {
    val records = service.tavernRecentRequests
    val recordingEnabled = service.usageRecordingEnabled == true
    val canToggle = service.online && service.usageRecordingEnabled != null && !saving
    val message = when {
        service.health == ProxyHealthState.CONFIRMED_OFFLINE -> "反代未运行。启动后可查看用量记录。"
        service.tavernRecordsAvailability == TavernRecordsAvailability.UNAUTHORIZED ->
            "无法读取用量记录。请检查 Web 管理密码。"
        service.tavernRecordsAvailability == TavernRecordsAvailability.UNSUPPORTED ->
            "如需启用，请在「反代」页停止反代，再在「维护与修复」中点击「更新并重新编译修复」。"
        service.tavernRecordsAvailability == TavernRecordsAvailability.UNAVAILABLE -> "暂无法读取用量记录"
        records.isEmpty() -> "暂无用量记录"
        else -> null
    }
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "最近记录",
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold
                )
                Row(
                    modifier = Modifier
                        .weight(1.35f)
                        .toggleable(
                            value = recordingEnabled,
                            enabled = canToggle,
                            role = Role.Switch,
                            onValueChange = onSetUsageRecording
                        ),
                    horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "记录输入输出",
                        modifier = Modifier.weight(1f, fill = false),
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Switch(checked = recordingEnabled, onCheckedChange = null, enabled = canToggle)
                }
            }
            Text(
                text = "可选功能，按需启用。开启后记录本机反代最近五次成功生成的用量。",
                style = MaterialTheme.typography.bodySmall
            )
            TavernRecordRow(listOf("时间", "输入", "输出", "用时"), header = true)
            HorizontalDivider()
            if (message != null) {
                Text(message, modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center)
            }
            if (records.isNotEmpty()) {
                val formatter = SimpleDateFormat("yyyy/MM/dd/HH:mm", Locale.ROOT)
                records.forEach { record ->
                    TavernRecordRow(
                        listOf(
                            formatter.format(Date(record.completedAtMs)),
                            record.inputTokens?.toString() ?: "—",
                            record.outputTokens?.toString() ?: "—",
                            formatTavernDuration(record.durationMs)
                        )
                    )
                }
            }
        }
    }
}

@Composable
private fun TavernRecordRow(values: List<String>, header: Boolean = false) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        values.forEachIndexed { index, value ->
            Text(
                text = value,
                modifier = Modifier.weight(if (index == 0) 2.3f else 1f),
                style = MaterialTheme.typography.bodySmall,
                fontWeight = if (header) FontWeight.Bold else FontWeight.Normal,
                textAlign = TextAlign.Center
            )
        }
    }
}

private fun formatTavernDuration(durationMs: Long): String {
    val totalSeconds = durationMs / 1000
    val seconds = totalSeconds % 60
    val minutes = totalSeconds / 60 % 60
    val hours = totalSeconds / 3600
    return when {
        hours > 0 -> "${hours}h${minutes}m${seconds}s"
        minutes > 0 -> "${minutes}m${seconds}s"
        else -> "${seconds}s"
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun QuotaDetectionOverviewCard(
    uiState: MainUiState,
    policy: QuotaPolicySnapshot,
    onRefreshQuota: () -> Unit,
    onForceNextAccount: () -> Unit,
    onOpenConsole: () -> Unit,
    onToggleAllAccounts: (Boolean) -> Unit,
    onGoToImport: () -> Unit
) {
    val service = uiState.service
    val accounts = service.accounts
    val activeAcc = accounts.firstOrNull { it.id == service.activeAccountId }
    val todayTotalReqs = accounts.sumOf { it.todayTotalRequests }
    val todayTotalTokens = accounts.sumOf { it.todayTotalTokens }
    val totalReqs = accounts.sumOf { it.totalRequests }
    val totalSuccess = accounts.sumOf { it.totalSuccess }
    val total429 = accounts.sumOf { it.totalRateLimited }
    val enabledCount = accounts.count { it.enabled }
    val readyCount = accounts.count { it.enabled && it.isAvailable && !it.sessionExpired }
    val modelSummary = when {
        uiState.modelListState == ModelListState.UNAVAILABLE && service.modelsLoaded ->
            "模型 ${service.models.size} · 模型列表暂未更新"
        uiState.modelListState == ModelListState.UNAVAILABLE -> "模型列表暂未更新"
        service.modelsLoaded -> "模型 ${service.models.size}"
        else -> "模型加载中"
    }
    val bulkTarget = uiState.bulkAccountTarget
    val canToggleAll = bulkTarget == null && uiState.pendingAccountChanges.isEmpty() &&
        uiState.busyAccountId == null
    // 「全部停用」必须二次确认；「全部启用」直接执行
    var showBulkDisableConfirm by remember { mutableStateOf(false) }

    val syncTimeText = remember(service.lastCheckedAt) {
        if (service.lastCheckedAt <= 0L) {
            "未同步"
        } else {
            SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(service.lastCheckedAt))
        }
    }

    ElevatedCard(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = "实时额度检测",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                        Surface(
                            color = if (service.online && policy.syncedFromServer) {
                                Color(0xFFDCFCE7)
                            } else {
                                MaterialTheme.colorScheme.surfaceVariant
                            },
                            shape = RoundedCornerShape(6.dp)
                        ) {
                            Text(
                                text = when {
                                    service.online && policy.syncedFromServer -> "已同步管理台"
                                    service.online -> "服务在线"
                                    else -> "服务未运行"
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = if (service.online && policy.syncedFromServer) {
                                    Color(0xFF15803D)
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                    }
                    Text(
                        text = "上次同步：$syncTimeText · 不用跳转管理台即可看调用与配额",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                FilledTonalButton(
                    onClick = onRefreshQuota,
                    enabled = !uiState.quotaChecking,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                    shape = RoundedCornerShape(10.dp)
                ) {
                    if (uiState.quotaChecking) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp
                        )
                    } else {
                        Icon(
                            Icons.Filled.Refresh,
                            contentDescription = "立即检测",
                            modifier = Modifier.size(16.dp)
                        )
                    }
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("立即检测", maxLines = 1)
                }
            }

            service.lastError?.let { err ->
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "⚠️ $err",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.padding(10.dp)
                    )
                }
            }

            if (service.online) {
                Surface(
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(
                            Icons.Filled.Schedule,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = "每日配额刷新 (美西 00:00 PST)：还剩 ${QuotaPolicyResolver.pacificResetCountdown()}",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    QuotaSummaryTile(
                        label = "今日调用",
                        value = "$todayTotalReqs 次",
                        sub = "累计 $totalReqs · 成功 $totalSuccess",
                        modifier = Modifier.weight(1f)
                    )
                    QuotaSummaryTile(
                        label = "今日 Token",
                        value = QuotaPolicyResolver.formatTokenCount(todayTotalTokens),
                        sub = "429 限流：$total429 次",
                        modifier = Modifier.weight(1f)
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    QuotaSummaryTile(
                        label = "可用账号",
                        value = "$readyCount / ${accounts.size}",
                        sub = "已启用 $enabledCount 个 · $modelSummary",
                        modifier = Modifier.weight(1f)
                    )
                    QuotaSummaryTile(
                        label = "当前激活",
                        value = activeAcc?.let { "u/${it.authUser} ${QuotaPolicyResolver.normalizeTier(it.tier)}" } ?: "未激活",
                        sub = activeAcc?.email ?: activeAcc?.name ?: "等待调度或手动激活",
                        modifier = Modifier.weight(1f)
                    )
                }

                if (bulkTarget != null) {
                    Text(
                        text = if (bulkTarget) "正在启用账号…" else "正在停用账号…",
                        style = MaterialTheme.typography.labelMedium
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    TextButton(
                        onClick = { onToggleAllAccounts(true) },
                        enabled = canToggleAll && enabledCount < accounts.size,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                    ) {
                        Text("全部启用", style = MaterialTheme.typography.labelMedium)
                    }
                    TextButton(
                        onClick = { showBulkDisableConfirm = true },
                        enabled = canToggleAll && enabledCount > 0,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                    ) {
                        Text("全部停用", style = MaterialTheme.typography.labelMedium)
                    }
                }

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = onForceNextAccount,
                        enabled = !uiState.quotaChecking && accounts.size > 1,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Icon(Icons.Filled.SwapHoriz, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("切换下一账号", maxLines = 1)
                    }
                    TextButton(
                        onClick = onOpenConsole,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp)
                    ) {
                        Icon(Icons.Filled.OpenInBrowser, contentDescription = null, modifier = Modifier.size(15.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("管理台网页", maxLines = 1)
                    }
                    if (accounts.isEmpty()) {
                        FilledTonalButton(
                            onClick = onGoToImport,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Text("前往导入页", maxLines = 1)
                        }
                    }
                }
            } else {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "反代服务未启动，暂无法读取实时调用与账号额度。请先到「反代」页启动服务后点右上角「立即检测」。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(10.dp)
                    )
                }
            }
        }
    }

    if (showBulkDisableConfirm) {
        AlertDialog(
            onDismissRequest = { showBulkDisableConfirm = false },
            title = { Text("停用全部账号") },
            text = {
                Text("停用后所有账号不再参与轮询，正在进行的请求可能失败。需要时可在列表中逐个重新启用。")
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showBulkDisableConfirm = false
                        onToggleAllAccounts(false)
                    },
                    enabled = service.online && canToggleAll && enabledCount > 0
                ) {
                    Text("停用全部")
                }
            },
            dismissButton = {
                TextButton(onClick = { showBulkDisableConfirm = false }) {
                    Text("取消")
                }
            }
        )
    }
}

@Composable
private fun QuotaSummaryTile(
    label: String,
    value: String,
    sub: String,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier,
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
        shape = RoundedCornerShape(12.dp)
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = value,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = sub,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AccountsQuotaSectionCard(
    uiState: MainUiState,
    policy: QuotaPolicySnapshot,
    onSetQuotaAccountsExpanded: (Set<String>, Boolean) -> Unit,
    onActivateAccount: (String) -> Unit,
    onToggleAccount: (String, Boolean?) -> Unit,
    onDetectAccount: (String) -> Unit,
    onRequestDeleteAccount: (AccountSummary) -> Unit,
    onGoToImport: () -> Unit
) {
    val accounts = uiState.service.accounts
    var statusFilter by rememberSaveable { mutableStateOf("all") }
    var sectionExpanded by rememberSaveable { mutableStateOf(false) }
    val expandedAccountIds = uiState.expandedQuotaAccountIds

    val filteredAccounts = remember(accounts, statusFilter) {
        when (statusFilter) {
            "ready" -> accounts.filter { it.enabled && it.isAvailable && !it.sessionExpired }
            "limited" -> accounts.filter { !it.sessionExpired && (!it.isAvailable || it.cooldownRemainingSec > 0 || it.modelCooldowns.isNotEmpty()) }
            "expired" -> accounts.filter { it.sessionExpired }
            else -> accounts
        }
    }

    val allExpanded = filteredAccounts.isNotEmpty() && filteredAccounts.all { acc ->
        acc.id in expandedAccountIds
    }

    ElevatedCard(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { sectionExpanded = !sectionExpanded },
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "账号可用模型与今日配额（${accounts.size}）",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f)
                )
                Icon(
                    imageVector = if (sectionExpanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                    contentDescription = null
                )
            }

            if (sectionExpanded) {
                if (filteredAccounts.isNotEmpty()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End
                    ) {
                        TextButton(
                            onClick = {
                                onSetQuotaAccountsExpanded(filteredAccounts.map { it.id }.toSet(), !allExpanded)
                            },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                        ) {
                            Text(if (allExpanded) "全部收起" else "展开全部")
                        }
                    }
                }

                Text(
                    text = "展开每个账号可实时查看今日已调用次数、Token 消耗、可用模型及剩余每日配额；状态与管理平台实时同步。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                if (accounts.size > 1) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        listOf(
                            "all" to "全部 (${accounts.size})",
                            "ready" to "就绪 (${accounts.count { it.enabled && it.isAvailable && !it.sessionExpired }})",
                            "limited" to "限流/冷却",
                            "expired" to "登录失效"
                        ).forEach { (key, label) ->
                            FilterChip(
                                selected = statusFilter == key,
                                onClick = { statusFilter = key },
                                label = { Text(label, style = MaterialTheme.typography.labelSmall) }
                            )
                        }
                    }
                }

                if (accounts.isEmpty()) {
                    FilledTonalButton(
                        onClick = onGoToImport,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Text("前往导入页")
                    }
                }

                filteredAccounts.forEachIndexed { idx, acc ->
                    val isActive = acc.id == uiState.service.activeAccountId
                    val expanded = acc.id in expandedAccountIds
                    AccountQuotaItemCard(
                        acc = acc,
                        isActive = isActive,
                        isBusy = uiState.busyAccountId == acc.id || acc.id in uiState.pendingAccountChanges,
                        pendingEnabled = uiState.pendingAccountChanges[acc.id],
                        toggleAllowed = uiState.service.online && uiState.bulkAccountTarget == null,
                        expanded = expanded,
                        allModels = uiState.service.models,
                        policy = policy,
                        onToggleExpand = { onSetQuotaAccountsExpanded(setOf(acc.id), !expanded) },
                        onActivate = { onActivateAccount(acc.id) },
                        onToggleEnabled = { onToggleAccount(acc.id, it) },
                        onDetect = { onDetectAccount(acc.id) },
                        onDelete = { onRequestDeleteAccount(acc) },
                        onGoToImport = onGoToImport
                    )
                    if (idx < filteredAccounts.lastIndex) {
                        Spacer(modifier = Modifier.height(2.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun RecentRequestSummary(request: RecentRequest) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text("最近请求", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
        val style = MaterialTheme.typography.bodySmall
        when (request) {
            RecentRequest.Unavailable -> Text("暂无法读取最近请求，请点击「立即检测」重试", style = style)
            RecentRequest.Unsupported -> Text("当前反代服务未提供最近请求", style = style)
            RecentRequest.Empty -> Text("暂无最近请求", style = style)
            is RecentRequest.Completed -> {
                val completedAt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT)
                    .format(Date(request.completedAtMillis))
                val errorLabel = when (request.outcome) {
                    RecentRequest.Outcome.SUCCESS -> null
                    RecentRequest.Outcome.RATE_LIMITED -> "限流"
                    RecentRequest.Outcome.AUTH -> "认证失败"
                    RecentRequest.Outcome.TRANSPORT -> "连接异常"
                    RecentRequest.Outcome.CANCELLED -> "请求已取消"
                    RecentRequest.Outcome.OTHER -> "其他错误"
                }
                val outcomeLabel = if (errorLabel == null) "成功" else "失败"
                val input = request.inputTokens?.toString() ?: "未提供"
                val output = request.outputTokens?.toString() ?: "未提供"
                val cached = request.cachedTokens?.toString() ?: "未提供"
                Text("$completedAt · $outcomeLabel · ${request.durationMillis} ms", style = style)
                Text("输入 $input · 输出 $output · 缓存命中 $cached token", style = style)
                if (errorLabel != null) {
                    Text("错误类型：$errorLabel", style = style)
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AccountQuotaItemCard(
    acc: AccountSummary,
    isActive: Boolean,
    isBusy: Boolean,
    pendingEnabled: Boolean?,
    toggleAllowed: Boolean,
    expanded: Boolean,
    allModels: List<String>,
    policy: QuotaPolicySnapshot,
    onToggleExpand: () -> Unit,
    onActivate: () -> Unit,
    onToggleEnabled: (Boolean) -> Unit,
    onDetect: () -> Unit,
    onDelete: () -> Unit,
    onGoToImport: () -> Unit
) {
    val accountMarks by OverlayState.accountErrorMarks.collectAsState()
    val serverMark =
        if (accountMarks.containsKey(acc.id)) OverlayState.accountMarkFor(acc.id, acc.totalSuccess) else null
    val normTier = QuotaPolicyResolver.normalizeTier(acc.tier)
    val (tierLabel, tierColor) = tierBadge(acc.tier)

    val baseModels = remember(allModels) {
        (if (allModels.isNotEmpty()) allModels else FALLBACK_DISPLAY_MODELS)
            .map { it.removePrefix("models/").trim() }
            .filter { it.isNotEmpty() }
            .distinct()
    }

    val allowedModels = remember(baseModels, acc.todayModels, acc.tier, policy) {
        val allowedFromList = baseModels.filter {
            QuotaPolicyResolver.isModelAllowedForTier(policy, it, acc.tier)
        }
        val extraUsed = acc.todayModels.keys.filter { used ->
            allowedFromList.none { it.equals(used, ignoreCase = true) }
        }
        (allowedFromList + extraUsed).sortedWith(
            compareByDescending<String> { m ->
                val detail = acc.todayModels[m.lowercase()]
                (detail?.requests ?: 0) > 0 || (detail?.cooldownRemainingSec ?: 0) > 0
            }.thenByDescending { m ->
                acc.todayModels[m.lowercase()]?.requests ?: 0
            }.thenBy { it.lowercase() }
        )
    }

    val lockedModels = remember(baseModels, acc.tier, policy) {
        baseModels.filter { !QuotaPolicyResolver.isModelAllowedForTier(policy, it, acc.tier) }
    }

    val borderBg = when {
        !acc.enabled -> MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
        acc.sessionExpired -> MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.35f)
        isActive -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f)
        else -> MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f)
    }

    Surface(
        color = borderBg,
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // ── 头部：账号信息 + 开关 ──
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Filled.AccountCircle,
                    contentDescription = null,
                    tint = if (acc.enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
                    modifier = Modifier.size(30.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        Surface(
                            color = MaterialTheme.colorScheme.secondaryContainer,
                            shape = RoundedCornerShape(6.dp)
                        ) {
                            Text(
                                text = "u/${acc.authUser}",
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                            )
                        }
                        Surface(
                            color = tierColor.copy(alpha = 0.14f),
                            shape = RoundedCornerShape(6.dp)
                        ) {
                            Text(
                                text = tierLabel,
                                style = MaterialTheme.typography.labelSmall,
                                color = tierColor,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp)
                            )
                        }
                        val (statusText, statusColor) = when {
                            !acc.enabled -> "已停用" to Color(0xFF6B7280)
                            acc.sessionExpired -> "登录失效" to Color(0xFFDC2626)
                            serverMark?.kind == ErrorKind.REGION -> "地区不支持" to Color(0xFFDC2626)
                            serverMark?.kind == ErrorKind.RISK -> "需验证" to Color(0xFFDC2626)
                            serverMark?.kind == ErrorKind.COOKIE -> "Cookie 失效" to Color(0xFFDC2626)
                            isActive -> "当前激活" to Color(0xFF15803D)
                            acc.cooldownRemainingSec > 0 -> "429 冷却 ${acc.cooldownRemainingSec}s" to Color(0xFFD97706)
                            !acc.isAvailable -> "429 限流" to Color(0xFFD97706)
                            else -> "就绪" to Color(0xFF1D4ED8)
                        }
                        Surface(
                            color = statusColor.copy(alpha = 0.14f),
                            shape = RoundedCornerShape(6.dp)
                        ) {
                            Text(
                                text = statusText,
                                style = MaterialTheme.typography.labelSmall,
                                color = statusColor,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp)
                            )
                        }
                    }
                    val needReimport = acc.enabled &&
                        (acc.sessionExpired || serverMark?.kind == ErrorKind.COOKIE || serverMark?.kind == ErrorKind.RISK)
                    val statusHint = when {
                        !acc.enabled -> "该账号已手动停用，不参与轮询；需要时打开右侧开关。"
                        acc.sessionExpired -> "Cookie 已失效。请前往『导入』页重新登录 AI Studio 并导入该账号。"
                        serverMark?.kind == ErrorKind.REGION ->
                            "该账号所在地区不支持此服务，需要更换支持地区的账号或更换网络节点。"
                        serverMark?.kind == ErrorKind.RISK ->
                            "Google 要求该账号完成本人验证。请前往『导入』页重新登录 AI Studio 并导入该账号。"
                        serverMark?.kind == ErrorKind.COOKIE ->
                            "Cookie 已过期或被撤销。请前往『导入』页重新登录 AI Studio 并导入该账号。"
                        isActive -> null
                        acc.cooldownRemainingSec > 0 -> "已触发 429（请求过于频繁或额度耗尽，被限流），倒计时结束后自动恢复。"
                        !acc.isAvailable -> "已触发 429（该模型在当前账号上达到频率或额度上限），服务会自动切换到其它账号。"
                        else -> null
                    }
                    if (statusHint != null) {
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = statusHint,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (needReimport) {
                        Spacer(modifier = Modifier.height(4.dp))
                        FilledTonalButton(
                            onClick = onGoToImport,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            shape = RoundedCornerShape(8.dp)
                        ) {
                            Text("前往导入页", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = acc.email ?: acc.name,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    // 服务端账号 ID（形如 acc_xxx），便于与最近错误摘要行对照
                    if (acc.id.isNotBlank()) {
                        Text(
                            text = acc.id,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (acc.email != null && acc.name != acc.email) {
                        Text(
                            text = "${acc.name} · 分组: ${acc.group}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                if (pendingEnabled != null) {
                    Text(
                        text = if (pendingEnabled) "启用中…" else "停用中…",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else if (isBusy) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        strokeWidth = 2.dp
                    )
                } else {
                    Switch(
                        checked = acc.enabled,
                        onCheckedChange = onToggleEnabled,
                        enabled = toggleAllowed
                    )
                }
            }

            // ── 实时调用汇总行 ──
            Surface(
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.78f),
                shape = RoundedCornerShape(8.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "今日 ${acc.todayTotalRequests} 次 · Token ${QuotaPolicyResolver.formatTokenCount(acc.todayTotalTokens)}",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "累计 ${acc.totalRequests} (429: ${acc.totalRateLimited})",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (acc.totalRateLimited > 0) Color(0xFFD97706) else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            RecentRequestSummary(acc.recentRequest)

            // ── 操作栏 ──
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                FilledTonalButton(
                    onClick = onToggleExpand,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Icon(
                        imageVector = if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = if (expanded) "收起模型配额" else "可用模型与配额 (${allowedModels.size})",
                        style = MaterialTheme.typography.labelMedium
                    )
                }

                if (acc.enabled && (!isActive || acc.sessionExpired)) {
                    OutlinedButton(
                        onClick = onActivate,
                        enabled = !isBusy,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                        shape = RoundedCornerShape(8.dp)
                    ) {
                        Text(
                            text = if (acc.sessionExpired) "重新激活" else "激活",
                            style = MaterialTheme.typography.labelMedium
                        )
                    }
                }

                OutlinedButton(
                    onClick = onDetect,
                    enabled = !isBusy,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Text("探测等级/邮箱", style = MaterialTheme.typography.labelMedium)
                }

                TextButton(
                    onClick = onDelete,
                    enabled = !isBusy,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)
                ) {
                    Icon(
                        Icons.Filled.DeleteOutline,
                        contentDescription = "删除账号",
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }

            // ── 展开：该账号可用模型与每日配额明细 ──
            AnimatedVisibility(visible = expanded) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))
                    Text(
                        text = "可用模型与今日配额（$normTier 等级 · 共 ${allowedModels.size} 个可用模型）",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary
                    )

                    allowedModels.forEach { modelId ->
                        val cleanKey = modelId.removePrefix("models/").lowercase()
                        val detail = acc.todayModels[cleanKey]
                        val (resolvedLimit, resolvedTokenLimit) = QuotaPolicyResolver.resolveQuotaForAccountModel(
                            policy = policy,
                            tier = acc.tier,
                            modelId = cleanKey
                        )
                        val dailyQuota = detail?.configuredQuota ?: resolvedLimit
                        val tokenQuota = detail?.configuredTokenQuota ?: resolvedTokenLimit
                        val cooldownSec = detail?.cooldownRemainingSec ?: acc.modelCooldowns[cleanKey] ?: 0

                        ModelQuotaRowItem(
                            modelId = modelId,
                            detail = detail,
                            dailyQuota = dailyQuota,
                            tokenQuota = tokenQuota,
                            cooldownSec = cooldownSec
                        )
                    }

                    if (lockedModels.isNotEmpty()) {
                        Surface(
                            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.6f),
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = "当前 $normTier 暂不可用（需 Pro/Ultra）：${lockedModels.joinToString("、")}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(8.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ModelQuotaRowItem(
    modelId: String,
    detail: ModelDailyQuotaDetail?,
    dailyQuota: Int,
    tokenQuota: Long?,
    cooldownSec: Int
) {
    val usedReqs = detail?.requests ?: 0
    val usedTokens = detail?.totalTokens ?: 0L
    val reqPct = if (dailyQuota > 0) (usedReqs * 100.0 / dailyQuota) else 0.0
    val reqFraction = (reqPct / 100.0).toFloat().coerceIn(0f, 1f)
    val tokPct = if (tokenQuota != null && tokenQuota > 0L) (usedTokens * 100.0 / tokenQuota) else 0.0
    val tokFraction = (tokPct / 100.0).toFloat().coerceIn(0f, 1f)

    val barColor = when {
        cooldownSec > 0 || reqPct >= 100.0 || tokPct >= 100.0 -> Color(0xFFDC2626)
        reqPct >= 80.0 || tokPct >= 80.0 -> Color(0xFFD97706)
        else -> MaterialTheme.colorScheme.primary
    }

    Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = modelId,
                    style = MaterialTheme.typography.labelMedium,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Spacer(modifier = Modifier.width(6.dp))
                when {
                    cooldownSec > 0 -> {
                        Surface(
                            color = Color(0xFFFEE2E2),
                            shape = RoundedCornerShape(6.dp)
                        ) {
                            Text(
                                text = "429 冷却 (${cooldownSec}s)",
                                style = MaterialTheme.typography.labelSmall,
                                color = Color(0xFFB91C1C),
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                    }
                    detail?.dripMode == true -> {
                        Surface(
                            color = Color(0xFFDBEAFE),
                            shape = RoundedCornerShape(6.dp)
                        ) {
                            Text(
                                text = "滴水限流",
                                style = MaterialTheme.typography.labelSmall,
                                color = Color(0xFF1D4ED8),
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                    }
                    (detail?.rateLimited ?: 0) > 0 -> {
                        Surface(
                            color = Color(0xFFFEF3C7),
                            shape = RoundedCornerShape(6.dp)
                        ) {
                            Text(
                                text = "429: ${detail?.rateLimited}",
                                style = MaterialTheme.typography.labelSmall,
                                color = Color(0xFFB45309),
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                    }
                    else -> {
                        Surface(
                            color = Color(0xFFDCFCE7),
                            shape = RoundedCornerShape(6.dp)
                        ) {
                            Text(
                                text = "就绪",
                                style = MaterialTheme.typography.labelSmall,
                                color = Color(0xFF15803D),
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "今日调用：$usedReqs / $dailyQuota 次",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = "${reqPct.toInt()}%",
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.SemiBold,
                    color = barColor
                )
            }
            LinearProgressIndicator(
                progress = { reqFraction },
                color = barColor,
                trackColor = MaterialTheme.colorScheme.surfaceVariant,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(5.dp)
                    .clip(RoundedCornerShape(4.dp))
            )

            if (tokenQuota != null || usedTokens > 0L) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = if (tokenQuota != null) {
                            "Token：${QuotaPolicyResolver.formatTokenCount(usedTokens)} / ${QuotaPolicyResolver.formatTokenCount(tokenQuota)}"
                        } else {
                            "Token：${QuotaPolicyResolver.formatTokenCount(usedTokens)}（不限）"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (tokenQuota != null) {
                        Text(
                            text = "${tokPct.toInt()}%",
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                if (tokenQuota != null) {
                    LinearProgressIndicator(
                        progress = { tokFraction },
                        color = MaterialTheme.colorScheme.tertiary,
                        trackColor = MaterialTheme.colorScheme.surfaceVariant,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(4.dp)
                            .clip(RoundedCornerShape(4.dp))
                    )
                }
            }

            if (detail != null && (detail.reasoningTokens > 0L || detail.cachedTokens > 0L)) {
                Text(
                    text = buildString {
                        if (detail.reasoningTokens > 0L) {
                            append("思考 Token: ${QuotaPolicyResolver.formatTokenCount(detail.reasoningTokens)}")
                        }
                        if (detail.cachedTokens > 0L) {
                            if (isNotEmpty()) append(" · ")
                            append("缓存: ${QuotaPolicyResolver.formatTokenCount(detail.cachedTokens)}")
                        }
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DailyQuotaTableCard(
    uiState: MainUiState,
    policy: QuotaPolicySnapshot
) {
    val accounts = uiState.service.accounts
    val tierNames = remember(policy) {
        policy.tierOrder.ifEmpty { policy.tiers.keys.toList() }.ifEmpty { QuotaPolicyResolver.STANDARD_TIERS }
    }
    val preferredTier = remember(accounts, uiState.service.activeAccountId, tierNames) {
        val activeAcc = accounts.firstOrNull { it.id == uiState.service.activeAccountId }
        val candidate = activeAcc?.tier ?: accounts.firstOrNull()?.tier
        val norm = candidate?.let { QuotaPolicyResolver.normalizeTier(it) }
        tierNames.firstOrNull { it.equals(norm, ignoreCase = true) } ?: tierNames.first()
    }
    var selectedTier by rememberSaveable(preferredTier) { mutableStateOf(preferredTier) }
    var tableExpanded by rememberSaveable { mutableStateOf(false) }
    val activeTierCfg = policy.tiers[selectedTier] ?: policy.tiers.values.firstOrNull()

    ElevatedCard(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { tableExpanded = !tableExpanded },
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "每日额度对照表",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f)
                )
                Surface(
                    color = if (policy.syncedFromServer) Color(0xFFDCFCE7) else MaterialTheme.colorScheme.surfaceVariant,
                    shape = RoundedCornerShape(6.dp)
                ) {
                    Text(
                        text = if (policy.syncedFromServer) "同步自 config.yaml" else "内置默认规则",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (policy.syncedFromServer) Color(0xFF15803D) else MaterialTheme.colorScheme.onSurfaceVariant,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                Icon(
                    imageVector = if (tableExpanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                    contentDescription = null
                )
            }

            AnimatedVisibility(visible = tableExpanded) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                text = "与 AI Studio Proxy 管理平台「订阅额度」配置一致（美西 00:00 PST 重置）。次数或 Token 任一达到上限时，系统自动优先切换其他账号。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                tierNames.forEach { tierName ->
                    val count = accounts.count { QuotaPolicyResolver.normalizeTier(it.tier).equals(tierName, ignoreCase = true) }
                    val label = if (count > 0) "$tierName ($count)" else tierName
                    FilterChip(
                        selected = selectedTier == tierName,
                        onClick = { selectedTier = tierName },
                        label = { Text(label, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold) }
                    )
                }
            }

            if (activeTierCfg != null) {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(10.dp)) {
                        // 表头
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(bottom = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "模型分类 / 匹配规则",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1.7f)
                            )
                            Text(
                                text = "每日次数",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(0.8f)
                            )
                            Text(
                                text = "每日 Token",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(0.8f)
                            )
                        }
                        HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))

                        activeTierCfg.rules.forEach { rule ->
                            val keywords = (rule.match.contains + rule.match.prefixes + rule.match.exact)
                                .distinct()
                                .joinToString(", ")
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1.7f)) {
                                    Text(
                                        text = QuotaPolicyResolver.ruleDisplayLabel(rule.ruleKey),
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    if (keywords.isNotBlank()) {
                                        Text(
                                            text = "含: $keywords",
                                            style = MaterialTheme.typography.labelSmall,
                                            fontFamily = FontFamily.Monospace,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                                Text(
                                    text = "${rule.dailyLimit} 次",
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.weight(0.8f)
                                )
                                Text(
                                    text = rule.dailyTokenLimit?.let { QuotaPolicyResolver.formatTokenCount(it) } ?: "不限",
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace,
                                    color = if (rule.dailyTokenLimit != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.weight(0.8f)
                                )
                            }
                            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.12f))
                        }

                        // 兜底默认额度
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 7.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1.7f)) {
                                Text(
                                    text = "兜底默认 (其他模型)",
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    text = "未命中上面规则时使用",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Text(
                                text = "${activeTierCfg.defaultLimit} 次",
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.weight(0.8f)
                            )
                            Text(
                                text = activeTierCfg.defaultTokenLimit?.let { QuotaPolicyResolver.formatTokenCount(it) } ?: "不限",
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(0.8f)
                            )
                        }
                    }
                }
            }

            if (policy.overrides.isNotEmpty()) {
                Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.35f),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            text = "单模型精确覆盖（最高优先级）",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold
                        )
                        policy.overrides.values.forEach { ov ->
                            Text(
                                text = "• ${ov.modelId}：${ov.dailyLimit?.let { "${it} 次/日" } ?: "继承层级"}" +
                                    (ov.dailyTokenLimit?.let { " · Token ${QuotaPolicyResolver.formatTokenCount(it)}" } ?: ""),
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = FontFamily.Monospace
                            )
                        }
                    }
                }
            }

            if (policy.paidRules.isNotEmpty()) {
                Surface(
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.3f),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Icon(
                                Icons.Filled.Info,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(14.dp)
                            )
                            Text(
                                text = "模型订阅准入规则",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold
                            )
                        }
                        policy.paidRules.forEach { rule ->
                            val keywords = (rule.match.contains + rule.match.prefixes + rule.match.exact)
                                .distinct()
                                .joinToString(", ")
                            Text(
                                text = "• 需 ${rule.requiredTiers.joinToString("/")}：$keywords",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Text(
                            text = "• 其他普通文本模型（如 flash / hydrogen / gemma）：Free 及以上均可使用",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
                }
            }
        }
    }
}

/** 把反代服务返回的等级字段归一化为 Free / Plus / Pro / Ultra 标签。 */
private fun tierBadge(raw: String): Pair<String, Color> {
    val t = raw.trim().lowercase()
    return when {
        t == "ultra_20x" || t == "ultra20x" || t.contains("20x") -> "Ultra 20X" to Color(0xFF7C3AED)
        t.contains("ultra") -> "Ultra" to Color(0xFF7C3AED)
        t.contains("pro") -> "Pro" to Color(0xFF1D4ED8)
        t.contains("plus") -> "Plus" to Color(0xFF0F766E)
        t.contains("free") -> "Free" to Color(0xFF15803D)
        else -> "等级未识别" to Color(0xFF6B7280)
    }
}
