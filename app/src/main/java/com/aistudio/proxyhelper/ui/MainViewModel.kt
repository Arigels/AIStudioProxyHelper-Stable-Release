package com.aistudio.proxyhelper.ui

import android.app.Application
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.aistudio.proxyhelper.agent.AgentConfig
import com.aistudio.proxyhelper.agent.AgentEngine
import com.aistudio.proxyhelper.agent.AgentLine
import com.aistudio.proxyhelper.agent.AgentMode
import com.aistudio.proxyhelper.data.CookiePreflight
import com.aistudio.proxyhelper.data.EnvironmentStatus
import com.aistudio.proxyhelper.data.ErrorFinding
import com.aistudio.proxyhelper.data.ImportResult
import com.aistudio.proxyhelper.data.ProxyHealthState
import com.aistudio.proxyhelper.data.ProxySettings
import com.aistudio.proxyhelper.data.PublicNetworkRisk
import com.aistudio.proxyhelper.data.RuntimeAction
import com.aistudio.proxyhelper.data.RuntimeInstall
import com.aistudio.proxyhelper.data.RuntimePlayback
import com.aistudio.proxyhelper.data.RuntimeReport
import com.aistudio.proxyhelper.data.ServiceStatus
import com.aistudio.proxyhelper.data.SettingsRepository
import com.aistudio.proxyhelper.data.TermuxAction
import com.aistudio.proxyhelper.data.TermuxOperation
import com.aistudio.proxyhelper.network.EnvironmentChecker
import com.aistudio.proxyhelper.network.NetworkJudge
import com.aistudio.proxyhelper.network.NetworkVerdict
import com.aistudio.proxyhelper.net.LogCollector
import com.aistudio.proxyhelper.data.ProgressTracker
import com.aistudio.proxyhelper.overlay.OverlayService
import com.aistudio.proxyhelper.overlay.OverlaySnapshot
import com.aistudio.proxyhelper.overlay.OverlayState
import com.aistudio.proxyhelper.network.ProxyApiClient
import com.aistudio.proxyhelper.termux.SilentKeepaliveCommands
import com.aistudio.proxyhelper.termux.TavernDispatchHandle
import com.aistudio.proxyhelper.termux.TermuxBridge
import com.aistudio.proxyhelper.termux.TermuxCommandOutcome
import com.aistudio.proxyhelper.termux.TermuxDependencyCommand
import com.aistudio.proxyhelper.termux.TermuxRuntimeResult
import com.aistudio.proxyhelper.termux.TermuxDispatchResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

enum class TermuxExternalCallState { UNKNOWN, DISABLED, UNCONFIRMED, READY }

internal enum class TermuxActionHandoff {
    WAITING, COMMAND, VPN_CONFIRMATION, NEEDS_INSTALL, NEEDS_PERMISSION, FINISHED
}

enum class DependencySetupPhase { READY, RUNNING, UNCONFIRMED, CHECKING, RECHECK }

data class DependencySetup(
    val missing: List<TermuxDependencyCommand>,
    val updated: Boolean = false,
    val phase: DependencySetupPhase = DependencySetupPhase.READY,
    val message: String = ""
) {
    val commands: List<TermuxDependencyCommand>
        get() = listOf(TermuxDependencyCommand.UPDATE) + missing
    val nextCommand: TermuxDependencyCommand?
        get() = when {
            phase != DependencySetupPhase.READY -> null
            !updated -> TermuxDependencyCommand.UPDATE
            else -> missing.firstOrNull()
        }

    fun commandStatus(command: TermuxDependencyCommand): String = when {
        command == TermuxDependencyCommand.UPDATE && updated -> "已完成"
        command == nextCommand -> ""
        else -> "等待当前步骤完成"
    }

    companion object {
        const val INSTRUCTIONS = "请按顺序点击命令，反代助手将在 Termux 中运行。"
        const val UNCONFIRMED = "尚未确认 Termux 执行结果，请查看原会话"
        const val CONFIRM_ENDED = "已确认原会话结束，可以重试"
        const val SESSION_HINT = "如果没有打开会话，请从 Termux 通知进入。"
    }
}

internal const val RUNTIME_INSTALL_FAILED = "静音播放器安装失败。"

data class RuntimeInstallFailure(
    val outputId: String,
    val detail: String?,
    val commandFailed: Boolean
)

data class MainUiState(
    val settings: ProxySettings = ProxySettings(),
    val environment: EnvironmentStatus = EnvironmentStatus(),
    val service: ServiceStatus = ServiceStatus(),
    val hasDeployed: Boolean = false,
    val checkingTermux: Boolean = false,
    val termuxExternalCall: TermuxExternalCallState = TermuxExternalCallState.UNKNOWN,
    val applyingTermuxPermission: Boolean = false,
    val environmentLoaded: Boolean = false,
    val activeProxyAction: TermuxAction? = null,
    val pendingOverlayAction: TermuxAction? = null,
    val operations: List<TermuxOperation> = emptyList(),
    val awaitingConfirmation: Boolean = false,
    val deployMessage: String = "",
    val deploying: Boolean = false,
    val dependencySetup: DependencySetup? = null,
    val deployError: String? = null,
    val agentBaseUrl: String = "",
    val agentApiKey: String = "",
    val agentModel: String = "",
    val agentUseLocal: Boolean = false,
    val agentLocalModel: String = "",
    val agentLocalKey: String = "",
    val agentRunning: Boolean = false,
    val agentFetchingModels: Boolean = false,
    val agentCustomModels: List<String> = emptyList(),
    val agentLocalModels: List<String> = emptyList(),
    val agentLines: List<AgentLine> = emptyList(),
    val agentAnswer: String? = null,
    val importingCookie: Boolean = false,
    val lastImportResult: ImportResult? = null,
    val showViewAccountsAction: Boolean = false,
    val navigateToAccountsSeq: Long = 0L,
    val snackbarMessage: String? = null,
    val showPasteDialog: Boolean = false,
    val pasteDialogCommand: String = "",
    val showVpnReminder: Boolean = false,
    val pendingDeployAction: TermuxAction? = null,
    val canDrawOverlays: Boolean = false,
    val overlayRunning: Boolean = false,
    val deploySucceeded: Boolean = false,
    val clientConnectionConfirmed: Boolean = false,
    val runtimeReport: RuntimeReport? = null,
    val runtimeAction: RuntimeAction? = null,
    val runtimeOutputId: String? = null,
    val runtimeFeedback: String? = null,
    val runtimeInstallFailure: RuntimeInstallFailure? = null,
    val publicNetworkAlert: PublicNetworkRisk? = null,
    val showSecurityKeyDialog: Boolean = false,
    val savingSecurityKeys: Boolean = false,
    val quotaChecking: Boolean = false,
    val expandedQuotaAccountIds: Set<String> = emptySet(),
    val busyAccountId: String? = null,
    /** 账号批量启用 / 停用进行中：入口按钮置灰，避免重复触发 */
    val bulkToggling: Boolean = false,
    /** 第一次服务状态请求已返回（无论在线 / 离线）；用于启动分流，不能用 checking 判断 */
    val statusLoaded: Boolean = false,
    val proxyHealthState: ProxyHealthState = ProxyHealthState.UNKNOWN,
    val tavernStartCommand: String = "",
    val tavernLaunchBusy: Boolean = false,
    val tavernStatusText: String? = null,
    val tavernOutputId: String? = null,
    val proxyLaunchStatusText: String? = null,
    val tavernProxyOutputId: String? = null,
    /** 上次确认在线的时间；0 表示从没在线过。用于首屏占位 */
    val lastOnlineAt: Long = 0L,
    /** 最近一次网络结论；null 表示网络正常或尚未判定，不显示提示 */
    val networkVerdict: NetworkVerdict? = null,
    /** 最近一次识别到的错误（只读展示用，悬浮窗与账号页共用） */
    val lastError: ErrorFinding? = null,
    val lastErrorAt: Long? = null
) {
    val hasUsableClientAccount: Boolean
        get() = service.accounts.any { it.enabled && it.isAvailable && !it.sessionExpired }

    val canConfirmClientConnection: Boolean
        get() = !clientConnectionConfirmed && deploySucceeded && statusLoaded &&
            service.online && hasUsableClientAccount
}

class MainViewModel(application: Application) : AndroidViewModel(application) {

    companion object {
        private const val ACTION_DISPATCH_POLL_INTERVAL_MS = 1500L
        private const val ACTION_DISPATCH_TIMEOUT_MS = 20_000L
        private const val PROXY_PORT_CONFLICT = "端口响应异常，请检查是否被其他服务占用。"
        private const val PROXY_UNCONFIRMED = "反代状态待确认，请查看本次输出。"
        private const val TERMUX_PROBE_UNCONFIRMED = "未收到 Termux 检测结果，请重新检测。"
        private const val DEPLOY_UNCONFIRMED = "尚未确认部署结果。请打开 Termux 查看原会话，确认原请求已结束或取消后再重试。"
        private const val RUNTIME_PERMISSION_FAILED = "现象：未能操作后台运行选项。\n原因：Termux 授权或外部调用不可用。\n下一步：返回「反代」页检查 Termux 授权后重试。"
        private const val RUNTIME_UNCONFIRMED = "现象：暂时无法确认执行结果。\n原因：Termux 未返回可核实的状态。\n下一步：打开 Termux 检查是否正常运行，再返回「反代」页查看。"
        private const val RUNTIME_COMMAND_FAILED = "现象：Termux 未能完成操作。\n原因：后台命令执行失败。\n下一步：打开 Termux 检查环境，返回后重试。"
        private const val TAVERN_CHECKING_AND_DISPATCHING = "正在检查 Termux 并启动酒馆…"
        private const val TAVERN_DISPATCHED = "已发送酒馆启动指令，正在等待结果。"
        private const val TAVERN_ALREADY_RUNNING = "酒馆启动任务正在运行，请在酒馆页面确认是否可用。"
        private const val TAVERN_EXITED_ZERO = "酒馆启动指令执行完成。"
        private const val TAVERN_START_FAILED = "酒馆启动指令执行失败，请查看本次输出。"
        private const val TAVERN_TERMUX_NOT_READY =
            "现象：未能调用 Termux。\n原因：可能尚未安装 Termux、授予权限或启用外部调用。\n下一步：在「反代」页点击「申请 Termux 调用」完成检查，再重试。"
        private const val TAVERN_RESULT_UNCONFIRMED = "未收到酒馆启动结果，请查看本次输出。"
        private const val PROXY_ALREADY_ONLINE = "反代已在线，继续使用当前服务。"
        private const val PROXY_STARTING = "正在启动反代，等待服务上线。"
        private const val PROXY_ONLINE_CONFIRMED = "反代服务已上线。"
        private const val PROXY_UNKNOWN_NOT_STARTED =
            "现象：暂时无法确认反代状态。\n原因：本次状态检查没有明确结果。\n下一步：返回反代页查看状态后再试。"
        private const val PROXY_START_UNCONFIRMED =
            "现象：未能确认反代已上线。\n原因：反代可能仍在启动，或 Termux 中出现错误。\n下一步：打开 Termux 查看运行情况。"
    }

    private val settingsRepo = SettingsRepository(application)
    private val dependencyPrefs = application.getSharedPreferences("termux_dependency_setup", Context.MODE_PRIVATE)
    private val apiClient = ProxyApiClient()
    private var acknowledgedNetworkKey: String? = null
    var foreground = false
        set(value) {
            field = value
            if (!value && settingsRepo.deploymentId.startsWith("manual-")) {
                settingsRepo.recordDeploymentSignal(settingsRepo.deploymentId, "started")
            }
        }

