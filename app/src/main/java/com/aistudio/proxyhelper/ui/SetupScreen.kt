package com.aistudio.proxyhelper.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BatteryChargingFull
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.aistudio.proxyhelper.data.ProxyHealthState
import com.aistudio.proxyhelper.data.ProxySettings
import com.aistudio.proxyhelper.data.RuntimeAction
import com.aistudio.proxyhelper.data.RuntimeInstall
import com.aistudio.proxyhelper.data.RuntimePlayback
import com.aistudio.proxyhelper.data.RuntimeReport
import com.aistudio.proxyhelper.data.SettingsRepository
import com.aistudio.proxyhelper.data.TermuxAction
import com.aistudio.proxyhelper.network.EnvironmentChecker
import com.aistudio.proxyhelper.network.NetworkVerdict
import com.aistudio.proxyhelper.termux.TermuxBridge
import com.aistudio.proxyhelper.termux.TermuxDependencyCommand

internal const val TERMUX_OVERLAY_SETTINGS_ACTION = "打开 Termux 权限设置"
internal const val TERMUX_OVERLAY_SETTINGS_HINT = "如果打开应用列表，请选择 Termux。"

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SetupScreen(
    uiState: MainUiState,
    onConfirmClient: () -> Unit,
    onRuntimeAction: (RuntimeAction) -> Unit,
    onRequestTermuxPermission: () -> Unit,
    onConfigureTermux: () -> Unit,
    onOpenTermux: () -> Unit,
    onOpenTermuxOverlaySettings: () -> Unit,
    onEndDeploy: () -> Unit,
    onDependencyCommand: (TermuxDependencyCommand) -> Unit,
    onContinueDependencySetup: () -> Unit,
    onRefreshStatus: () -> Unit,
    onSaveSettings: (ProxySettings) -> Unit,
    onExecuteAction: (TermuxAction) -> Unit,
    onCopyActionCommand: (TermuxAction) -> Unit,
    onCopyText: (String, String) -> Unit,
    onOpenConsole: () -> Unit,
    onGoToAccounts: () -> Unit,
    onGoToImport: () -> Unit,
    onGoToClients: () -> Unit,
    onOpenGuide: () -> Unit,
    onAiAssist: () -> Unit,
    onSaveTavernCommand: (String) -> Boolean,
    onClearTavernCommand: () -> Unit,
    onToggleOverlay: () -> Unit,
    onOpenSecurityKeys: () -> Unit,
    onDeleteApiKey: (String) -> Unit
) {
    val context = LocalContext.current
    val env = uiState.environment
    fun triggerAction(action: TermuxAction) {
        when {
            action == TermuxAction.START_SERVICE || action == TermuxAction.STOP_SERVICE ||
                action == TermuxAction.START_TAVERN -> onExecuteAction(action)
            !env.termuxInstalled -> onOpenTermux()
            !env.termuxRunCommandGranted -> onRequestTermuxPermission()
            else -> onExecuteAction(action)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // 0. 常驻公网安全提醒
        PublicProxySecurityBanner()

        // 1. 状态（反代服务运行中/未运行 + 唯一本机地址复制区）
        ServiceStatusCard(
            uiState = uiState,
            onRefresh = onRefreshStatus,
            onCopyText = onCopyText,
            onOpenConsole = onOpenConsole
        )

        RestartProxyCard(
            uiState = uiState,
            onSaveTavernCommand = onSaveTavernCommand,
            onClearTavernCommand = onClearTavernCommand,
            onOpenTermux = onOpenTermux,
            onOpenTermuxOverlaySettings = onOpenTermuxOverlaySettings,
            onProxyAction = ::triggerAction,
            onCopyProxyStart = { onCopyActionCommand(TermuxAction.START_SERVICE) },
        )
        RuntimeRecommendationsCard(
            report = uiState.runtimeReport,
            action = uiState.runtimeAction,
            queryFailed = uiState.runtimeQueryFailed,
            feedback = uiState.runtimeFeedback,
            feedbackAction = uiState.runtimeFeedbackAction,
            onAction = onRuntimeAction,
            onOpenBatterySettings = { EnvironmentChecker.openTermuxAppDetails(context) }
        )

        // 2. 上线后的下一步引导
        NextStepsCard(
            uiState = uiState,
            onGoToAccounts = onGoToAccounts,
            onGoToImport = onGoToImport,
            onGoToClients = onGoToClients,
            onOpenGuide = onOpenGuide,
            onConfirmClient = onConfirmClient
        )

        // 2.5 悬浮窗开关（显眼位置，实时同步授权与运行状态）
        OverlayToggleCard(
            canDrawOverlays = uiState.canDrawOverlays,
            overlayRunning = uiState.overlayRunning,
            onToggle = onToggleOverlay
        )

        PrimaryActionCard(
            uiState = uiState,
            onUpdate = { triggerAction(TermuxAction.UPDATE_AND_REBUILD) },
            onDeploy = { triggerAction(TermuxAction.INSTALL_AND_START) },
            onRequestTermuxPermission = onRequestTermuxPermission,
            onConfigureTermux = onConfigureTermux,
            onEndDeploy = onEndDeploy,
            onDependencyCommand = onDependencyCommand,
            onContinueDependencySetup = onContinueDependencySetup,
            onAiAssist = onAiAssist
        )

        // 4. 首次准备（Termux 与悬浮窗完成后自动消失）
        PrerequisitesCard(
            uiState = uiState,
            onOpenOverlaySettings = onToggleOverlay,
            onOpenTermux = onOpenTermux
        )

        // 5. 高级设置（默认折叠）
        AdvancedSettingsCard(
            uiState = uiState,
            onSaveSettings = onSaveSettings,
            onCopyActionCommand = onCopyActionCommand,
            onOpenSecurityKeys = onOpenSecurityKeys,
            onDeleteApiKey = onDeleteApiKey,
            onCopyText = onCopyText
        )

        Spacer(modifier = Modifier.height(8.dp))
    }

}

@Composable
private fun PublicProxySecurityBanner() {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.errorContainer
        ),
        border = BorderStroke(
            width = 1.dp,
            color = MaterialTheme.colorScheme.error.copy(alpha = 0.5f)
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.Top
        ) {
            Icon(
                imageVector = Icons.Filled.Warning,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.error,
                modifier = Modifier
                    .padding(top = 1.dp)
                    .size(20.dp)
            )
            Spacer(modifier = Modifier.width(10.dp))
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    text = "安全提醒",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onErrorContainer
                )
                Text(
                    text = "公网反代有风险！请勿在连接公共 Wi-Fi、公司/校园网等公网场景下使用，请切换为手机 4G/5G 流量或家庭 Wi-Fi 等安全网络后再使用。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer
                )
            }
        }
    }
}

