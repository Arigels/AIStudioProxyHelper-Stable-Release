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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.aistudio.proxyhelper.data.ProxyHealthState
import com.aistudio.proxyhelper.data.ProxySettings
import com.aistudio.proxyhelper.net.LogCollector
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SetupScreen(
    uiState: MainUiState,
    onConfirmClient: () -> Unit,
    onRuntimeAction: (RuntimeAction) -> Unit,
    onRequestTermuxPermission: () -> Unit,
    onConfigureTermux: () -> Unit,
    onOpenTermux: () -> Unit,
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
    onLaunchTavernAndProxy: () -> Unit,
    onToggleOverlay: () -> Unit,
    onOpenSecurityKeys: () -> Unit,
    onDeleteApiKey: (String) -> Unit
) {
    val context = LocalContext.current
    val env = uiState.environment
    var selectedOutputId by rememberSaveable { mutableStateOf<String?>(null) }
    fun triggerAction(action: TermuxAction) {
        when {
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
            onLaunchTavernAndProxy = onLaunchTavernAndProxy,
            onProxyAction = ::triggerAction,
            onViewOutput = { selectedOutputId = it }
        )
        RecentOperationOutput(uiState, selectedOutputId) { selectedOutputId = it }
        if (uiState.clientConnectionConfirmed) {
            RuntimeRecommendationsCard(
                report = uiState.runtimeReport,
                action = uiState.runtimeAction,
                feedback = uiState.runtimeFeedback,
                outputId = uiState.operations.firstOrNull { it.id == uiState.runtimeOutputId && it.failed }?.id,
                installFailure = uiState.runtimeInstallFailure,
                installOutputId = uiState.operations.firstOrNull {
                    it.id == uiState.runtimeInstallFailure?.outputId && it.failed
                }?.id,
                onViewOutput = { selectedOutputId = it },
                onAction = onRuntimeAction,
                onOpenBatterySettings = { EnvironmentChecker.openTermuxAppDetails(context) }
            )
        }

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
            if (!service.online && dependencySetup == null && (!deployed || uiState.deploying)) {
                Text(uiState.deployMessage.ifBlank { "点击「一键部署反代」后，将打开 Termux 显示部署进度。请保持 Termux 在前台，部署完成后返回反代助手。" })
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
        "请确认网络能正常访问 Google，再到「导入」页重新登录 AI Studio 或导入 Cookie。"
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
                    OutlinedButton(
                        onClick = { onCopyActionCommand(TermuxAction.START_SERVICE) },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("复制启动命令") }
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
private fun RecentOperationOutput(
    uiState: MainUiState,
    selectedId: String?,
    onSelect: (String?) -> Unit
) {
    val outputs by LogCollector.operationOutputs.collectAsState()
    val latest = uiState.operations.firstOrNull()
    val failure = uiState.operations.firstOrNull { it.failed }
    val selected = uiState.operations.firstOrNull { it.id == selectedId }

    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text("最近操作输出", style = MaterialTheme.typography.titleMedium)
            if (latest == null) {
                Text("暂无操作输出")
            } else {
                Text(latest.result)
                TextButton(onClick = { onSelect(latest.id) }) {
                    Text("查看本次输出")
                }
                if (failure != null && failure.id != latest.id) {
                    Text(failure.result)
                    TextButton(onClick = { onSelect(failure.id) }) {
                        Text("查看本次输出")
                    }
                }
            }
        }
    }
    if (selected != null) {
        val output = outputs[selected.id]
        val time = java.text.DateFormat.getDateTimeInstance().format(java.util.Date(selected.time))
        AlertDialog(
            onDismissRequest = { onSelect(null) },
            title = { Text(selected.title) },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text("操作时间 $time")
                    Text("结果 ${selected.result}")
                    val exitCode = output?.exitCode ?: selected.exitCode
                    Text(if (exitCode == null) "尚未收到退出码" else "退出码 $exitCode")
                    Text(output?.lines.orEmpty().joinToString("\n").ifBlank { "暂无本次输出" })
                }
            },
            confirmButton = { TextButton(onClick = { onSelect(null) }) { Text("关闭") } }
        )
    }
}