    private var runtimeJob: Job? = null
    private var runtimeInstallJob: Job? = null
    // 这些序号只在 ViewModel 的主线程协程里读写。
    private var serviceSnapshotSequence = 0L
    private var appliedServiceSnapshotSequence = 0L
    private var quotaDetectionSequence = 0L
    private var dependencyJob: Job? = null
    private var tavernResultJob: Job? = null
    private var proxyLaunchJob: Job? = null
    private var activeTavernHandle: TavernDispatchHandle? = null
    private var tavernOperationSeq: Long = 0L
    private var deploymentSettings: ProxySettings? = null
    private var deploymentPermissionGeneration: Long? = null

    private val _uiState = MutableStateFlow(
        MainUiState(
            settings = settingsRepo.load(),
            lastOnlineAt = settingsRepo.lastOnlineAt,
            environment = EnvironmentChecker.inspect(application),
            hasDeployed = settingsRepo.hasDeployed,
            dependencySetup = OverlayState.dependencySetup ?: restorePendingDependency(),
            deploying = settingsRepo.deploymentId.isNotEmpty(),
            awaitingConfirmation = settingsRepo.deploymentId.isNotEmpty(),
            deployMessage = if (settingsRepo.deploymentId.isEmpty()) "" else DEPLOY_UNCONFIRMED,
            agentBaseUrl = settingsRepo.agentBaseUrl,
            agentApiKey = settingsRepo.agentApiKey,
            agentModel = settingsRepo.agentModel,
            agentUseLocal = settingsRepo.agentUseLocal,
            agentLocalModel = settingsRepo.agentLocalModel,
            agentLocalKey = settingsRepo.agentLocalKey,
            canDrawOverlays = android.provider.Settings.canDrawOverlays(application),
            overlayRunning = OverlayService.isRunning,
            deploySucceeded = settingsRepo.deploySucceeded,
            clientConnectionConfirmed = settingsRepo.clientConnectionConfirmed,
            tavernStartCommand = settingsRepo.getTavernStartCommand()
        )
    )
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

    private val _manualImportDraft = MutableStateFlow("")
    val manualImportDraft: StateFlow<String> = _manualImportDraft.asStateFlow()

    fun updateManualImportDraft(text: String) {
        _manualImportDraft.value = text
    }

    init {
        OverlayState.dependencyOwner = this
        OverlayState.dependencySetup = _uiState.value.dependencySetup
        if (!settingsRepo.hasImportedAccount &&
            application.getSharedPreferences("aistudio_tutorial", Context.MODE_PRIVATE)
                .getBoolean("cookie_done", false)
        ) {
            settingsRepo.hasImportedAccount = true
        }
        startStatusPolling()
        viewModelScope.launch {
            OverlayState.lastErrorState.collect { (finding, at) ->
                _uiState.update { it.copy(lastError = finding, lastErrorAt = at) }
            }
        }
    }

    private fun startStatusPolling() {
        viewModelScope.launch {
            var round = 0
            while (isActive) {
                if (round == 0) {
                    // 首屏先进「正在确认」，用上次已知在线状态做占位
                    _uiState.update {
                        it.copy(
                            service = it.service.copy(checking = true),
                            lastOnlineAt = settingsRepo.lastOnlineAt
                        )
                    }
                    // 轻量探测成功即先判在线，明细交给下面的深抓补齐
                    val settings = _uiState.value.settings
                    if (settingsRepo.deploymentId.isEmpty() && apiClient.probeHealth(settings) &&
                        settingsRepo.deploymentId.isEmpty() && !blocksServicePolling() &&
                        settings === _uiState.value.settings && appliedServiceSnapshotSequence == 0L
                    ) {
                        _uiState.update {
                            it.copy(
                                service = it.service.copy(online = true, checking = true),
                                statusLoaded = true,
                                proxyHealthState = ProxyHealthState.ONLINE
                            )
                        }
                    }
                }
                if (termuxProbePending) checkTermuxExternalCall()
                refreshServiceStatus(silent = true)
                // 同步刷新悬浮窗授权与运行状态：用户从系统设置返回后界面立即切换为「开启/关闭」
                val canDraw = android.provider.Settings.canDrawOverlays(getApplication())
                val running = OverlayService.isRunning && canDraw
                if (_uiState.value.canDrawOverlays != canDraw || _uiState.value.overlayRunning != running) {
                    _uiState.update { it.copy(canDrawOverlays = canDraw, overlayRunning = running) }
                }
                round++
                // 前 3 次 1.5 秒，稳定后回到 6 秒
                delay(if (round < 3) 1500L else 6000L)
            }
        }
    }

    private var lastVerdictAt = 0L

    /** 网络结论只在手动刷新或刚掉线时判一次，60 秒内不重复；不做定时轮询。 */
    private fun judgeNetworkOnce() {
        val now = System.currentTimeMillis()
        if (now - lastVerdictAt < 60_000L) return
        lastVerdictAt = now
        viewModelScope.launch {
            val verdict = NetworkJudge.judge(getApplication(), _uiState.value.settings)
            _uiState.update { it.copy(networkVerdict = verdict) }
        }
    }

    private var termuxPermissionGeneration = 0L
    private var termuxProbePending = false

    fun refreshEnvironment(): EnvironmentStatus {
        val ctx = getApplication<Application>()
        val env = EnvironmentChecker.inspect(ctx)
        val canDraw = android.provider.Settings.canDrawOverlays(ctx)
        val running = OverlayService.isRunning && canDraw
        val available = env.termuxInstalled && env.termuxRunCommandGranted
        val previous = _uiState.value.environment
        if (!available && previous.termuxInstalled && previous.termuxRunCommandGranted) {
            termuxPermissionGeneration++
            termuxProbePending = false
            interruptDependencyWait()
        }
        _uiState.update {
            it.copy(
                environment = env,
                canDrawOverlays = canDraw,
                overlayRunning = running,
                termuxExternalCall = if (available) it.termuxExternalCall else TermuxExternalCallState.UNKNOWN,
                environmentLoaded = true
            )
        }
        return env
    }

    fun setTermuxPermissionRequest(inProgress: Boolean) {
        _uiState.update { it.copy(applyingTermuxPermission = inProgress) }
    }

    fun checkTermuxExternalCall() {
        val env = refreshEnvironment()
        if (!env.termuxInstalled || !env.termuxRunCommandGranted) {
            termuxProbePending = false
            return
        }
        val state = _uiState.value
        if (state.checkingTermux) return
        if (state.activeProxyAction != null || dependencyJob?.isActive == true ||
            settingsRepo.deploymentId.isNotEmpty()
        ) {
            termuxProbePending = true
            return
        }

        termuxProbePending = false
        val ctx = getApplication<Application>()
        val generation = termuxPermissionGeneration
        _uiState.update { it.copy(checkingTermux = true) }
        viewModelScope.launch {
            try {
                val probe = probeTermuxExternalCall(ctx, java.util.UUID.randomUUID().toString())
                recordTermuxProbe(probe, generation)
            } finally {
                _uiState.update { it.copy(checkingTermux = false) }
                if (generation != termuxPermissionGeneration) checkTermuxExternalCall()
            }
        }
    }

    private fun recordTermuxProbe(probe: TermuxProbeOutcome, generation: Long) {
        if (generation != termuxPermissionGeneration || !probe.env.termuxRunCommandGranted) return
        val status = when {
            probe.externalReady -> TermuxExternalCallState.READY
            probe.externalDisabled -> TermuxExternalCallState.DISABLED
            else -> TermuxExternalCallState.UNCONFIRMED
        }
        _uiState.update { it.copy(termuxExternalCall = status) }
    }

    fun toggleOverlay() {
        val ctx = getApplication<Application>()
        val canDraw = android.provider.Settings.canDrawOverlays(ctx)
        if (!canDraw) {
            val ok = EnvironmentChecker.openOverlayPermissionSettings(ctx)
            if (!ok) {
                showMessage("打不开悬浮窗授权页，请在系统设置里手动找到「显示在其他应用上层」")
            }
            return
        }
        if (OverlayService.isRunning) {
            OverlayService.stop(ctx)
            settingsRepo.overlayDesired = false
            _uiState.update { it.copy(canDrawOverlays = true, overlayRunning = false) }
        } else {
            OverlayService.start(ctx)
            settingsRepo.overlayDesired = true
            _uiState.update { it.copy(canDrawOverlays = true, overlayRunning = true) }
        }
    }

    private fun acceptServiceSnapshot(sequence: Long, settings: ProxySettings): Boolean {
        if (sequence <= appliedServiceSnapshotSequence || settings !== _uiState.value.settings) {
            return false
        }
        appliedServiceSnapshotSequence = sequence
        return true
    }

    private fun blocksServicePolling(): Boolean =
        _uiState.value.activeProxyAction.let { it == TermuxAction.START_SERVICE || it == TermuxAction.STOP_SERVICE }

    fun refreshServiceStatus(silent: Boolean = false) {
        if (blocksServicePolling()) return
        viewModelScope.launch {
            if (!silent) {
                _uiState.update { it.copy(service = it.service.copy(checking = true)) }
            }
            val currentSettings = _uiState.value.settings
            val wasOnline = _uiState.value.service.online
            val attempt = settingsRepo.deploymentId
            val sequence = ++serviceSnapshotSequence
            val status = apiClient.fetchServiceStatus(currentSettings)
            if (attempt != settingsRepo.deploymentId || currentSettings !== _uiState.value.settings) return@launch
            if (sequence <= appliedServiceSnapshotSequence) return@launch
            if (blocksServicePolling()) return@launch
            if (attempt.isNotEmpty()) reconcileDeployment(attempt, currentSettings, status.health)
            val reconciledAttempt = settingsRepo.deploymentId
            if (reconciledAttempt.isNotEmpty() && status.online) return@launch
            if (!acceptServiceSnapshot(sequence, currentSettings)) return@launch
            if (status.online && attempt.isEmpty()) {
                // 空闲时识别升级前或手动运行的既有服务。部署中由该次回执和探测共同确认。
                if (!_uiState.value.service.online) {
                    LogCollector.append("[部署] verified online port=${currentSettings.port}")
                }
                settingsRepo.hasDeployed = true
                settingsRepo.deploySucceeded = true
                OverlayState.deployStartedAt = 0L
            }
            _uiState.update {
                it.copy(
                    service = status,
                    statusLoaded = true,
                    proxyHealthState = status.health,
                    networkVerdict = if (status.online) null else it.networkVerdict,
                    hasDeployed = settingsRepo.hasDeployed,
                    deploySucceeded = settingsRepo.deploySucceeded
                )
            }
            if (status.online) {
                settingsRepo.lastOnlineAt = System.currentTimeMillis()
                if (status.accounts.isNotEmpty()) {
                    markImportConfirmed()
                }
            }
            if (!status.online && (!silent || wasOnline)) {
                judgeNetworkOnce()
            }
            updateOverlaySnapshot(status)
        }
    }