@Composable
private fun OverlayToggleCard(
    canDrawOverlays: Boolean,
    overlayRunning: Boolean,
    onToggle: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "悬浮窗",
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f)
            )
            Button(
                onClick = onToggle,
                shape = RoundedCornerShape(10.dp)
            ) {
                Text(
                    when {
                        !canDrawOverlays -> "去授权"
                        overlayRunning -> "关闭"
                        else -> "开启"
                    }
                )
            }
        }
    }
}

@Composable
private fun PrimaryActionCard(
    uiState: MainUiState,
    onUpdate: () -> Unit,
    onDeploy: () -> Unit,
    onRequestTermuxPermission: () -> Unit,
    onConfigureTermux: () -> Unit,
    onEndDeploy: () -> Unit,
    onDependencyCommand: (TermuxDependencyCommand) -> Unit,
    onContinueDependencySetup: () -> Unit,
    onAiAssist: () -> Unit
) {
    val service = uiState.service
    val deployed = uiState.deploySucceeded
    val dependencySetup = uiState.dependencySetup
    val context = LocalContext.current

    ElevatedCard(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (!service.online) uiState.deployError?.let { err ->
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            text = "⚠️ 检测到：$err",
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onErrorContainer
                        )
                        Text(
                            text = hintForError(err, uiState.networkVerdict),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer
                        )
                    }
                }
            }

            if (service.online) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Filled.CheckCircle,
                        contentDescription = null,
                        tint = Color(0xFF16A34A)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "反代服务正在运行",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                }
                Surface(
                    color = Color(0xFFE8F5E9),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "💡 本 App 不用一直挂在后台：反代服务实际运行在 Termux 里。部署和导入账号完成后，你可以直接关闭或划掉本 App（若开启了悬浮窗也可随时关闭），只要保持 Termux 和 VPN 在后台运行即可；之后需要看额度、改设置或遇到问题再打开本 App 就好。",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFF1B5E20),
                        modifier = Modifier.padding(10.dp)
                    )
                }
            } else if (dependencySetup != null && !uiState.deploying) {
                Text(DependencySetup.INSTRUCTIONS)
                val canRun = uiState.environment.termuxRunCommandGranted &&
                    uiState.termuxExternalCall == TermuxExternalCallState.READY && !uiState.checkingTermux
                dependencySetup.commands.forEach { command ->
                    val enabled = canRun && command == dependencySetup.nextCommand
                    val status = dependencySetup.commandStatus(command)
                    Text(
                        text = if (status.isBlank()) command.shellCommand else "${command.shellCommand} · $status",
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = enabled) { onDependencyCommand(command) }
                            .padding(vertical = 6.dp),
                        color = if (enabled) Color(0xFF2563EB) else MaterialTheme.colorScheme.onSurfaceVariant,
                        textDecoration = TextDecoration.Underline
                    )
                }
                if (dependencySetup.message.isNotBlank()) Text(dependencySetup.message)
                OutlinedButton(onClick = { TermuxBridge.openTermux(context) }) { Text("打开 Termux") }
                when (dependencySetup.phase) {
                    DependencySetupPhase.UNCONFIRMED ->
                        TextButton(onClick = onContinueDependencySetup) { Text(DependencySetup.CONFIRM_ENDED) }
                    DependencySetupPhase.RECHECK ->
                        TextButton(onClick = onContinueDependencySetup) { Text("检查环境") }
                    else -> Unit
                }
            } else if (deployed && !uiState.deploying) {
                Text(
                    text = "维护与修复",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = "日常使用请点上方「启动反代」。只有遇到反代版本过旧或运行报错修不好时，才需要点下面更新重装。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedButton(
                    onClick = onUpdate,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text("更新并重新编译修复")
                }
            }
            TermuxPermissionFeedback(
                uiState = uiState,
                requestLabel = "申请 Termux 调用",
                onRequest = onRequestTermuxPermission,
                onConfigure = onConfigureTermux
            )
            val deploymentFeedback = uiState.deployMessage.ifBlank { uiState.deploymentOperation?.result.orEmpty() }
            if (deploymentFeedback.isNotBlank()) Text(deploymentFeedback)
            if (dependencySetup == null && (uiState.deploying || !service.online && !deployed)) {
                if (deploymentFeedback.isBlank()) {
                    Text("点击「一键部署反代」后，将打开 Termux 显示部署进度。请保持 Termux 在前台，部署完成后返回反代助手。")
                }
                if (!uiState.deploying && !uiState.hasDeployed) {
                    Button(
                        onClick = onDeploy,
                        enabled = service.health == ProxyHealthState.CONFIRMED_OFFLINE &&
                            uiState.activeProxyAction == null && uiState.visibleProxyStartId == null &&
                            !uiState.applyingTermuxPermission && !uiState.checkingTermux &&
                            (!uiState.environment.termuxRunCommandGranted ||
                                uiState.termuxExternalCall == TermuxExternalCallState.READY),
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text("一键部署反代")
                    }
                }
                if (uiState.deploying) {
                    OutlinedButton(onClick = { TermuxBridge.openTermux(context) }) { Text("打开 Termux") }
                    if (uiState.awaitingConfirmation) {
                        TextButton(onClick = onEndDeploy) { Text("已确认原请求结束，可以重试") }
                    }
                }

                TextButton(
                    onClick = onAiAssist,
                    modifier = Modifier.align(Alignment.End)
                ) {
                    Text("不会弄？去「解疑」页让 AI 帮我排查")
                }
            }
        }
    }
}