@Composable
private fun RestartProxyCard(
    uiState: MainUiState,
    onSaveTavernCommand: (String) -> Boolean,
    onClearTavernCommand: () -> Unit,
    onLaunchTavernAndProxy: () -> Unit,
    onProxyAction: (TermuxAction) -> Unit,
    onViewOutput: (String) -> Unit
) {
    val context = LocalContext.current
    val savedCommand = uiState.tavernStartCommand
    var isEditing by rememberSaveable { mutableStateOf(false) }
    var draftCommand by rememberSaveable(savedCommand) { mutableStateOf(savedCommand) }
    var showClearConfirm by remember { mutableStateOf(false) }
    var showTooLongError by remember { mutableStateOf(false) }
    val showInputArea = savedCommand.isEmpty() || isEditing
    val isConfirmedOffline = uiState.deploySucceeded &&
        uiState.proxyHealthState == ProxyHealthState.CONFIRMED_OFFLINE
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
                        enabled = draftCommand.isNotBlank() && !uiState.tavernLaunchBusy,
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
                            enabled = !uiState.tavernLaunchBusy,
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
                        enabled = !uiState.tavernLaunchBusy,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text("修改指令")
                    }
                    OutlinedButton(
                        onClick = { showClearConfirm = true },
                        enabled = !uiState.tavernLaunchBusy,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text("清除指令")
                    }
                }
            }

            if (savedCommand.isNotEmpty() && uiState.deploySucceeded && uiState.statusLoaded) {
                Button(
                    onClick = onLaunchTavernAndProxy,
                    enabled = !isEditing && !uiState.tavernLaunchBusy && uiState.activeProxyAction == null && !uiState.deploying,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    if (uiState.tavernLaunchBusy) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onPrimary
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                    }
                    Text("启动酒馆和反代")
                }
            }

            val health = uiState.proxyHealthState
            val action = when {
                health == ProxyHealthState.ONLINE -> TermuxAction.STOP_SERVICE
                uiState.deploySucceeded || uiState.hasDeployed -> TermuxAction.START_SERVICE
                else -> TermuxAction.INSTALL_AND_START
            }
            val label = when (uiState.activeProxyAction) {
                TermuxAction.STOP_SERVICE -> "停止中…"
                TermuxAction.START_SERVICE, TermuxAction.INSTALL_AND_START -> "启动中…"
                else -> when (action) {
                    TermuxAction.STOP_SERVICE -> "停止反代"
                    TermuxAction.START_SERVICE -> "启动反代"
                    else -> "一键部署反代"
                }
            }
            val canControl = health == ProxyHealthState.ONLINE || health == ProxyHealthState.CONFIRMED_OFFLINE
            Button(
                onClick = { onProxyAction(action) },
                enabled = canControl && !uiState.deploying && !uiState.checkingTermux &&
                    uiState.activeProxyAction == null && !uiState.tavernLaunchBusy &&
                    uiState.dependencySetup == null && !uiState.applyingTermuxPermission &&
                    (!uiState.environment.termuxRunCommandGranted ||
                        uiState.termuxExternalCall == TermuxExternalCallState.READY),
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp)
            ) {
                Text(label)
            }
            val healthMessage = when {
                !uiState.statusLoaded -> "正在确认反代状态…"
                health == ProxyHealthState.PORT_CONFLICT -> "端口响应异常，请检查是否被其他服务占用。"
                health == ProxyHealthState.UNKNOWN -> "反代状态待确认，请查看本次输出。"
                else -> null
            }
            if (healthMessage != null) Text(healthMessage, style = MaterialTheme.typography.bodySmall)

            uiState.tavernStatusText?.let { statusText ->
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.75f),
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = statusText,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(10.dp)
                    )
                }
            }

            val tavernFailureId = uiState.operations.firstOrNull { it.id == uiState.tavernOutputId && it.failed }?.id
            if (tavernFailureId != null) {
                TextButton(onClick = { onViewOutput(tavernFailureId) }) { Text("查看本次输出") }
            }

            uiState.proxyLaunchStatusText?.let { proxyStatusText ->
                Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.6f),
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = proxyStatusText,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(10.dp)
                    )
                }
            }
            val proxyFailureId = uiState.operations.firstOrNull { it.id == uiState.tavernProxyOutputId && it.failed }?.id
            if (proxyFailureId != null) {
                TextButton(onClick = { onViewOutput(proxyFailureId) }) { Text("查看本次输出") }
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
                            service.online -> "反代服务正在运行"
                            !uiState.statusLoaded -> "正在确认反代服务状态…"
                            else -> "未检测到反代服务，端口 ${settings.port} 未监听"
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

            if (!service.online && !uiState.statusLoaded && uiState.lastOnlineAt > 0L) {
                Text(
                    text = "上次运行：在线，正在确认…",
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
                        !service.online -> "未启动"
                        service.signerRunning == true -> "运行中"
                        service.signerReady == true -> "已就绪"
                        else -> "检测中"
                    },
                    modifier = Modifier.weight(1f)
                )
                StatusMetricChip(
                    label = "账号",
                    value = if (service.online) "${service.accounts.size}" else "-",
                    modifier = Modifier.weight(1f)
                )
                StatusMetricChip(
                    label = "模型",
                    value = if (service.online) "${service.models.size}" else "-",
                    modifier = Modifier.weight(1f)
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))

            AddressCopyRow(
                label = "本机代理地址（填进酒馆用）",
                url = settings.localBaseUrl,
                onCopy = { onCopyText("本机地址", settings.localBaseUrl) }
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilledTonalButton(
                    onClick = { onCopyText("代理地址", settings.localBaseUrl) },
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Icon(Icons.Filled.ContentCopy, contentDescription = null, modifier = Modifier.size(15.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("复制地址", maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                OutlinedButton(
                    onClick = { onCopyText("Gemini 地址", "${settings.localBaseUrl}/v1beta") },
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Text("复制 /v1beta", maxLines = 1, overflow = TextOverflow.Ellipsis)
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
            title = "下一步 ①：登录 AI Studio 或导入 Cookie"
            desc = "反代服务已上线。请在「导入」页登录 AI Studio 或导入 Cookie。"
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
    feedback: String?,
    outputId: String?,
    installFailure: RuntimeInstallFailure?,
    installOutputId: String?,
    onViewOutput: (String) -> Unit,
    onAction: (RuntimeAction) -> Unit,
    onOpenBatterySettings: () -> Unit
) {
    val typography = MaterialTheme.typography
    val checking = action != null
    ElevatedCard(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.elevatedCardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text("后台运行建议", style = typography.titleLarge, fontWeight = FontWeight.Bold)
            Text("按需设置以下选项，减少 Termux 在后台被挂起的情况。", style = typography.bodyMedium)
            HorizontalDivider()
            Text("锁后台", style = typography.titleSmall)
            Text("打开手机的最近任务，在 Termux 卡片菜单中选择「锁定」。部分手机没有此选项。", style = typography.bodySmall)
            OutlinedButton(onClick = onOpenBatterySettings) {
                Icon(Icons.Filled.BatteryChargingFull, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("电池无限制")
            }
            Text("在 Termux 的应用信息中打开电池设置，选择「无限制」或允许后台活动。", style = typography.bodySmall)
            HorizontalDivider()
            Text("唤醒锁", style = typography.titleSmall)
            Text("默认随 Termux 启动，可能增加耗电。关闭会释放 Termux 共用的唤醒锁。", style = typography.bodySmall)
            report?.wakeEnabled?.let { enabled ->
                Text(if (enabled) "自动启动已开启" else "自动启动已关闭", style = typography.bodySmall)
                OutlinedButton(
                    onClick = { onAction(if (enabled) RuntimeAction.WAKE_OFF else RuntimeAction.WAKE_ON) },
                    enabled = !checking
                ) { Text(if (enabled) "关闭唤醒锁" else "重新开启唤醒锁") }
            }
            HorizontalDivider()
            Text("静音保活", style = typography.titleSmall)
            Text("默认随 Termux 启动，由 Termux 循环播放静音音轨，可能增加耗电。", style = typography.bodySmall)
            val playbackText = when (if (checking) null else report?.playback) {
                RuntimePlayback.ON -> "当前运行中"
                RuntimePlayback.OFF -> "当前未运行"
                else -> "当前运行状态待确认"
            }
            Text(playbackText, style = typography.bodySmall)
            report?.silentEnabled?.let { enabled ->
                Text(if (enabled) "自动启动已开启" else "自动启动已关闭", style = typography.bodySmall)
                OutlinedButton(
                    onClick = { onAction(if (enabled) RuntimeAction.SILENT_OFF else RuntimeAction.SILENT_ON) },
                    enabled = !checking
                ) { Text(if (enabled) "关闭静音保活" else "开启静音保活") }
            }
            val progress = when {
                action == RuntimeAction.SILENT_OFF -> "正在关闭静音保活…"
                report?.install == RuntimeInstall.RUNNING -> "正在安装静音播放器…"
                checking -> "正在检查 Termux 外部调用…"
                else -> null
            }
            if (progress != null) Text(progress, style = typography.bodySmall)
            if (report?.silentEnabled == true && (report.install == RuntimeInstall.FAILED || installFailure != null)) {
                if (report.install == RuntimeInstall.FAILED && installOutputId == null) {
                    Text("静音播放器安装失败，请点击「重试安装」。", style = typography.bodySmall)
                } else if (report.install == RuntimeInstall.FAILED || installFailure?.commandFailed == true) {
                    Text(RUNTIME_INSTALL_FAILED, style = typography.bodySmall)
                }
                installFailure?.detail?.let { Text(it, style = typography.bodySmall) }
                if (installOutputId != null) {
                    TextButton(onClick = { onViewOutput(installOutputId) }) { Text("查看本次输出") }
                }
            }
            when (report?.install) {
                RuntimeInstall.PENDING -> if (report?.silentEnabled == true) {
                    OutlinedButton(onClick = { onAction(RuntimeAction.INSTALL) }, enabled = !checking) {
                        Text("安装静音播放器")
                    }
                }
                RuntimeInstall.FAILED -> if (report?.silentEnabled == true) {
                    OutlinedButton(onClick = { onAction(RuntimeAction.RETRY_INSTALL) }, enabled = !checking) {
                        Text("重试安装")
                    }
                }
                else -> Unit
            }
            if (report != null && !report.shellHookReady && report.initialized) {
                Text(
                    "无法为新开的 Termux 会话设置自动启动。从「反代」页启动反代时仍会按保存的选择执行。",
                    style = typography.bodySmall
                )
            }
            if (feedback != null) Text(feedback, style = typography.bodySmall)
            if (outputId != null) {
                TextButton(onClick = { onViewOutput(outputId) }) { Text("查看本次输出") }
            }
            if (report == null || !report.initialized || report.install == RuntimeInstall.RUNNING ||
                report.playback == RuntimePlayback.UNKNOWN || feedback != null
            ) {
                TextButton(
                    onClick = {
                        onAction(if (report?.initialized == false) RuntimeAction.INITIALIZE else RuntimeAction.STATUS)
                    },
                    enabled = !checking
                ) { Text(if (report?.initialized == false) "重试设置后台运行" else "查看执行结果") }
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
private fun AddressCopyRow(
    label: String,
    url: String,
    onCopy: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = url,
                style = MaterialTheme.typography.bodyMedium,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Medium
            )
        }
        IconButton(onClick = onCopy) {
            Icon(
                imageVector = Icons.Filled.ContentCopy,
                contentDescription = "复制 $label",
                modifier = Modifier.size(18.dp)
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