    private fun updateOverlaySnapshot(status: ServiceStatus) {
        val ctx = getApplication<Application>()
        val termuxInstalled = EnvironmentChecker.isTermuxInstalled(ctx)
        val phase = ProgressTracker.analyze(LogCollector.getLog(200))
        val visibleError = if (status.online) null else phase.error
        val state = _uiState.value
        val verdict = state.networkVerdict
        val guidance = when {
            status.online && status.accounts.isEmpty() ->
                "反代服务已上线。请在「导入」页登录 AI Studio 或导入 Cookie。"
            status.online -> "反代运行中 · 本机地址可在悬浮窗复制"
            !status.online && verdict != null -> verdict.message
            visibleError != null && visibleError.contains("403") ->
                "Google 拒绝了访问：先确认梯子正常，再重新导入 Cookie"
            visibleError != null -> "出错了，点开 App 按提示修复"
            state.deploying -> "正在${phase.label}，编译阶段没输出是正常的，请耐心等"
            !termuxInstalled -> "请下载 Termux。"
            !state.deploySucceeded -> "点「一键部署反代」开始"
            else -> "反代尚未启动，请在反代页点击「启动反代」。"
        }

        if (status.online) {
            OverlayState.scanIncrementalLogs()
        }

        val networkRisk = if (status.online) {
            EnvironmentChecker.inspectPublicNetworkRisk(ctx)
        } else {
            null
        }
        val alertToShow = networkRisk?.takeIf { it.key != acknowledgedNetworkKey }
        val latestError = OverlayState.lastErrorFinding
        val latestErrorAt = OverlayState.lastErrorAt.takeIf { it > 0L }

        _uiState.update {
            it.copy(
                deployError = visibleError,
                publicNetworkAlert = alertToShow,
                lastError = latestError,
                lastErrorAt = latestErrorAt
            )
        }
        OverlayState.update(
            OverlaySnapshot(
                online = status.online,
                accountsReady = status.accounts.isNotEmpty(),
                port = state.settings.port,
                stage = phase.label,
                error = visibleError,
                guidance = guidance,
                aiHint = state.agentAnswer?.lineSequence()?.firstOrNull()?.take(80),
                deploying = state.deploying,
                hasDeployed = state.hasDeployed,
                termuxInstalled = termuxInstalled,
                localBaseUrl = state.settings.localBaseUrl
            )
        )
    }

    fun saveSettings(newSettings: ProxySettings) {
        val normalized = newSettings.copy(
            port = if (newSettings.port < 1024) 8080 else newSettings.port.coerceAtMost(65535),
            proxyUrl = newSettings.proxyUrl.trim(),
            webPassword = newSettings.webPassword.trim(),
            installDir = newSettings.installDir.trim().ifBlank { "\$HOME/aistudio-api" },
            repoUrl = settingsRepo.resolveRepoUrl(newSettings.repoUrl),
            apiTestKey = newSettings.apiTestKey.trim().ifBlank { "aistudio-api" }
        )
        settingsRepo.save(normalized)
        _uiState.update {
            it.copy(
                settings = normalized,
                service = ServiceStatus(checking = true),
                proxyHealthState = ProxyHealthState.UNKNOWN,
                statusLoaded = false,
                snackbarMessage = "部署配置已保存（端口 ${normalized.port}）"
            )
        }
        refreshServiceStatus(silent = false)
    }

    fun confirmClientConnection() {
        if (!_uiState.value.canConfirmClientConnection) return
        settingsRepo.clientConnectionConfirmed = true
        _uiState.update { it.copy(clientConnectionConfirmed = true) }
        performRuntimeAction(RuntimeAction.INITIALIZE)
    }

    fun refreshRuntimeStatus() = performRuntimeAction(RuntimeAction.STATUS)

    fun performRuntimeAction(action: RuntimeAction) {
        if (!_uiState.value.clientConnectionConfirmed || runtimeJob?.isActive == true) return
        if (action == RuntimeAction.INSTALL || action == RuntimeAction.RETRY_INSTALL) {
            val report = _uiState.value.runtimeReport
            val expected = if (action == RuntimeAction.INSTALL) RuntimeInstall.PENDING else RuntimeInstall.FAILED
            if (report?.silentEnabled == true && report.install == expected) {
                installRuntimePlayer(action)
            }
            return
        }
        requestRuntimeReport(action)
    }

    private fun requestRuntimeReport(action: RuntimeAction, afterInstall: Boolean = false) {
        val outputId = when (action) {
            RuntimeAction.INITIALIZE -> beginOperation("设置后台运行")
            RuntimeAction.SILENT_ON -> beginOperation("开启静音保活")
            RuntimeAction.SILENT_OFF -> beginOperation("关闭静音保活")
            else -> null
        }
        _uiState.update {
            it.copy(
                runtimeAction = action,
                runtimeFeedback = if (afterInstall) it.runtimeFeedback else null,
                runtimeOutputId = outputId ?: it.runtimeOutputId
            )
        }
        runtimeJob = viewModelScope.launch {
            val result = TermuxBridge.runRuntimeCommand(
                getApplication(), SilentKeepaliveCommands.command(action), 20_000L, outputId
            )
            val report = result.report
            val failure = runtimeFailureMessage(result)
            val feedback = failure ?: when {
                report?.wakeRequestSucceeded == true && report.wakeEnabled == true -> "已请求开启唤醒锁。"
                report?.wakeRequestSucceeded == true && report.wakeEnabled == false -> "已请求释放唤醒锁。"
                else -> null
            }
            if (outputId != null) {
                val summary = when {
                    failure != null -> failure
                    action == RuntimeAction.INITIALIZE -> "已设置后台运行选项。"
                    action == RuntimeAction.SILENT_OFF -> "静音保活已关闭。"
                    report?.playback == RuntimePlayback.ON -> "静音保活正在运行。"
                    else -> "静音保活已开启，等待播放器就绪。"
                }
                finishOperation(outputId, summary, failed = failure != null, exitCode = result.exitCode)
            }
            _uiState.update {
                it.copy(
                    runtimeReport = report ?: it.runtimeReport?.copy(playback = RuntimePlayback.UNKNOWN),
                    runtimeFeedback = if (afterInstall) it.runtimeFeedback ?: feedback else feedback,
                    runtimeAction = null,
                    runtimeInstallFailure = if (failure == null && report?.silentEnabled == true &&
                        report.install == RuntimeInstall.NONE && report.playback == RuntimePlayback.ON
                    ) {
                        null
                    } else {
                        it.runtimeInstallFailure
                    }
                )
            }
            if (!afterInstall && failure == null && report?.silentEnabled == true &&
                report.install == RuntimeInstall.PENDING &&
                (action == RuntimeAction.INITIALIZE || action == RuntimeAction.SILENT_ON || action == RuntimeAction.STATUS)
            ) {
                installRuntimePlayer(RuntimeAction.INSTALL)
            }
        }
    }

    private fun installRuntimePlayer(action: RuntimeAction) {
        if (runtimeInstallJob?.isActive == true) return
        val outputId = beginOperation("安装静音播放器")
        _uiState.update { state ->
            state.copy(
                runtimeReport = state.runtimeReport?.copy(install = RuntimeInstall.RUNNING),
                runtimeFeedback = null,
                runtimeOutputId = null,
                runtimeInstallFailure = null
            )
        }
        runtimeInstallJob = viewModelScope.launch {
            val result = TermuxBridge.runRuntimeCommand(
                getApplication(), SilentKeepaliveCommands.command(action), 120_000L, outputId
            )
            val failure = runtimeFailureMessage(result)
            val phase = when (result.report?.installPhase) {
                "migration" -> "停止旧播放器"
                "update" -> "更新 Termux 软件包索引"
                "install" -> "安装 SoX 和 play-audio"
                "audio" -> "生成 WAV"
                "playback" -> "启动 play-audio"
                else -> null
            }
            val detail = if (result.commandFailed) phase?.let { "失败阶段：$it" } else failure
            val summary = when {
                failure == null -> "静音播放器准备完成。"
                !result.commandFailed -> failure
                detail == null -> RUNTIME_INSTALL_FAILED
                else -> "$RUNTIME_INSTALL_FAILED\n$detail"
            }
            finishOperation(outputId, summary, failed = failure != null, exitCode = result.exitCode)
            if (failure != null) {
                _uiState.update {
                    it.copy(runtimeInstallFailure = RuntimeInstallFailure(outputId, detail, result.commandFailed))
                }
            }
            // 关闭等操作可能在安装期间完成，以最新报告回写当前状态。
            while (true) {
                val pending = runtimeJob
                if (pending?.isActive != true) break
                pending.join()
            }
            requestRuntimeReport(RuntimeAction.STATUS, afterInstall = true)
        }
    }

    private fun runtimeFailureMessage(result: TermuxRuntimeResult): String? = when {
        result.accessUnavailable -> RUNTIME_PERMISSION_FAILED
        result.commandFailed || result.report?.operationFailed == true -> RUNTIME_COMMAND_FAILED
        result.report == null -> RUNTIME_UNCONFIRMED
        else -> null
    }

    fun executeTermuxAction(action: TermuxAction) {
        executeTermuxActionInternal(action, skipVpnCheck = false)
    }

    internal fun queueOverlayRequest(action: TermuxAction) {
        _uiState.update { state ->
            if (state.pendingOverlayAction == null) state.copy(pendingOverlayAction = action) else state
        }
    }

    internal fun handlePendingOverlayRequest(): TermuxActionHandoff {
        val action = _uiState.value.pendingOverlayAction
        if (!foreground || action == null) return TermuxActionHandoff.WAITING

        val result = executeTermuxActionInternal(
            action,
            skipVpnCheck = action == TermuxAction.START_SERVICE,
            fromOverlay = true
        )
        if (result != TermuxActionHandoff.WAITING) {
            _uiState.update { it.copy(pendingOverlayAction = null) }
        }
        return result
    }

    /** 用户确认「VPN 已开启」后，继续执行挂起的部署动作。 */
    fun confirmVpnReminder() {
        val pending = _uiState.value.pendingDeployAction
        _uiState.update { it.copy(showVpnReminder = false, pendingDeployAction = null) }
        if (pending != null) {
            executeTermuxActionInternal(pending, skipVpnCheck = true)
        }
    }

    fun dismissVpnReminder() {
        _uiState.update { it.copy(showVpnReminder = false, pendingDeployAction = null) }
    }

    fun acknowledgePublicNetworkRisk() {
        val current = _uiState.value.publicNetworkAlert ?: return
        acknowledgedNetworkKey = current.key
        _uiState.update {
            it.copy(
                publicNetworkAlert = null,
                snackbarMessage = "已保留反代运行；在公共网络下请注意保管好管理密码与端口"
            )
        }
    }

    fun stopServiceForNetworkRisk() {
        val current = _uiState.value.publicNetworkAlert
        if (current != null) {
            acknowledgedNetworkKey = current.key
        }
        _uiState.update { it.copy(publicNetworkAlert = null) }
        executeTermuxActionInternal(TermuxAction.STOP_SERVICE, skipVpnCheck = true)
    }

    fun openSecurityKeyDialog(fromNetworkAlert: Boolean = false) {
        if (fromNetworkAlert) {
            val current = _uiState.value.publicNetworkAlert
            if (current != null) {
                acknowledgedNetworkKey = current.key
            }
        }
        _uiState.update {
            it.copy(
                publicNetworkAlert = null,
                showSecurityKeyDialog = true
            )
        }
    }

    fun dismissSecurityKeyDialog() {
        _uiState.update { it.copy(showSecurityKeyDialog = false) }
    }

    fun applySecurityKeys(
        adminPassword: String,
        apiKey: String,
        restartToApplyAdminPwd: Boolean
    ) {
        viewModelScope.launch {
            _uiState.update { it.copy(savingSecurityKeys = true) }
            val oldSettings = _uiState.value.settings
            val cleanPwd = adminPassword.trim()
            val cleanApiKey = apiKey.trim()
            val serviceOnline = _uiState.value.service.online

            var apiKeyNotice: String? = null
            if (cleanApiKey.isNotEmpty() && serviceOnline) {
                val exists = _uiState.value.service.apiKeys.any { it.key == cleanApiKey }
                if (!exists) {
                    val (ok, msg, _) = apiClient.createApiKey(oldSettings, "App安全密钥", cleanApiKey)
                    apiKeyNotice = if (ok) "API 密钥已即时生效" else msg
                } else {
                    apiKeyNotice = "该 API 密钥已在服务端生效"
                }
            }

            val updated = oldSettings.copy(
                webPassword = cleanPwd,
                apiTestKey = cleanApiKey.ifBlank { cleanPwd }.ifBlank { oldSettings.apiTestKey }
            )
            settingsRepo.save(updated)

            val needRestart = serviceOnline &&
                restartToApplyAdminPwd &&
                cleanPwd != oldSettings.webPassword

            _uiState.update {
                it.copy(
                    settings = updated,
                    savingSecurityKeys = false,
                    showSecurityKeyDialog = false,
                    snackbarMessage = buildString {
                        if (apiKeyNotice != null) append(apiKeyNotice)
                        else append("安全密钥设置已保存")
                        if (needRestart) append("；正在重启反代使管理后台密码生效…")
                    }
                )
            }

            if (needRestart) {
                executeTermuxActionInternal(TermuxAction.START_SERVICE, skipVpnCheck = true, restart = true)
            } else {
                refreshServiceStatus(silent = false)
            }
        }
    }