private fun hintForError(err: String, verdict: NetworkVerdict?): String = when {
    verdict != null -> verdict.message
    err.contains("梯子") ->
        "请确认梯子/VPN 已开启；若用本地代理，去「高级设置 → 网络代理」填写（如 http://127.0.0.1:7890），再点「重新安装」或「启动反代」。"
    err.contains("403") ->
        "请确认网络能正常访问 Google。请前往『导入』页重新登录 AI Studio 并导入该账号。"
    err.contains("端口") ->
        "去「高级设置」把端口改成 1024 以上（推荐 8080），再启动。"
    err.contains("存储") ->
        "清理手机空间（建议留 1~2GB）后重新安装。"
    err.contains("内存") ->
        "关掉后台应用，并给 Termux 开电池无限制后重试。"
    else ->
        "打开 Termux 查看最后几行报错，或到「解疑」页底部让 AI 帮你排查。"
}

@Composable
private fun PrerequisitesCard(
    uiState: MainUiState,
    onOpenOverlaySettings: () -> Unit,
    onOpenTermux: () -> Unit
) {
    val env = uiState.environment
    val canDrawOverlay = uiState.canDrawOverlays
    val allDone = env.termuxInstalled &&
        env.termuxRunCommandGranted &&
        canDrawOverlay &&
        uiState.deploySucceeded
    if (allDone) return

    ElevatedCard(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Filled.Shield,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "首次准备（做完自动消失）",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold
                )
            }

            val brand = com.aistudio.proxyhelper.data.BrandGuide.current()
            Text("若系统限制权限，请按系统提示解除限制，再返回此处继续设置。")
            Text("${brand.brandName} · ${brand.restrictionPath}", style = MaterialTheme.typography.bodySmall)
            if (!canDrawOverlay) {
                Text(brand.overlayPath, style = MaterialTheme.typography.bodySmall)
                OutlinedButton(onClick = onOpenOverlaySettings) { Text("去授权悬浮窗") }
            }
            ChecklistRow(env.termuxRunCommandGranted, "授权 Termux", "允许反代助手向 Termux 发送部署和管理命令。")
            env.termuxVersionName?.let { Text("Termux $it", style = MaterialTheme.typography.bodySmall) }
            Text(if (env.termuxInstalled) "首次打开时，请等待 Termux 初始化完成，再返回反代助手。" else "下载完成后请手动安装。")
            OutlinedButton(onClick = onOpenTermux) { Text(if (env.termuxInstalled) "打开 Termux" else "下载 Termux") }
        }
    }
}

@Composable
private fun AdvancedSettingsCard(
    uiState: MainUiState,
    onSaveSettings: (ProxySettings) -> Unit,
    onCopyActionCommand: (TermuxAction) -> Unit,
    onOpenSecurityKeys: () -> Unit,
    onDeleteApiKey: (String) -> Unit,
    onCopyText: (String, String) -> Unit
) {
    val context = LocalContext.current
    var expanded by remember { mutableStateOf(false) }

    var portInput by remember(uiState.settings.port) {
        mutableStateOf(uiState.settings.port.toString())
    }
    var proxyInput by remember(uiState.settings.proxyUrl) {
        mutableStateOf(uiState.settings.proxyUrl)
    }
    var passwordInput by remember(uiState.settings.webPassword) {
        mutableStateOf(uiState.settings.webPassword)
    }
    var dirInput by remember(uiState.settings.installDir) {
        mutableStateOf(uiState.settings.installDir)
    }

    ElevatedCard(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp)
    ) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { expanded = !expanded }
                    .padding(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Filled.Settings,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.width(8.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "高级设置",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "端口、代理、保活与权限，不懂可以完全不管",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Icon(
                    imageVector = if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                    contentDescription = null
                )
            }

            AnimatedVisibility(visible = expanded) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    OutlinedTextField(
                        value = portInput,
                        onValueChange = { portInput = it.filter { c -> c.isDigit() } },
                        label = { Text("端口（默认 8080，一般不用改）") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        isError = portInput.toIntOrNull()?.let { it in 1..1023 } == true,
                        supportingText = {
                            val v = portInput.toIntOrNull()
                            if (v != null && v in 1..1023) {
                                Text("⚠️ 小于 1024 的端口需要 root，保存时会自动改成 8080")
                            } else {
                                Text("可用范围 1024~65535，推荐 8080")
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = proxyInput,
                        onValueChange = { proxyInput = it },
                        label = { Text("网络代理（可选）") },
                        placeholder = { Text("如 http://127.0.0.1:7890，留空自动探测") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = passwordInput,
                        onValueChange = { passwordInput = it },
                        label = { Text("管理后台密码（可选，留空不设密码）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = dirInput,
                        onValueChange = { dirInput = it },
                        label = { Text("安装目录（默认即可）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Button(
                        onClick = {
                            val rawPort = portInput.toIntOrNull() ?: 8080
                            val parsedPort = if (rawPort < 1024) 8080 else rawPort.coerceAtMost(65535)
                            portInput = parsedPort.toString()
                            onSaveSettings(
                                uiState.settings.copy(
                                    port = parsedPort,
                                    proxyUrl = proxyInput.trim(),
                                    webPassword = passwordInput.trim(),
                                    installDir = dirInput.trim().ifBlank { "\$HOME/aistudio-api" }
                                )
                            )
                            expanded = false
                        },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text("保存")
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))
                    Text(
                        text = "安全密钥（防公司/公共 Wi-Fi 盗刷额度）",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = if (uiState.service.apiKeys.isEmpty()) {
                            "当前未设置 API 访问密钥（/v1beta 接口免密开放）。在公共网络下建议设置安全密钥。"
                        } else {
                            "已启用 ${uiState.service.apiKeys.size} 个 API 访问密钥（需带密钥才能调用反代）。"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    uiState.service.apiKeys.forEach { item ->
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 10.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = item.name,
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    Text(
                                        text = item.key,
                                        style = MaterialTheme.typography.labelSmall,
                                        fontFamily = FontFamily.Monospace,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                IconButton(onClick = { onCopyText("API 密钥", item.key) }) {
                                    Icon(
                                        Icons.Filled.ContentCopy,
                                        contentDescription = "复制密钥",
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                                IconButton(onClick = { onDeleteApiKey(item.key) }) {
                                    Icon(
                                        Icons.Filled.DeleteOutline,
                                        contentDescription = "删除密钥",
                                        tint = MaterialTheme.colorScheme.error,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        }
                    }
                    FilledTonalButton(
                        onClick = onOpenSecurityKeys,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(Icons.Filled.Key, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("设置安全密钥（管理密码 + API 密钥）", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))
                    OutlinedButton(
                        onClick = { onCopyActionCommand(TermuxAction.INSTALL_AND_START) },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(Icons.Filled.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("复制部署命令")
                    }
                    TextButton(
                        onClick = { TermuxBridge.openTermux(context) },
                        modifier = Modifier.align(Alignment.End)
                    ) {
                        Icon(Icons.Filled.Terminal, contentDescription = null, modifier = Modifier.size(14.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("打开 Termux")
                    }
                }
            }
        }
    }
}

@Composable
private fun RestartProxyCard(
    uiState: MainUiState,
    onSaveTavernCommand: (String) -> Boolean,
    onClearTavernCommand: () -> Unit,
    onOpenTermux: () -> Unit,
    onOpenTermuxOverlaySettings: () -> Unit,
    onProxyAction: (TermuxAction) -> Unit,
    onCopyProxyStart: () -> Unit
) {
    val savedCommand = uiState.tavernStartCommand
    var isEditing by rememberSaveable { mutableStateOf(false) }
    var draftCommand by rememberSaveable(savedCommand) { mutableStateOf(savedCommand) }
    var showClearConfirm by remember { mutableStateOf(false) }
    var showStopConfirm by remember { mutableStateOf(false) }
    var showTooLongError by remember { mutableStateOf(false) }
    val showInputArea = savedCommand.isEmpty() || isEditing
    val isConfirmedOffline = uiState.deploySucceeded && uiState.activeProxyAction == null &&
        uiState.visibleProxyStartId == null && uiState.service.health == ProxyHealthState.CONFIRMED_OFFLINE
    val cardColors = if (isConfirmedOffline) {
        CardDefaults.elevatedCardColors(containerColor = Color(0xFFFFF1F2))
    } else {
        CardDefaults.elevatedCardColors()
    }

    if (showClearConfirm) {
        AlertDialog(
            onDismissRequest = { showClearConfirm = false },
            title = { Text("清除已保存的酒馆启动指令？") },
            confirmButton = {
                Button(
                    onClick = {
                        showClearConfirm = false
                        isEditing = false
                        showTooLongError = false
                        onClearTavernCommand()
                    }
                ) {
                    Text("清除指令")
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearConfirm = false }) {
                    Text("取消")
                }
            }
        )
    }

    if (showStopConfirm) {
        AlertDialog(
            onDismissRequest = { showStopConfirm = false },
            title = { Text("停止反代") },
            text = { Text("请稍等 Termux 完成停服。如果窗口显示「按回车关闭此窗口」，再按回车。") },
            confirmButton = {
                Button(onClick = {
                    if (showStopConfirm) {
                        showStopConfirm = false
                        onProxyAction(TermuxAction.STOP_SERVICE)
                    }
                }) { Text("继续停服") }
            },
            dismissButton = {
                TextButton(onClick = { showStopConfirm = false }) { Text("取消") }
            }
        )
    }

    ElevatedCard(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = cardColors
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = "酒馆与反代",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = if (isConfirmedOffline) Color(0xFFB91C1C) else MaterialTheme.colorScheme.onSurface
            )

            if (isConfirmedOffline) {
                Text(
                    text = "反代没有在运行",
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.SemiBold,
                    color = Color(0xFFB91C1C)
                )
            }

            if (showInputArea) {
                OutlinedTextField(
                    value = draftCommand,
                    onValueChange = { next ->
                        draftCommand = next
                        showTooLongError =
                            next.toByteArray(Charsets.UTF_8).size > SettingsRepository.TAVERN_COMMAND_MAX_BYTES
                    },
                    placeholder = { Text("在这里输入你的酒馆启动指令") },
                    supportingText = {
                        Text(
                            text = if (showTooLongError) {
                                "指令过长，请缩短后再保存。"
                            } else {
                                "请填写已在 Termux 验证的酒馆启动指令。请勿填写密码或密钥。"
                            },
                            color = if (showTooLongError) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            }
                        )
                    },
                    isError = showTooLongError,
                    minLines = 2,
                    maxLines = 5,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = {
                            val tooLong = draftCommand.toByteArray(Charsets.UTF_8).size >
                                SettingsRepository.TAVERN_COMMAND_MAX_BYTES
                            if (tooLong) {
                                showTooLongError = true
                            } else if (onSaveTavernCommand(draftCommand)) {
                                showTooLongError = false
                                isEditing = false
                            }
                        },
                        enabled = draftCommand.isNotBlank(),
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text("保存指令")
                    }
                    if (savedCommand.isNotEmpty() && isEditing) {
                        OutlinedButton(
                            onClick = {
                                draftCommand = savedCommand
                                showTooLongError = false
                                isEditing = false
                            },
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Text("取消修改")
                        }
                    }
                }
            } else {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = savedCommand,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.padding(10.dp)
                    )
                }
                Text(
                    text = "请填写已在 Termux 验证的酒馆启动指令。请勿填写密码或密钥。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = {
                            draftCommand = savedCommand
                            showTooLongError = false
                            isEditing = true
                        },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text("修改指令")
                    }
                    OutlinedButton(
                        onClick = { showClearConfirm = true },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text("清除指令")
                    }
                }
            }

            val health = uiState.service.health
            OutlinedButton(
                onClick = onOpenTermux,
                enabled = uiState.environment.termuxInstalled,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("打开 Termux")
            }
            Button(
                onClick = { onProxyAction(TermuxAction.START_TAVERN) },
                enabled = !isEditing && !uiState.tavernStartPending && !uiState.deploying &&
                    uiState.dependencySetup == null && !uiState.applyingTermuxPermission,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp)
            ) {
                Text(if (uiState.tavernStartPending) "启动中…" else "启动酒馆")
            }
            uiState.tavernOperation?.result?.takeIf { it.isNotBlank() }?.let {
                Text(it, style = MaterialTheme.typography.bodySmall)
            }

            if (uiState.tavernOverlayPermissionRequired) {
                Text(TERMUX_OVERLAY_SETTINGS_HINT, style = MaterialTheme.typography.bodySmall)
                OutlinedButton(onClick = onOpenTermuxOverlaySettings, modifier = Modifier.fillMaxWidth()) {
                    Text(TERMUX_OVERLAY_SETTINGS_ACTION)
                }
            }

            val action = if (health == ProxyHealthState.ONLINE) TermuxAction.STOP_SERVICE else TermuxAction.START_SERVICE
            val label = when {
                uiState.activeProxyAction == TermuxAction.STOP_SERVICE -> "停止中…"
                uiState.activeProxyAction != null || uiState.visibleProxyStartId != null -> "启动中…"
                else -> action.title
            }
            Button(
                onClick = {
                    if (action == TermuxAction.STOP_SERVICE) showStopConfirm = true
                    else onProxyAction(action)
                },
                enabled = !uiState.deploying && uiState.activeProxyAction == null &&
                    uiState.visibleProxyStartId == null && uiState.dependencySetup == null &&
                    !uiState.applyingTermuxPermission,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp)
            ) {
                Text(label)
            }
            uiState.proxyOperation?.result?.takeIf { it.isNotBlank() }?.let {
                Text(it, style = MaterialTheme.typography.bodySmall)
            }
            OutlinedButton(
                onClick = onCopyProxyStart,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("复制启动反代命令")
            }

            if (isConfirmedOffline) {
                Surface(
                    color = Color(0xFFFFF4D6),
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "反代服务运行时必须保持VPN开启且持续运行",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFF8A6D00),
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(10.dp)
                    )
                }
            }

        }
    }
}