    fun createApiKey(name: String, customKey: String? = null) {
        viewModelScope.launch {
            val currentSettings = _uiState.value.settings
            val (ok, msg, item) = apiClient.createApiKey(currentSettings, name, customKey)
            if (ok && item != null && item.key.isNotBlank()) {
                val updated = currentSettings.copy(apiTestKey = item.key)
                settingsRepo.save(updated)
                _uiState.update { it.copy(settings = updated, snackbarMessage = msg) }
            } else {
                _uiState.update { it.copy(snackbarMessage = msg) }
            }
            refreshServiceStatus(silent = true)
        }
    }

    fun deleteApiKey(key: String) {
        viewModelScope.launch {
            val (ok, msg) = apiClient.deleteApiKey(_uiState.value.settings, key)
            _uiState.update { it.copy(snackbarMessage = msg) }
            if (ok) refreshServiceStatus(silent = true)
        }
    }

    private fun executeTermuxActionInternal(
        action: TermuxAction,
        skipVpnCheck: Boolean,
        restart: Boolean = false,
        fromOverlay: Boolean = false
    ): TermuxActionHandoff {
        if (fromOverlay && !_uiState.value.environmentLoaded) return TermuxActionHandoff.WAITING
        val ctx = getApplication<Application>()
        val settings = _uiState.value.settings
        val env = refreshEnvironment()

        val deploy = action == TermuxAction.INSTALL_AND_START
        val state = _uiState.value
        if (fromOverlay && (state.applyingTermuxPermission || state.checkingTermux)) {
            return TermuxActionHandoff.WAITING
        }
        if (action == TermuxAction.ENABLE_EXTERNAL_APPS) {
            if (state.termuxExternalCall == TermuxExternalCallState.DISABLED &&
                !state.checkingTermux && state.activeProxyAction == null && settingsRepo.deploymentId.isEmpty()
            ) {
                val opened = TermuxBridge.copyAndOpenTermux(ctx, action, settings)
                showMessage(if (opened) "命令已复制。请在 Termux 粘贴并回车执行。" else "命令已复制。请手动打开 Termux。")
            }
            return TermuxActionHandoff.FINISHED
        }
        if (fromOverlay && state.showVpnReminder) return TermuxActionHandoff.VPN_CONFIRMATION
        if (state.activeProxyAction != null || state.tavernLaunchBusy || state.checkingTermux ||
            dependencyJob?.isActive == true || settingsRepo.deploymentId.isNotEmpty() ||
            ((deploy || fromOverlay) && state.dependencySetup != null)
        ) {
            if (fromOverlay) showMessage("Termux 正在执行其他操作，请在操作结束后重试。")
            return TermuxActionHandoff.FINISHED
        }
        if (fromOverlay) {
            if (!env.termuxInstalled) return TermuxActionHandoff.NEEDS_INSTALL
            if (!env.termuxRunCommandGranted) return TermuxActionHandoff.NEEDS_PERMISSION
            when (state.termuxExternalCall) {
                TermuxExternalCallState.UNKNOWN -> {
                    checkTermuxExternalCall()
                    return TermuxActionHandoff.WAITING
                }
                TermuxExternalCallState.DISABLED -> {
                    showMessage("Termux 尚未开启外部调用，请在反代页按提示配置后重试。")
                    return TermuxActionHandoff.FINISHED
                }
                TermuxExternalCallState.UNCONFIRMED -> {
                    showMessage("未收到 Termux 检测结果，请在反代页重新检测后重试。")
                    return TermuxActionHandoff.FINISHED
                }
                TermuxExternalCallState.READY -> Unit
            }
        }
        val tracked = deploy || action == TermuxAction.START_SERVICE || action == TermuxAction.STOP_SERVICE
        if (!tracked && (!env.termuxInstalled || !env.termuxRunCommandGranted)) {
            showMessage("请先安装并授权 Termux。")
            return TermuxActionHandoff.FINISHED
        }
        if (deploy) _uiState.update { it.copy(deployMessage = "") }
        val network = ctx.getSystemService(android.net.ConnectivityManager::class.java)
        val vpn = network?.getNetworkCapabilities(network.activeNetwork)
            ?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) == true
        if ((deploy || action == TermuxAction.INSTALL_ONLY) && !skipVpnCheck && !vpn) {
            _uiState.update { it.copy(showVpnReminder = true, pendingDeployAction = action) }
            return TermuxActionHandoff.VPN_CONFIRMATION
        }
        if (tracked) {
            val id = beginOperation(action.title)
            appliedServiceSnapshotSequence = ++serviceSnapshotSequence
            _uiState.update {
                it.copy(activeProxyAction = action)
            }
            viewModelScope.launch {
                val generation = termuxPermissionGeneration
                try {
                    if (!env.termuxInstalled || !env.termuxRunCommandGranted) {
                        finishOperation(id, "未授予 Termux 调用权限，可再次申请。", failed = true)
                        return@launch
                    }
                    if (deploy) {
                        _uiState.update { it.copy(checkingTermux = true) }
                        val probe = try {
                            probeTermuxExternalCall(ctx, java.util.UUID.randomUUID().toString())
                        } finally {
                            _uiState.update { it.copy(checkingTermux = false) }
                        }
                        recordTermuxProbe(probe, generation)
                        if (!proxyOperationCurrent(settings, generation)) {
                            finishOperation(id, PROXY_UNCONFIRMED, failed = true)
                            return@launch
                        }
                        val missing = probe.missingDependencies
                        if (!probe.externalReady || missing == null) {
                            val result = if (probe.externalDisabled) "Termux 尚未开启外部调用。" else TERMUX_PROBE_UNCONFIRMED
                            finishOperation(id, result, failed = true)
                            return@launch
                        }
                        if (missing.isNotEmpty()) {
                            setDependencySetup(DependencySetup(missing))
                            finishOperation(id, "请先补装 Termux 依赖。", failed = true)
                            return@launch
                        }
                    }
                    val health = probeFreshProxyHealth(settings)
                    refreshEnvironment()
                    if (!proxyOperationCurrent(settings, generation)) {
                        finishOperation(id, PROXY_UNCONFIRMED, failed = true)
                        return@launch
                    }
                    when {
                        health == ProxyHealthState.PORT_CONFLICT || health == ProxyHealthState.UNKNOWN -> {
                            applyProxyHealth(settings, health)
                            val result = if (health == ProxyHealthState.PORT_CONFLICT) PROXY_PORT_CONFLICT else PROXY_UNCONFIRMED
                            finishOperation(id, result, failed = true)
                            return@launch
                        }
                        health == ProxyHealthState.ONLINE && action != TermuxAction.STOP_SERVICE && !restart -> {
                            applyProxyHealth(settings, health)
                            finishOperation(id, "反代已在线，继续使用当前服务。")
                            return@launch
                        }
                        health == ProxyHealthState.CONFIRMED_OFFLINE && action == TermuxAction.STOP_SERVICE -> {
                            applyProxyHealth(settings, health)
                            finishOperation(id, "无法确认当前监听进程，请检查后重试。", failed = true)
                            return@launch
                        }
                    }
                    if (deploy) {
                        LogCollector.clear()
                        deploymentSettings = settings
                        deploymentPermissionGeneration = generation
                        settingsRepo.beginDeployment(id, settings.port)
                    }
                    val restarting = restart && health == ProxyHealthState.ONLINE
                    val result = TermuxBridge.runInTermux(ctx, action, settings, id, restart = restarting)
                    if (result != TermuxDispatchResult.SentToTermux) {
                        if (deploy) {
                            settingsRepo.endDeployment(false)
                            deploymentSettings = null
                            deploymentPermissionGeneration = null
                        }
                        finishOperation(id, "Termux 命令发送失败。", failed = true)
                        return@launch
                    }
                    if (deploy) {
                        OverlayState.deployStartedAt = settingsRepo.deploymentTime
                        _uiState.update { it.copy(deploying = true, awaitingConfirmation = false,
                            deployMessage = "Termux 外部调用已就绪。\n正在等待 Termux 部署，请查看原会话的进度。") }
                    } else {
                        monitorActionDispatch(action, settings, generation, id, restarting)
                    }
                } finally {
                    if (!deploy || settingsRepo.deploymentId != id) {
                        appliedServiceSnapshotSequence = ++serviceSnapshotSequence
                        _uiState.update { it.copy(activeProxyAction = null) }
                        refreshServiceStatus(silent = true)
                    }
                }
            }
            return TermuxActionHandoff.COMMAND
        }
        if (action == TermuxAction.UPDATE_AND_REBUILD || action == TermuxAction.INSTALL_ONLY) LogCollector.clear()
        if (TermuxBridge.runInTermux(ctx, action, settings) == TermuxDispatchResult.SentToTermux) {
            showMessage("已向 Termux 发送「${action.title}」。")
        } else {
            copyActionCommand(action)
        }
        return TermuxActionHandoff.FINISHED
    }

    private fun proxyOperationCurrent(settings: ProxySettings, generation: Long): Boolean =
        settings === _uiState.value.settings && generation == termuxPermissionGeneration

    private fun beginOperation(title: String, result: String? = null): String {
        val id = java.util.UUID.randomUUID().toString()
        LogCollector.beginOperation(id)
        val initial = TermuxOperation(id, title, System.currentTimeMillis())
        val operation = if (result == null) initial else initial.copy(result = result)
        _uiState.update { it.copy(operations = (listOf(operation) + it.operations).take(12)) }
        return id
    }

    private fun finishOperation(
        id: String,
        result: String,
        failed: Boolean = false,
        exitCode: Int? = null
    ) {
        _uiState.update { state ->
            state.copy(operations = state.operations.map {
                if (it.id == id) it.copy(result = result, failed = failed, exitCode = exitCode ?: it.exitCode) else it
            })
        }
    }

    private fun applyProxyHealth(settings: ProxySettings, health: ProxyHealthState) {
        if (settings !== _uiState.value.settings) return
        val previous = _uiState.value.service
        val online = health == ProxyHealthState.ONLINE
        val status = (if (online && previous.online) previous else ServiceStatus()).copy(
            online = online, checking = false, health = health, lastCheckedAt = System.currentTimeMillis()
        )
        if (online) {
            settingsRepo.hasDeployed = true
            settingsRepo.deploySucceeded = true
            settingsRepo.lastOnlineAt = status.lastCheckedAt
        }
        _uiState.update {
            it.copy(service = status, statusLoaded = true, proxyHealthState = health,
                hasDeployed = settingsRepo.hasDeployed, deploySucceeded = settingsRepo.deploySucceeded)
        }
        updateOverlaySnapshot(status)
    }

    private fun reconcileDeployment(id: String, settings: ProxySettings, health: ProxyHealthState) {
        if (settingsRepo.deploymentId != id || settings !== _uiState.value.settings) return
        refreshEnvironment()
        val signal = settingsRepo.deploymentSignal
        val started = signal == "started"
        val exit = signal.toIntOrNull()
        val manual = id.startsWith("manual-")
        val failed = exit != null && exit != 0
        val current = settings.port == settingsRepo.deploymentPort &&
            (deploymentSettings == null || deploymentSettings === settings) &&
            (deploymentPermissionGeneration == null || deploymentPermissionGeneration == termuxPermissionGeneration)
        val canCheckHealth = if (manual) foreground && started else started || exit == 0
        val online = current && !failed && canCheckHealth && health == ProxyHealthState.ONLINE
        if (online || failed || !current || health == ProxyHealthState.PORT_CONFLICT) {
            val firstDeployment = !settingsRepo.deploySucceeded && !settingsRepo.hasDeployed
            settingsRepo.endDeployment(online, online && firstDeployment && OverlayService.isRunning)
            deploymentSettings = null
            deploymentPermissionGeneration = null
            OverlayState.deployStartedAt = 0L
            val result = when {
                online -> "反代已启动。"
                failed -> "部署未完成。请在 Termux 查看错误输出，再重新部署。"
                health == ProxyHealthState.PORT_CONFLICT -> PROXY_PORT_CONFLICT
                else -> PROXY_UNCONFIRMED
            }
            finishOperation(id, result, failed = !online)
            _uiState.update { it.copy(deploying = false, activeProxyAction = null,
                awaitingConfirmation = false, deployMessage = if (online) "" else result) }
        } else {
            val elapsed = System.currentTimeMillis() - settingsRepo.deploymentTime
            val unconfirmed = when {
                manual || started -> elapsed > 30 * 60_000L
                else -> elapsed > ACTION_DISPATCH_TIMEOUT_MS
            }
            if (unconfirmed) finishOperation(id, PROXY_UNCONFIRMED, failed = true)
            _uiState.update {
                it.copy(awaitingConfirmation = unconfirmed,
                    deployMessage = if (unconfirmed) DEPLOY_UNCONFIRMED else if (started) "正在等待 Termux 部署，请查看原会话的进度。" else it.deployMessage)
            }
        }
    }

    private fun restorePendingDependency(): DependencySetup? {
        val pending = dependencyPrefs.getStringSet("missing", emptySet()).orEmpty()
        val missing = listOf(TermuxDependencyCommand.PYTHON, TermuxDependencyCommand.UV)
            .filter { it.name in pending }
        if (missing.isEmpty()) return null
        return DependencySetup(
            missing = missing,
            updated = dependencyPrefs.getBoolean("updated", false),
            phase = DependencySetupPhase.UNCONFIRMED,
            message = DependencySetup.UNCONFIRMED
        )
    }

    private fun setDependencySetup(setup: DependencySetup?) {
        if (setup?.phase != DependencySetupPhase.RUNNING && setup?.phase != DependencySetupPhase.UNCONFIRMED) {
            dependencyPrefs.edit().clear().apply()
        }
        if (OverlayState.dependencyOwner === this) OverlayState.dependencySetup = setup
        _uiState.update { it.copy(dependencySetup = setup) }
    }

    fun runDependencyCommand(command: TermuxDependencyCommand) {
        val env = refreshEnvironment()
        val state = _uiState.value
        val setup = state.dependencySetup ?: return
        if (setup.nextCommand != command || state.checkingTermux || state.activeProxyAction != null ||
            dependencyJob?.isActive == true || settingsRepo.deploymentId.isNotEmpty()
        ) return
        if (!env.termuxRunCommandGranted || state.termuxExternalCall != TermuxExternalCallState.READY) {
            if (env.termuxRunCommandGranted) checkTermuxExternalCall()
            else showMessage("请先安装并授权 Termux。")
            return
        }

        val ctx = getApplication<Application>()
        val generation = termuxPermissionGeneration
        // 系统撤权可能终止 App 进程，先保存原会话的待确认状态。
        val saved = dependencyPrefs.edit()
            .putStringSet("missing", setup.missing.map { it.name }.toSet())
            .putBoolean("updated", setup.updated)
            .commit()
        if (!saved) {
            showMessage("无法保存本次 Termux 执行状态，请重试。")
            return
        }
        setDependencySetup(setup.copy(
            phase = DependencySetupPhase.RUNNING,
            message = "正在运行…\n${DependencySetup.SESSION_HINT}"
        ))
        dependencyJob = viewModelScope.launch {
            val handle = TermuxBridge.dispatchDependencyCommand(ctx, command)
            if (!handle.dispatched) {
                val currentEnv = refreshEnvironment()
                val message = if (currentEnv.termuxRunCommandGranted) "Termux 命令发送失败，请重试。"
                    else "请先安装并授权 Termux。"
                setDependencySetup(setup.copy(message = message))
                return@launch
            }
            val result = try {
                withTimeoutOrNull(30 * 60_000L) { handle.result?.await() }
            } finally {
                handle.cancelWait()
            }
            refreshEnvironment()
            if (generation != termuxPermissionGeneration) return@launch

            when (result) {
                is TermuxCommandOutcome.Exited -> {
                    if (result.exitCode != 0) {
                        setDependencySetup(setup.copy(message = "命令执行失败（退出码 ${result.exitCode}），请在原会话查看输出后重试。"))
                    } else if (command == TermuxDependencyCommand.UPDATE) {
                        setDependencySetup(setup.copy(updated = true, message = "软件包更新完成。"))
                    } else {
                        recheckDependencies(ctx, setup, generation)
                    }
                }
                TermuxCommandOutcome.ExternalAppsDisabled -> {
                    setDependencySetup(setup.copy(message = "请在 Termux 中启用外部调用。"))
                    _uiState.update {
                        it.copy(termuxExternalCall = TermuxExternalCallState.DISABLED)
                    }
                }
                is TermuxCommandOutcome.TermuxError ->
                    setDependencySetup(setup.copy(message = "Termux 执行失败。${result.message}"))
                TermuxCommandOutcome.Unconfirmed, null -> setDependencySetup(setup.copy(
                    phase = DependencySetupPhase.UNCONFIRMED, message = DependencySetup.UNCONFIRMED
                ))
            }
        }
    }

    fun continueDependencySetup() {
        val env = refreshEnvironment()
        val state = _uiState.value
        val setup = state.dependencySetup ?: return
        if (dependencyJob?.isActive == true || state.checkingTermux) return
        when (setup.phase) {
            DependencySetupPhase.UNCONFIRMED ->
                setDependencySetup(setup.copy(phase = DependencySetupPhase.READY, message = ""))
            DependencySetupPhase.RECHECK -> {
                if (_uiState.value.checkingTermux || _uiState.value.activeProxyAction != null) return
                if (!env.termuxRunCommandGranted) {
                    showMessage("请先安装并授权 Termux。")
                    return
                }
                val generation = termuxPermissionGeneration
                dependencyJob = viewModelScope.launch {
                    recheckDependencies(getApplication<Application>(), setup, generation)
                }
            }
            else -> Unit
        }
    }

    private suspend fun recheckDependencies(ctx: Context, setup: DependencySetup, generation: Long) {
        setDependencySetup(setup.copy(phase = DependencySetupPhase.CHECKING, message = "正在检查环境…"))
        val probe = probeTermuxExternalCall(ctx, java.util.UUID.randomUUID().toString())
        if (generation != termuxPermissionGeneration) return
        recordTermuxProbe(probe, generation)
        val missing = probe.missingDependencies
        if (!probe.externalReady || missing == null) {
            setDependencySetup(setup.copy(
                phase = DependencySetupPhase.RECHECK,
                message = if (probe.externalDisabled) "请在 Termux 中启用外部调用。" else TERMUX_PROBE_UNCONFIRMED
            ))
        } else if (missing.isEmpty()) {
            setDependencySetup(null)
        } else {
            val message = if (setup.missing.first() in missing) "当前依赖仍未通过检查，请查看 Termux 输出。"
                else "请继续补装缺少的依赖。"
            setDependencySetup(setup.copy(missing = missing, phase = DependencySetupPhase.READY, message = message))
        }
    }

    private fun interruptDependencyWait() {
        val setup = _uiState.value.dependencySetup ?: return
        when (setup.phase) {
            DependencySetupPhase.RUNNING -> setDependencySetup(setup.copy(
                phase = DependencySetupPhase.UNCONFIRMED, message = DependencySetup.UNCONFIRMED
            ))
            DependencySetupPhase.CHECKING -> setDependencySetup(setup.copy(
                phase = DependencySetupPhase.RECHECK, message = "请重新检查 Termux 环境。"
            ))
            else -> return
        }
        dependencyJob?.cancel()
    }

    fun confirmDeployEnded() {
        if (!_uiState.value.awaitingConfirmation) return
        finishOperation(settingsRepo.deploymentId, PROXY_UNCONFIRMED, failed = true)
        deploymentSettings = null
        deploymentPermissionGeneration = null
        settingsRepo.endDeployment(false)
        OverlayState.deployStartedAt = 0L
        _uiState.update { it.copy(deploying = false, activeProxyAction = null, awaitingConfirmation = false, deployMessage = "") }
    }

    private suspend fun monitorActionDispatch(
        action: TermuxAction,
        settings: ProxySettings,
        generation: Long,
        id: String,
        restart: Boolean
    ) {
        val stopping = action == TermuxAction.STOP_SERVICE
        val deadline = android.os.SystemClock.elapsedRealtime() + ACTION_DISPATCH_TIMEOUT_MS
        var sawOffline = false
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            delay(ACTION_DISPATCH_POLL_INTERVAL_MS)
            val health = probeFreshProxyHealth(settings)
            refreshEnvironment()
            if (!proxyOperationCurrent(settings, generation)) break
            val output = LogCollector.operationOutput(id)
            val exit = output?.exitCode
            if (exit != null && exit != 0) {
                val result = if (exit == 78) "无法确认当前监听进程，请检查后重试。" else "Termux 执行失败，请查看本次输出。"
                finishOperation(id, result, failed = true)
                return
            }
            if (health == ProxyHealthState.PORT_CONFLICT) {
                applyProxyHealth(settings, health)
                finishOperation(id, PROXY_PORT_CONFLICT, failed = true)
                return
            }
            if (health == ProxyHealthState.CONFIRMED_OFFLINE) sawOffline = true
            if (stopping && health == ProxyHealthState.CONFIRMED_OFFLINE && exit == 0) {
                getApplication<Application>().getSharedPreferences("aistudio_tutorial", Context.MODE_PRIVATE)
                    .edit().putLong("manual_stop_at", System.currentTimeMillis()).apply()
                applyProxyHealth(settings, health)
                finishOperation(id, "反代已停止。")
                return
            }
            if (!stopping && health == ProxyHealthState.ONLINE &&
                (!restart || sawOffline || output?.lines?.contains("Termux 已进入反代启动步骤。") == true)
            ) {
                applyProxyHealth(settings, health)
                finishOperation(id, "反代已启动。")
                return
            }
        }
        termuxProbePending = true
        finishOperation(id, PROXY_UNCONFIRMED, failed = true)
    }

    fun copyActionCommand(action: TermuxAction) {
        val deploy = action == TermuxAction.INSTALL_AND_START
        if (_uiState.value.checkingTermux || _uiState.value.activeProxyAction != null ||
            (deploy && (_uiState.value.dependencySetup != null || settingsRepo.deploymentId.isNotEmpty()))
        ) {
            showMessage("请先确认原部署请求已结束或取消。")
            return
        }
        val settings = _uiState.value.settings
        if (deploy) _uiState.update { it.copy(checkingTermux = true) }
        viewModelScope.launch {
            val health = if (deploy) probeFreshProxyHealth(settings) else null
            if (settings !== _uiState.value.settings ||
                (deploy && health != ProxyHealthState.CONFIRMED_OFFLINE && health != ProxyHealthState.ONLINE)
            ) {
                _uiState.update { it.copy(checkingTermux = false,
                    snackbarMessage = if (health == ProxyHealthState.PORT_CONFLICT) PROXY_PORT_CONFLICT else PROXY_UNCONFIRMED) }
                return@launch
            }
            if (deploy && health == ProxyHealthState.CONFIRMED_OFFLINE && settingsRepo.deploymentId.isEmpty()) {
                deploymentSettings = settings
                settingsRepo.beginDeployment("manual-${java.util.UUID.randomUUID()}", settings.port)
                _uiState.update { it.copy(deploying = true,
                    deployMessage = "正在等待 Termux 部署，请查看原会话的进度。") }
            }
            val command = TermuxBridge.buildCommand(action, settings)
            TermuxBridge.copyToClipboard(getApplication(), action.title, command)
            _uiState.update { it.copy(checkingTermux = false, showPasteDialog = true,
                pasteDialogCommand = command, snackbarMessage = "命令已复制。") }
        }
    }

    /** 用户看完步骤后，主动点按钮才跳转到 Termux。 */
    fun openTermuxForPaste() {
        val opened = TermuxBridge.openTermux(getApplication())
        _uiState.update {
            it.copy(
                showPasteDialog = false,
                snackbarMessage = if (opened) "命令已复制。请在 Termux 粘贴并回车执行。" else "请手动打开 Termux。"
            )
        }
    }

    fun dismissPasteDialog() {
        _uiState.update { it.copy(showPasteDialog = false) }
    }

    fun recopyPasteCommand() {
        val cmd = _uiState.value.pasteDialogCommand
        if (cmd.isBlank()) return
        TermuxBridge.copyToClipboard(getApplication(), "部署命令", cmd)
        _uiState.update { it.copy(snackbarMessage = "命令已重新复制") }
    }

    fun copyText(label: String, text: String) {
        TermuxBridge.copyToClipboard(getApplication(), label, text)
        _uiState.update { it.copy(snackbarMessage = "已复制$label：$text") }
    }

    private fun markImportConfirmed() {
        settingsRepo.hasImportedAccount = true
        val guidePrefs = getApplication<Application>()
            .getSharedPreferences("aistudio_tutorial", Context.MODE_PRIVATE)
        if (!guidePrefs.getBoolean("cookie_done", false)) {
            guidePrefs.edit().putBoolean("cookie_done", true).apply()
        }
    }

    /**
     * 导入 Cookie。提交给反代服务之前先做一次纯本地结构预检（不联网）：
     * 复制成链接、JSON 被截断、只有游客 Cookie 这些问题当场拦下并给出可执行提示；
     * 服务端返回「未探测到有效已登录 Google 账号」时，翻译成检查清单而不是只显示原文。
     */
    fun importCookies(rawCookies: String, probeMultiAccount: Boolean, namePrefix: String?) {
        if (_uiState.value.importingCookie) return
        val preflight = CookiePreflight.inspect(rawCookies)
        if (!preflight.ok) {
            val tip = preflight.errorChecklist ?: "这份内容不像 AI Studio 登录 Cookie"
            LogCollector.append(
                "[导入] 预检未通过：${tip.lineSequence().firstOrNull().orEmpty()}；" +
                    preflight.debugSummary()
            )
            _uiState.update {
                it.copy(
                    importingCookie = false,
                    lastImportResult = ImportResult(success = false, message = tip),
                    showViewAccountsAction = false,
                    snackbarMessage = "这份内容不像 AI Studio 登录 Cookie，已拦下（详见下方提示）"
                )
            }
            return
        }
        // 只记字段名与域名，绝不记 value
        LogCollector.append("[导入] 预检通过：${preflight.debugSummary()}")

        val hadAccountBefore = settingsRepo.hasImportedAccount || _uiState.value.service.accounts.isNotEmpty()
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    importingCookie = true,
                    lastImportResult = null,
                    showViewAccountsAction = false
                )
            }
            val settings = _uiState.value.settings
            val res = if (probeMultiAccount) {
                apiClient.probeAndImportCookies(settings, rawCookies, namePrefix)
            } else {
                apiClient.importCookiesDirect(settings, rawCookies, namePrefix)
            }
            val shown = if (res.success) {
                res
            } else {
                res.copy(message = CookiePreflight.translateServerError(res.message))
            }
            if (res.success) {
                _manualImportDraft.compareAndSet(rawCookies, "")
                markImportConfirmed()
                refreshServiceStatus(silent = true)
            } else {
                LogCollector.append("[导入] 服务端拒绝：${res.message.lineSequence().firstOrNull().orEmpty()}")
            }
            _uiState.update {
                it.copy(
                    importingCookie = false,
                    lastImportResult = shown,
                    showViewAccountsAction = res.success && hadAccountBefore,
                    navigateToAccountsSeq = if (res.success && !hadAccountBefore) {
                        it.navigateToAccountsSeq + 1L
                    } else {
                        it.navigateToAccountsSeq
                    },
                    snackbarMessage = shown.message
                )
            }
        }
    }

    /** 处理内置全屏登录页面确认导入后的脱敏结果。 */
    fun onBuiltInLoginResult(success: Boolean, message: String, importedCount: Int = if (success) 1 else 0) {
        val cleanMsg = message.ifBlank {
            if (success) "账号已导入本机反代。" else "导入失败。请检查反代服务后重试。"
        }
        if (success) {
            val hadAccountBefore = settingsRepo.hasImportedAccount || _uiState.value.service.accounts.isNotEmpty()
            markImportConfirmed()
            refreshServiceStatus(silent = true)
            _uiState.update {
                it.copy(
                    importingCookie = false,
                    lastImportResult = ImportResult(
                        success = true,
                        message = cleanMsg,
                        importedCount = importedCount.coerceAtLeast(1)
                    ),
                    showViewAccountsAction = hadAccountBefore,
                    navigateToAccountsSeq = if (!hadAccountBefore) {
                        it.navigateToAccountsSeq + 1L
                    } else {
                        it.navigateToAccountsSeq
                    },
                    snackbarMessage = cleanMsg
                )
            }
        } else {
            _uiState.update {
                it.copy(
                    importingCookie = false,
                    lastImportResult = ImportResult(
                        success = false,
                        message = cleanMsg,
                        importedCount = 0
                    ),
                    showViewAccountsAction = false,
                    snackbarMessage = cleanMsg
                )
            }
        }
    }

    fun refreshQuotaDetection(showToast: Boolean = true) {
        viewModelScope.launch {
            val sequence = ++serviceSnapshotSequence
            quotaDetectionSequence = sequence
            _uiState.update { it.copy(quotaChecking = true) }
            try {
                val currentSettings = _uiState.value.settings
                val attempt = settingsRepo.deploymentId
                val status = apiClient.fetchServiceStatus(currentSettings)
                if (sequence != quotaDetectionSequence || attempt != settingsRepo.deploymentId) return@launch
                if (attempt.isNotEmpty() && status.online) return@launch
                if (blocksServicePolling()) return@launch
                if (!acceptServiceSnapshot(sequence, currentSettings)) return@launch
                if (status.online && attempt.isEmpty()) {
                    settingsRepo.hasDeployed = true
                    settingsRepo.deploySucceeded = true
                    OverlayState.deployStartedAt = 0L
                }
                if (status.online && status.accounts.isNotEmpty()) {
                    markImportConfirmed()
                }
                val msg = if (!showToast) {
                    null
                } else if (!status.online) {
                    status.lastError ?: "反代服务未运行，请先到「反代」页启动服务"
                } else if (status.lastError != null) {
                    status.lastError
                } else {
                    val todayCalls = status.accounts.sumOf { it.todayTotalRequests }
                    "已同步管理台数据：${status.accounts.size} 个账号，今日调用 $todayCalls 次，可用模型 ${status.models.size} 个"
                }
                _uiState.update {
                    it.copy(
                        service = status,
                        statusLoaded = true,
                        proxyHealthState = status.health,
                        hasDeployed = settingsRepo.hasDeployed,
                        deploySucceeded = settingsRepo.deploySucceeded,
                        snackbarMessage = msg ?: it.snackbarMessage
                    )
                }
                updateOverlaySnapshot(status)
            } finally {
                if (sequence == quotaDetectionSequence) {
                    _uiState.update { it.copy(quotaChecking = false) }
                }
            }
        }
    }

    fun activateAccount(accountId: String) {
        viewModelScope.launch {
            _uiState.update { it.copy(busyAccountId = accountId) }
            val (ok, msg) = apiClient.activateAccount(_uiState.value.settings, accountId)
            _uiState.update { it.copy(busyAccountId = null, snackbarMessage = msg) }
            if (ok) refreshServiceStatus(silent = true)
        }
    }

    fun toggleAccountEnabled(accountId: String, enabled: Boolean? = null) {
        viewModelScope.launch {
            _uiState.update { it.copy(busyAccountId = accountId) }
            val (ok, msg) = apiClient.toggleAccount(_uiState.value.settings, accountId, enabled)
            _uiState.update { it.copy(busyAccountId = null, snackbarMessage = msg) }
            if (ok) refreshServiceStatus(silent = true)
        }
    }

    /**
     * 批量启用 / 停用：逐个串行调用单账号开关接口，不并发；单个失败不中断，全部跑完后再汇总一次。
     * 只处理当前状态与目标不一致的账号，避免对已就绪账号重复下发。
     */
    fun setAllAccountsEnabled(enabled: Boolean) {
        if (_uiState.value.bulkToggling) return
        viewModelScope.launch {
            val targets = _uiState.value.service.accounts.filter { it.enabled != enabled }
            if (targets.isEmpty()) return@launch
            _uiState.update { it.copy(bulkToggling = true) }
            var success = 0
            var failed = 0
            targets.forEach { acc ->
                val (ok, msg) = apiClient.toggleAccount(_uiState.value.settings, acc.id, enabled)
                if (ok) {
                    success++
                } else {
                    failed++
                    LogCollector.append(
                        "批量${if (enabled) "启用" else "停用"}账号失败：${acc.email ?: acc.name} · $msg"
                    )
                }
            }
            val action = if (enabled) "启用" else "停用"
            val message = when {
                failed == 0 -> "已全部$action（$success 个账号）"
                success == 0 -> "全部失败：$failed 个账号未能切换，失败原因见日志"
                else -> "部分失败：成功 $success 个，失败 $failed 个，失败原因见日志"
            }
            _uiState.update { it.copy(bulkToggling = false, snackbarMessage = message) }
            refreshServiceStatus(silent = true)
        }
    }

    fun detectAccountEmailAndTier(accountId: String) {
        viewModelScope.launch {
            _uiState.update { it.copy(busyAccountId = accountId) }
            val (ok, msg) = apiClient.detectAccountEmailAndTier(_uiState.value.settings, accountId)
            _uiState.update { it.copy(busyAccountId = null, snackbarMessage = msg) }
            if (ok) refreshServiceStatus(silent = true)
        }
    }

    fun forceNextAccount() {
        viewModelScope.launch {
            _uiState.update { it.copy(quotaChecking = true) }
            val (ok, msg) = apiClient.forceNextAccount(_uiState.value.settings)
            _uiState.update { it.copy(quotaChecking = false, snackbarMessage = msg) }
            if (ok) refreshServiceStatus(silent = true)
        }
    }

    fun setQuotaAccountsExpanded(accountIds: Set<String>, expanded: Boolean) {
        _uiState.update {
            it.copy(
                expandedQuotaAccountIds = if (expanded) {
                    it.expandedQuotaAccountIds + accountIds
                } else {
                    it.expandedQuotaAccountIds - accountIds
                }
            )
        }
    }

    fun deleteAccount(accountId: String) {
        viewModelScope.launch {
            _uiState.update { it.copy(busyAccountId = accountId) }
            val (ok, msg) = apiClient.deleteAccount(_uiState.value.settings, accountId)
            _uiState.update {
                it.copy(
                    busyAccountId = null,
                    snackbarMessage = msg,
                    expandedQuotaAccountIds = if (ok) {
                        it.expandedQuotaAccountIds - accountId
                    } else {
                        it.expandedQuotaAccountIds
                    }
                )
            }
            if (ok) refreshServiceStatus(silent = true)
        }
    }

    fun showMessage(msg: String) {
        _uiState.update { it.copy(snackbarMessage = msg) }
    }

    fun consumeMessage() {
        _uiState.update { it.copy(snackbarMessage = null) }
    }

    // ─── AI 排障助手 ───

    fun switchAgentSource(useLocal: Boolean) {
        settingsRepo.agentUseLocal = useLocal
        _uiState.update {
            it.copy(
                agentUseLocal = useLocal,
                snackbarMessage = if (useLocal) {
                    "已切换为「本地反代」（仅使用反代模型，不会调用外接 API）"
                } else {
                    "已切换为「自定义」（仅使用外接模型，不会调用本地反代）"
                }
            )
        }
    }

    fun saveAgentConfig(
        baseUrl: String,
        key: String,
        model: String,
        useLocal: Boolean,
        localModel: String
    ) {
        settingsRepo.agentBaseUrl = baseUrl
        settingsRepo.agentApiKey = key
        settingsRepo.agentModel = model
        settingsRepo.agentUseLocal = useLocal
        settingsRepo.agentLocalModel = localModel
        val label = if (useLocal) {
            "本地反代${if (localModel.isNotBlank()) "（$localModel）" else "（未选模型）"}"
        } else {
            "自定义${if (model.isNotBlank()) "（$model）" else "（未选模型）"}"
        }
        _uiState.update {
            it.copy(
                agentBaseUrl = baseUrl.trim(),
                agentApiKey = key.trim(),
                agentModel = model.trim(),
                agentUseLocal = useLocal,
                agentLocalModel = localModel.trim(),
                snackbarMessage = "已保存 AI 设置：$label"
            )
        }
    }

    private fun buildAgentConfig(): AgentConfig {
        val s = _uiState.value
        return AgentConfig(
            baseUrl = s.agentBaseUrl,
            apiKey = s.agentApiKey,
            model = s.agentModel,
            useLocalProxy = s.agentUseLocal,
            localBaseUrl = s.settings.localBaseUrl,
            localModel = s.agentLocalModel,
            localApiKey = s.agentLocalKey.ifBlank { "aistudio-api" }
        )
    }

    private fun requireModelMessage(config: AgentConfig): String? {
        val chosen = if (config.useLocalProxy) config.localModel else config.model
        return if (chosen.isBlank()) {
            "还没有选择模型：请先点「连接并拉取模型」，选中一个模型后再点「保存设置」。"
        } else {
            null
        }
    }

    fun askTavern(question: String) {
        val state = _uiState.value
        // 严格按用户保存的单一书签执行：自定义 或 本地反代，绝不串用两个途径
        val config = buildAgentConfig()
        if (config.useLocalProxy && !state.service.online) {
            _uiState.update {
                it.copy(agentAnswer = "当前书签为「本地反代」，但反代服务未运行。请先去「反代」页启动反代，或切到「自定义」书签。")
            }
            return
        }
        if (!config.useLocalProxy && state.agentApiKey.isBlank()) {
            _uiState.update {
                it.copy(agentAnswer = "当前书签为「自定义」，请先填写 API Key 并保存，或切到「本地反代」书签。")
            }
            return
        }
        requireModelMessage(config)?.let { msg ->
            _uiState.update { it.copy(agentAnswer = msg) }
            return
        }
        viewModelScope.launch {
            _uiState.update { it.copy(agentRunning = true, agentLines = emptyList(), agentAnswer = null) }
            val engine = AgentEngine()
            try {
                val answer = engine.run(
                    config = config,
                    problem = question.ifBlank { "酒馆怎么配置才能用上反代模型？" },
                    mode = AgentMode.TAVERN,
                    execute = { _, _ -> "" },
                    onLine = { line -> _uiState.update { it.copy(agentLines = it.agentLines + line) } }
                )
                _uiState.update { it.copy(agentRunning = false, agentAnswer = answer) }
            } catch (e: Exception) {
                _uiState.update { it.copy(agentRunning = false, agentAnswer = "运行失败：${e.message}") }
            }
        }
    }

    fun runAgent(problem: String) {
        val state = _uiState.value
        if (!state.agentUseLocal && state.agentApiKey.isBlank()) {
            _uiState.update { it.copy(agentAnswer = "当前书签为「自定义」，请先填写 AI 接口地址和 API Key，或切到「本地反代」书签。") }
            return
        }
        if (state.agentUseLocal && !state.service.online) {
            _uiState.update {
                it.copy(agentAnswer = "当前书签为「本地反代」，但本机反代服务还没运行。请先在「反代」页启动服务，或切到「自定义」书签。")
            }
            return
        }
        val config = buildAgentConfig()
        requireModelMessage(config)?.let { msg ->
            _uiState.update { it.copy(agentAnswer = msg) }
            return
        }
        viewModelScope.launch {
            _uiState.update {
                it.copy(agentRunning = true, agentLines = emptyList(), agentAnswer = null)
            }
            val engine = AgentEngine()
            try {
                val answer = engine.run(
                    config = config,
                    problem = problem.ifBlank { "我的反代服务有问题，帮我检查一下" },
                    mode = AgentMode.TROUBLESHOOT,
                    execute = { name, args -> executeAgentTool(name, args) },
                    onLine = { line ->
                        _uiState.update { it.copy(agentLines = it.agentLines + line) }
                    }
                )
                _uiState.update { it.copy(agentRunning = false, agentAnswer = answer) }
                OverlayState.update(
                    OverlayState.snapshot.copy(
                        aiHint = answer.lineSequence().firstOrNull()?.take(80)
                    )
                )
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(agentRunning = false, agentAnswer = "运行失败：${e.message}")
                }
            }
        }
    }

    fun fetchAgentModels(
        baseUrl: String,
        key: String,
        model: String,
        useLocal: Boolean,
        localModel: String
    ) {
        viewModelScope.launch {
            _uiState.update { it.copy(agentFetchingModels = true) }
            val engine = AgentEngine()
            val config = AgentConfig(
                baseUrl = baseUrl,
                apiKey = key,
                model = model,
                useLocalProxy = useLocal,
                localBaseUrl = _uiState.value.settings.localBaseUrl,
                localModel = localModel,
                localApiKey = _uiState.value.agentLocalKey.ifBlank { "aistudio-api" }
            )
            val result = withContext(Dispatchers.IO) {
                runCatching { engine.listModels(config) }
            }
            val fetched = result.getOrDefault(emptyList())
            _uiState.update { state ->
                state.copy(
                    agentFetchingModels = false,
                    agentCustomModels = if (useLocal) state.agentCustomModels else fetched,
                    agentLocalModels = if (useLocal) fetched else state.agentLocalModels,
                    snackbarMessage = result.fold(
                        onSuccess = { list ->
                            if (list.isEmpty()) "没有拉取到模型" else "已获取 ${list.size} 个模型，请点选一个后点「保存设置」"
                        },
                        onFailure = { e -> "拉取失败：${e.message?.take(100) ?: "未知错误"}" }
                    )
                )
            }
        }
    }

    private suspend fun executeAgentTool(name: String, args: String): String =
        withContext(Dispatchers.IO) {
            val ctx = getApplication<Application>()
            val settings = _uiState.value.settings
            when (name) {
                "get_status" -> buildStatusText()
                "get_log" -> LogCollector.getLog()
                    .ifBlank { "（暂无日志：可能还没执行过命令，或 Termux 无法回传）" }
                "run" -> {
                    if (args.isBlank()) {
                        "缺少命令参数"
                    } else if (TermuxBridge.runRawCommand(ctx, args)) {
                        "命令已发送到 Termux，稍后用 get_log 查看输出"
                    } else {
                        "发送失败：请确认 Termux 已安装并开启 allow-external-apps"
                    }
                }
                "install" -> {
                    if (!settingsRepo.deploySucceeded && !settingsRepo.hasDeployed) {
                        "首次部署请在「反代」页点击「一键部署反代」，并在 Termux 中查看进度。"
                    } else {
                        withContext(Dispatchers.Main) { executeTermuxAction(TermuxAction.INSTALL_AND_START) }
                        "请在反代页确认本次部署状态。"
                    }
                }
                "start", "stop" -> {
                    val action = if (name == "start") TermuxAction.START_SERVICE else TermuxAction.STOP_SERVICE
                    withContext(Dispatchers.Main) { executeTermuxAction(action) }
                    "请在反代页确认本次操作状态。"
                }
                "wait" -> {
                    val secs = args.trim().toIntOrNull()?.coerceIn(1, 120) ?: 30
                    delay(secs * 1000L)
                    "已等待 $secs 秒"
                }
                "set_port" -> {
                    val p = args.trim().toIntOrNull()
                    when {
                        p == null -> "参数不是数字"
                        p < 1024 -> "端口 $p 小于 1024，会报 permission denied，请改用 8080 之类的端口"
                        else -> {
                            saveSettings(settings.copy(port = p.coerceAtMost(65535)))
                            "端口已改为 ${p.coerceAtMost(65535)}，需要重新启动服务生效"
                        }
                    }
                }
                else -> "未知工具：$name"
            }
        }

    fun saveTavernCommand(rawCommand: String): Boolean {
        if (rawCommand.isBlank()) return false
        if (!settingsRepo.saveTavernStartCommand(rawCommand)) return false
        _uiState.update { it.copy(tavernStartCommand = rawCommand) }
        return true
    }

    fun clearTavernCommand() {
        settingsRepo.clearTavernStartCommand()
        _uiState.update { it.copy(tavernStartCommand = "") }
    }

    fun launchTavernAndProxy() {
        if (_uiState.value.tavernLaunchBusy || _uiState.value.activeProxyAction != null ||
            settingsRepo.deploymentId.isNotEmpty()
        ) return
        val commandSnapshot = settingsRepo.getTavernStartCommand()
        if (commandSnapshot.isBlank()) return

        val opId = ++tavernOperationSeq
        val tavernRequestId = beginOperation("启动酒馆", TAVERN_CHECKING_AND_DISPATCHING)
        tavernResultJob?.cancel()
        proxyLaunchJob?.cancel()
        activeTavernHandle?.cancelWait?.invoke()
        activeTavernHandle = null

        _uiState.update {
            it.copy(
                tavernLaunchBusy = true,
                tavernStatusText = TAVERN_CHECKING_AND_DISPATCHING,
                tavernOutputId = tavernRequestId,
                proxyLaunchStatusText = null,
                tavernProxyOutputId = null
            )
        }

        viewModelScope.launch {
            val ctx = getApplication<Application>()
            val settingsSnapshot = _uiState.value.settings
            val probeId = java.util.UUID.randomUUID().toString()
            val probe = probeTermuxExternalCall(ctx, probeId)
            if (tavernOperationSeq != opId) return@launch

            if (!probe.env.termuxInstalled || !probe.env.termuxRunCommandGranted || !probe.externalReady) {
                finishOperation(tavernRequestId, TAVERN_TERMUX_NOT_READY, failed = true)
                _uiState.update {
                    it.copy(
                        tavernLaunchBusy = false,
                        tavernStatusText = TAVERN_TERMUX_NOT_READY,
                        proxyLaunchStatusText = null
                    )
                }
                return@launch
            }

            val freshProxyState = probeFreshProxyHealth(settingsSnapshot)
            if (tavernOperationSeq != opId) return@launch
            if (settingsSnapshot !== _uiState.value.settings) {
                finishOperation(tavernRequestId, TAVERN_RESULT_UNCONFIRMED, failed = true)
                _uiState.update {
                    it.copy(tavernLaunchBusy = false, tavernStatusText = TAVERN_RESULT_UNCONFIRMED,
                        proxyLaunchStatusText = PROXY_UNCONFIRMED)
                }
                return@launch
            }
            _uiState.update { it.copy(proxyHealthState = freshProxyState) }

            LogCollector.append("[酒馆] 派发启动任务")
            val tavernHandle = TermuxBridge.dispatchTavernStart(ctx, commandSnapshot, tavernRequestId)
            activeTavernHandle = tavernHandle

            if (!tavernHandle.dispatched) {
                finishOperation(tavernRequestId, TAVERN_TERMUX_NOT_READY, failed = true)
                _uiState.update {
                    it.copy(tavernStatusText = TAVERN_TERMUX_NOT_READY)
                }
            } else {
                finishOperation(tavernRequestId, TAVERN_DISPATCHED)
                _uiState.update {
                    it.copy(tavernStatusText = TAVERN_DISPATCHED)
                }
                tavernResultJob = viewModelScope.launch {
                    val receipt = tavernHandle.result ?: return@launch
                    val firstResult = withTimeoutOrNull(15_000L) { receipt.await() }
                    if (firstResult == null && tavernOperationSeq == opId) {
                        finishOperation(tavernRequestId, TAVERN_RESULT_UNCONFIRMED, failed = true)
                        _uiState.update { it.copy(tavernStatusText = TAVERN_RESULT_UNCONFIRMED) }
                    }
                    val outcome = firstResult ?: receipt.await()
                    if (tavernOperationSeq != opId) return@launch
                    val nextText = when (outcome) {
                        is TermuxCommandOutcome.ExternalAppsDisabled -> TAVERN_TERMUX_NOT_READY
                        is TermuxCommandOutcome.TermuxError,
                        TermuxCommandOutcome.Unconfirmed -> TAVERN_RESULT_UNCONFIRMED
                        is TermuxCommandOutcome.Exited -> when {
                            outcome.tavernBusy -> TAVERN_ALREADY_RUNNING
                            outcome.exitCode == 0 -> TAVERN_EXITED_ZERO
                            else -> TAVERN_START_FAILED
                        }
                    }
                    finishOperation(tavernRequestId, nextText,
                        failed = nextText != TAVERN_ALREADY_RUNNING && nextText != TAVERN_EXITED_ZERO,
                        exitCode = (outcome as? TermuxCommandOutcome.Exited)?.exitCode)
                    _uiState.update { it.copy(tavernStatusText = nextText) }
                }
            }

            when (freshProxyState) {
                ProxyHealthState.ONLINE -> {
                    _uiState.update {
                        it.copy(
                            tavernLaunchBusy = false,
                            proxyLaunchStatusText = PROXY_ALREADY_ONLINE
                        )
                    }
                    refreshServiceStatus(silent = true)
                }

                ProxyHealthState.UNKNOWN, ProxyHealthState.PORT_CONFLICT -> {
                    _uiState.update {
                        it.copy(
                            tavernLaunchBusy = false,
                            proxyLaunchStatusText = if (freshProxyState == ProxyHealthState.PORT_CONFLICT)
                                PROXY_PORT_CONFLICT else PROXY_UNKNOWN_NOT_STARTED
                        )
                    }
                }

                ProxyHealthState.CONFIRMED_OFFLINE -> {
                    if (settingsRepo.deploymentId.isNotEmpty()) {
                        _uiState.update {
                            it.copy(
                                tavernLaunchBusy = false,
                                proxyLaunchStatusText = PROXY_UNKNOWN_NOT_STARTED
                            )
                        }
                        return@launch
                    }
                    val proxyId = beginOperation("启动反代", PROXY_STARTING)
                    _uiState.update { it.copy(tavernProxyOutputId = proxyId) }
                    val dispatchResult = TermuxBridge.startProxyWithoutStop(ctx, settingsSnapshot, proxyId)
                    if (dispatchResult == TermuxDispatchResult.DispatchFailed) {
                        finishOperation(proxyId, PROXY_START_UNCONFIRMED, failed = true)
                        _uiState.update {
                            it.copy(
                                tavernLaunchBusy = false,
                                proxyLaunchStatusText = PROXY_START_UNCONFIRMED
                            )
                        }
                    } else {
                        _uiState.update {
                            it.copy(proxyLaunchStatusText = PROXY_STARTING)
                        }
                        startTavernProxyHealthPolling(opId, settingsSnapshot, proxyId)
                    }
                }
            }
        }
    }

    private fun startTavernProxyHealthPolling(
        opId: Long,
        settings: ProxySettings,
        operationId: String
    ) {
        proxyLaunchJob?.cancel()
        proxyLaunchJob = viewModelScope.launch {
            try {
                val deadline = System.currentTimeMillis() + ACTION_DISPATCH_TIMEOUT_MS
                while (isActive && System.currentTimeMillis() < deadline) {
                    delay(ACTION_DISPATCH_POLL_INTERVAL_MS)
                    if (tavernOperationSeq != opId) return@launch
                    if (settings !== _uiState.value.settings) break
                    val exitCode = LogCollector.operationOutput(operationId)?.exitCode
                    if (exitCode != null && exitCode != 0) {
                        finishOperation(operationId, PROXY_START_UNCONFIRMED, failed = true)
                        refreshServiceStatus(silent = true)
                        _uiState.update {
                            it.copy(tavernLaunchBusy = false, proxyLaunchStatusText = PROXY_START_UNCONFIRMED)
                        }
                        return@launch
                    }
                    val sequence = ++serviceSnapshotSequence
                    val status = apiClient.fetchServiceStatus(settings)
                    if (tavernOperationSeq != opId) return@launch
                    if (status.health == ProxyHealthState.PORT_CONFLICT && acceptServiceSnapshot(sequence, settings)) {
                        finishOperation(operationId, PROXY_PORT_CONFLICT, failed = true)
                        applyProxyHealth(settings, ProxyHealthState.PORT_CONFLICT)
                        _uiState.update {
                            it.copy(tavernLaunchBusy = false, proxyLaunchStatusText = PROXY_PORT_CONFLICT)
                        }
                        return@launch
                    }
                    if (status.online && settingsRepo.deploymentId.isEmpty() &&
                        acceptServiceSnapshot(sequence, settings)
                    ) {
                        finishOperation(operationId, PROXY_ONLINE_CONFIRMED)
                        if (!_uiState.value.service.online) {
                            LogCollector.append("[部署] verified online port=${settings.port}")
                        }
                        settingsRepo.hasDeployed = true
                        settingsRepo.deploySucceeded = true
                        OverlayState.deployStartedAt = 0L
                        _uiState.update {
                            it.copy(
                                service = status,
                                statusLoaded = true,
                                proxyHealthState = ProxyHealthState.ONLINE,
                                hasDeployed = true,
                                deploySucceeded = true,
                                deploying = false,
                                tavernLaunchBusy = false,
                                proxyLaunchStatusText = PROXY_ONLINE_CONFIRMED
                            )
                        }
                        updateOverlaySnapshot(status)
                        return@launch
                    }
                }
                if (tavernOperationSeq != opId) return@launch
                finishOperation(operationId, PROXY_START_UNCONFIRMED, failed = true)
                refreshServiceStatus(silent = true)
                _uiState.update {
                    it.copy(
                        tavernLaunchBusy = false,
                        proxyLaunchStatusText = PROXY_START_UNCONFIRMED
                    )
                }
            } finally {
                if (tavernOperationSeq == opId && _uiState.value.tavernLaunchBusy) {
                    _uiState.update { it.copy(tavernLaunchBusy = false) }
                }
            }
        }
    }

    private data class TermuxProbeOutcome(
        val env: EnvironmentStatus,
        val externalReady: Boolean,
        val externalDisabled: Boolean = false,
        val missingDependencies: List<TermuxDependencyCommand>? = null
    )

    private suspend fun probeTermuxExternalCall(ctx: Context, probeId: String): TermuxProbeOutcome {
        val env = refreshEnvironment()
        val permissionGeneration = termuxPermissionGeneration
        if (!env.termuxInstalled || !env.termuxRunCommandGranted) {
            return TermuxProbeOutcome(env = env, externalReady = false)
        }
        val handle = TermuxBridge.runEnvProbeWithStatus(ctx, probeId)
        if (!handle.dispatched) {
            return TermuxProbeOutcome(env = env, externalReady = false)
        }
        var report: String? = null
        var disabled = false
        try {
            for (poll in 1..24) {
                val body = LogCollector.environmentReport(probeId)
                if (!body.isNullOrBlank()) {
                    report = body
                    break
                }
                if (handle.result?.isCompleted == true) {
                    when (val outcome = handle.result.await()) {
                        is TermuxCommandOutcome.ExternalAppsDisabled -> {
                            disabled = true
                            break
                        }
                        is TermuxCommandOutcome.Exited -> {
                            val latestBody = LogCollector.environmentReport(probeId)
                            if (!latestBody.isNullOrBlank()) {
                                report = latestBody
                            }
                            if (outcome.exitCode == 0) break
                        }
                        is TermuxCommandOutcome.TermuxError,
                        TermuxCommandOutcome.Unconfirmed -> break
                    }
                }
                delay(250)
            }
            if (report == null && !disabled) {
                report = LogCollector.environmentReport(probeId)
            }
        } finally {
            handle.cancelWait()
        }
        val currentEnvironment = refreshEnvironment()
        if (permissionGeneration != termuxPermissionGeneration) {
            return TermuxProbeOutcome(env = currentEnvironment, externalReady = false)
        }
        val lines = report?.lineSequence()?.map(String::trim)?.toSet().orEmpty()
        val missing = if (("PY=OK" in lines || "PY=MISSING" in lines) &&
            ("UV=OK" in lines || "UV=MISSING" in lines)
        ) {
            buildList<TermuxDependencyCommand> {
                if ("PY=MISSING" in lines) add(TermuxDependencyCommand.PYTHON)
                if ("UV=MISSING" in lines) add(TermuxDependencyCommand.UV)
            }
        } else null
        return TermuxProbeOutcome(
            env = currentEnvironment,
            externalReady = !disabled && missing != null,
            externalDisabled = disabled,
            missingDependencies = missing
        )
    }

    private suspend fun probeFreshProxyHealth(settings: ProxySettings): ProxyHealthState =
        apiClient.probeProxyHealth(settings)

    override fun onCleared() {
        interruptDependencyWait()
        if (OverlayState.dependencyOwner === this) OverlayState.dependencyOwner = null
        tavernResultJob?.cancel()
        proxyLaunchJob?.cancel()
        activeTavernHandle?.cancelWait?.invoke()
        super.onCleared()
    }

    private suspend fun buildStatusText(): String {
        val ctx = getApplication<Application>()
        val env = EnvironmentChecker.inspect(ctx)
        val settings = _uiState.value.settings
        val status = apiClient.fetchServiceStatus(settings)
        return buildString {
            appendLine("服务在线：${status.online}")
            appendLine("端口：${settings.port}")
            if (status.online) {
                appendLine("签名引擎：ready=${status.signerReady} running=${status.signerRunning}")
                appendLine("账号数：${status.accounts.size}")
                appendLine("模型数：${status.models.size}")
                if (status.accounts.isEmpty()) appendLine("提示：还没有导入任何账号")
            } else {
                appendLine("Termux 已安装：${env.termuxInstalled}")
                appendLine("Termux 外部调用权限：${env.termuxRunCommandGranted}")
                appendLine("是否安装过：${_uiState.value.hasDeployed}")
            }
            appendLine("代理设置：${settings.proxyUrl.ifBlank { "未设置" }}")
            appendLine("最近日志：")
            appendLine(LogCollector.getLog(30).ifBlank { "（空）" })
        }
    }
}