@Composable
private fun ServiceStatusCard(
    uiState: MainUiState,
    onRefresh: () -> Unit,
    onCopyText: (String, String) -> Unit,
    onOpenConsole: () -> Unit
) {
    val service = uiState.service
    val settings = uiState.settings

    val containerColor = if (service.online) {
        MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.55f)
    } else {
        MaterialTheme.colorScheme.surfaceVariant
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = containerColor)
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
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(12.dp)
                            .clip(CircleShape)
                            .background(
                                when {
                                    service.online -> Color(0xFF16A34A)
                                    !uiState.statusLoaded -> Color(0xFFF59E0B)
                                    else -> Color(0xFF94A3B8)
                                }
                            )
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = when {
                            uiState.activeProxyAction == TermuxAction.STOP_SERVICE -> "停止中…"
                            uiState.activeProxyAction == TermuxAction.START_SERVICE ||
                                uiState.activeProxyAction == TermuxAction.INSTALL_AND_START ||
                                uiState.visibleProxyStartId != null -> "启动中…"
                            else -> service.health.label
                        },
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                }

                IconButton(onClick = onRefresh) {
                    if (service.checking) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                    } else {
                        Icon(Icons.Filled.Refresh, contentDescription = "刷新状态")
                    }
                }
            }

            if (service.health == ProxyHealthState.PORT_CONFLICT) {
                Text(
                    text = ProxyHealthState.PORT_CONFLICT_MESSAGE,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            service.lastError?.let { message ->
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                StatusMetricChip(
                    label = "签名引擎",
                    value = when {
                        service.health == ProxyHealthState.CONFIRMED_OFFLINE -> "未启动"
                        !service.online || service.lastError != null && service.signerReady == null -> "-"
                        service.signerRunning == true -> "运行中"
                        service.signerReady == true -> "已就绪"
                        else -> "检测中"
                    },
                    modifier = Modifier.weight(1f)
                )
                StatusMetricChip(
                    label = "账号",
                    value = if (service.accountsLoaded) "${service.accounts.size}" else "-",
                    modifier = Modifier.weight(1f)
                )
                StatusMetricChip(
                    label = "模型",
                    value = if (service.modelsLoaded) "${service.models.size}" else "-",
                    modifier = Modifier.weight(1f)
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    FilledTonalButton(
                        onClick = { onCopyText("通用地址", settings.localBaseUrl) },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(10.dp),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 10.dp)
                    ) {
                        Icon(Icons.Filled.ContentCopy, contentDescription = null, modifier = Modifier.size(15.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("复制通用地址", textAlign = TextAlign.Center)
                    }
                    Text(
                        text = "通用地址。填入酒馆 Google AI Studio 的反代地址。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    OutlinedButton(
                        onClick = { onCopyText("Gemini 地址", "${settings.localBaseUrl}/v1beta") },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(10.dp),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 10.dp)
                    ) {
                        Text("复制 /v1beta", textAlign = TextAlign.Center)
                    }
                    Text(
                        text = "Gemini API 地址。客户端要求填写完整的 /v1beta 前缀时使用。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            if (service.online) {
                FilledTonalButton(
                    onClick = onOpenConsole,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("在浏览器打开管理面板")
                }
            }
        }
    }
}

@Composable
private fun NextStepsCard(
    uiState: MainUiState,
    onGoToAccounts: () -> Unit,
    onGoToImport: () -> Unit,
    onGoToClients: () -> Unit,
    onOpenGuide: () -> Unit,
    onConfirmClient: () -> Unit
) {
    val service = uiState.service
    if (!service.online) return

    val accountReady = uiState.hasUsableClientAccount
    val needsConfirmation = uiState.canConfirmClientConnection

    val title: String
    val desc: String
    val actionLabel: String
    val action: () -> Unit

    when {
        !accountReady -> {
            title = "下一步 ①：登录 AI Studio"
            desc = "反代服务已上线。请在『导入』页点击『登录 AI Studio』。"
            actionLabel = "前往导入页"
            action = onGoToImport
        }
        needsConfirmation -> {
            title = "测试客户端连通"
            desc = "在客户端发送一条测试消息。收到正常回复后，返回这里确认。"
            actionLabel = "查看客户端设置"
            action = onGoToClients
        }
        else -> {
            title = "账号已就绪"
            desc = "本机地址可在上方或悬浮窗复制；需要配置酒馆看「解疑」页。模型列表和额度在「账号」页查看。"
            actionLabel = "查看解疑说明"
            action = onOpenGuide
        }
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f)
        )
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = if (accountReady) Icons.Filled.CheckCircle else Icons.Filled.Info,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold
                )
            }
            Text(
                text = desc,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilledTonalButton(
                    onClick = action,
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text(actionLabel, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                TextButton(onClick = if (accountReady) onGoToAccounts else onOpenGuide) {
                    Text(if (accountReady) "查看账号" else "使用说明", maxLines = 1)
                }
            }
            if (needsConfirmation) {
                Button(onClick = onConfirmClient, modifier = Modifier.fillMaxWidth()) {
                    Text("确认已连通")
                }
            }
        }
    }
}

@Composable
private fun RuntimeRecommendationsCard(
    report: RuntimeReport?,
    action: RuntimeAction?,
    queryFailed: Boolean,
    feedback: String?,
    feedbackAction: RuntimeAction?,
    onAction: (RuntimeAction) -> Unit,
    onOpenBatterySettings: () -> Unit
) {
    val typography = MaterialTheme.typography
    val canOperate = action == null
    ElevatedCard(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.elevatedCardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text("Termux保活建议", style = typography.titleLarge, fontWeight = FontWeight.Bold)
            HorizontalDivider()
            Text("锁后台", style = typography.titleMedium, fontWeight = FontWeight.Bold)
            Text("打开最近任务，在 Termux 卡片菜单中选择『锁定』。部分手机没有此选项。", style = typography.bodyMedium)
            HorizontalDivider()
            Text("电池设置", style = typography.titleMedium)
            Text("在 Termux 的应用信息中打开电池设置，选择『无限制』或允许后台活动。", style = typography.bodyMedium)
            OutlinedButton(onClick = onOpenBatterySettings) {
                Icon(Icons.Filled.BatteryChargingFull, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("打开电池设置")
            }
            HorizontalDivider()
            Text("唤醒锁", style = typography.titleMedium)
            Text(
                "在手机「设置 → 通知 → 应用通知 → Termux」中允许通知。运行 Termux 后，下拉并展开 Termux 通知，点击『Acquire wakelock』开启或『Release wakelock』关闭。按钮名称以手机显示为准。",
                style = typography.bodyMedium
            )
            Text(
                "安装后，启动 Termux 或反代时会自动申请唤醒锁。卸载只取消自动申请。需要释放当前锁时，请在 Termux 通知栏关闭。",
                style = typography.bodyMedium
            )
            report?.wakeInstalled?.let { installed ->
                OutlinedButton(onClick = {
                    onAction(if (installed) RuntimeAction.UNINSTALL_WAKE else RuntimeAction.INSTALL_WAKE)
                }, enabled = canOperate) {
                    Text(if (installed) "卸载唤醒锁" else "安装唤醒锁")
                }
            }
            val wakeFeedback = feedbackAction == RuntimeAction.INSTALL_WAKE || feedbackAction == RuntimeAction.UNINSTALL_WAKE
            if (wakeFeedback && feedback != null) Text(feedback, style = typography.bodyMedium)

            val stage = report?.install
            if (stage != RuntimeInstall.OTHER) {
                HorizontalDivider()
                Text("静音保活", style = typography.titleMedium)
                Text("可选功能，按需启用。", style = typography.bodyMedium)
                val installing = action == RuntimeAction.INSTALL_MPV || stage == RuntimeInstall.INSTALLING_MPV
                if (installing) {
                    Text(
                        "Termux 正在安装 mpv，可能需要几分钟。请保持 VPN 连接和 Termux 运行，可先使用其他 App，安装完成后返回这里继续。",
                        style = typography.bodyMedium
                    )
                } else {
                    when (stage) {
                        RuntimeInstall.NEEDS_MPV, RuntimeInstall.MPV_FAILED -> {
                            if (report?.mpvAvailable == false) {
                                Text("请先连接 VPN，再点击「安装 mpv」。", style = typography.bodyMedium)
                            }
                            OutlinedButton(onClick = { onAction(RuntimeAction.INSTALL_MPV) }, enabled = canOperate) {
                                Text(if (stage == RuntimeInstall.MPV_FAILED) "重试安装 mpv" else "安装 mpv")
                            }
                        }
                        RuntimeInstall.NEEDS_SCRIPT -> {
                            Text("mpv 已安装。点击「合一保活脚本」继续。", style = typography.bodyMedium)
                            OutlinedButton(onClick = { onAction(RuntimeAction.PREPARE) }, enabled = canOperate) {
                                Text("合一保活脚本")
                            }
                        }
                        RuntimeInstall.NEEDS_AUTOSTART -> {
                            OutlinedButton(onClick = { onAction(RuntimeAction.AUTOSTART) }, enabled = canOperate) {
                                Text("自启动")
                            }
                        }
                        RuntimeInstall.INSTALLED -> {
                            val playbackText = when {
                                report?.playback == RuntimePlayback.ON && report.silentEnabled == true ->
                                    "静音保活已开启 · 正在播放"
                                report?.playback == RuntimePlayback.OFF && report.silentEnabled == false -> "已关闭"
                                else -> "暂无法确认播放状态"
                            }
                            Text(playbackText, style = typography.bodyMedium)
                            if (report?.wakeRefreshOk == false) {
                                Text("唤醒锁刷新失败。请在 Termux 通知中检查唤醒锁。", style = typography.bodyMedium)
                            }
                            val toggle = if (report?.silentEnabled == true) RuntimeAction.SILENT_OFF else RuntimeAction.SILENT_ON
                            OutlinedButton(
                                onClick = { onAction(toggle) },
                                enabled = canOperate && report?.allows(toggle) == true
                            ) {
                                Text(if (toggle == RuntimeAction.SILENT_OFF) "关闭" else "开启")
                            }
                            OutlinedButton(onClick = { onAction(RuntimeAction.UNINSTALL) }, enabled = canOperate) {
                                Text("卸载")
                            }
                        }
                        RuntimeInstall.REMOVE_PENDING -> {
                            OutlinedButton(onClick = { onAction(RuntimeAction.UNINSTALL) }, enabled = canOperate) {
                                Text("卸载")
                            }
                        }
                        RuntimeInstall.EXTERNAL -> {
                            Text("已检测到现有 mpv 保活", style = typography.bodyMedium)
                            Text(
                                if (report?.playback == RuntimePlayback.ON) "正在播放" else "暂无法确认播放状态",
                                style = typography.bodyMedium
                            )
                        }
                        RuntimeInstall.UNKNOWN, null -> {
                            Text(
                                if (stage == null && !queryFailed && action == null) "正在检测…"
                                else "暂无法确认静音保活状态",
                                style = typography.bodyMedium
                            )
                        }
                        RuntimeInstall.INSTALLING_MPV, RuntimeInstall.OTHER -> Unit
                    }
                }
                val message = when {
                    !wakeFeedback && feedback != null && !installing -> feedback
                    stage == RuntimeInstall.MPV_FAILED -> MPV_INSTALL_FAILED
                    stage == RuntimeInstall.REMOVE_PENDING -> SILENT_UNINSTALL_FAILED
                    queryFailed && canOperate -> "请检查 Termux 外部调用授权后再试。"
                    else -> null
                }
                if (message != null) Text(message, style = typography.bodyMedium)
                if (queryFailed || stage == RuntimeInstall.UNKNOWN || installing ||
                    (stage == RuntimeInstall.INSTALLED && report?.playback == RuntimePlayback.UNKNOWN)
                ) {
                    TextButton(onClick = { onAction(RuntimeAction.STATUS) }, enabled = canOperate) {
                        Text("重新检测")
                    }
                }
            }
        }
    }
}

@Composable
private fun StatusMetricChip(
    label: String,
    value: String,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.85f)
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            horizontalAlignment = Alignment.Start
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = value,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun ChecklistRow(
    ok: Boolean,
    title: String,
    subtitle: String
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.Top
    ) {
        Icon(
            imageVector = if (ok) Icons.Filled.CheckCircle else Icons.Filled.Warning,
            contentDescription = null,
            tint = if (ok) Color(0xFF16A34A) else Color(0xFFD97706),
            modifier = Modifier
                .padding(top = 2.dp)
                .size(20.dp)
        )
        Spacer(modifier = Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
