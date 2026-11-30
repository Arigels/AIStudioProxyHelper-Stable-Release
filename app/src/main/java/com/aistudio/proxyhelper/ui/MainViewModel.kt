package com.aistudio.proxyhelper.ui

import android.app.Application
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.aistudio.proxyhelper.agent.AgentConfig
import com.aistudio.proxyhelper.agent.AgentEngine
import com.aistudio.proxyhelper.agent.AgentLine
import com.aistudio.proxyhelper.agent.AgentMode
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
import com.aistudio.proxyhelper.termux.TermuxDispatchHandle
import com.aistudio.proxyhelper.termux.TermuxBridge
import com.aistudio.proxyhelper.termux.TermuxCommandOutcome
import com.aistudio.proxyhelper.termux.TermuxDependencyCommand
import com.aistudio.proxyhelper.termux.TermuxRuntimeResult
import com.aistudio.proxyhelper.termux.TermuxDispatchResult
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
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

enum class ModelListState { IDLE, LOADING, CURRENT, UNAVAILABLE }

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

internal const val MPV_INSTALL_FAILED = "mpv 安装失败。请确认 VPN 已连接、Termux 软件源可访问，再重试。"
internal const val SILENT_UNINSTALL_FAILED = "静音保活尚未卸载完成。请重试卸载。"

data class MainUiState(
    val settings: ProxySettings = ProxySettings(),
    val environment: EnvironmentStatus = EnvironmentStatus(),
    val service: ServiceStatus = ServiceStatus(checking = true),
    val hasDeployed: Boolean = false,
    val checkingTermux: Boolean = false,
    val termuxExternalCall: TermuxExternalCallState = TermuxExternalCallState.UNKNOWN,
    val applyingTermuxPermission: Boolean = false,
    val environmentLoaded: Boolean = false,
    val activeProxyAction: TermuxAction? = null,
    val pendingOverlayAction: TermuxAction? = null,
    val deploymentOperation: TermuxOperation? = null,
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
    val runtimeFeedback: String? = null,
    val runtimeFeedbackAction: RuntimeAction? = null,
    val runtimeQueryFailed: Boolean = false,
    val publicNetworkAlert: PublicNetworkRisk? = null,
    val showSecurityKeyDialog: Boolean = false,
    val savingSecurityKeys: Boolean = false,
    val quotaChecking: Boolean = false,
    val savingUsageRecording: Boolean = false,
    val expandedQuotaAccountIds: Set<String> = emptySet(),
    val busyAccountId: String? = null,
    val pendingAccountChanges: Map<String, Boolean> = emptyMap(),
    val bulkAccountTarget: Boolean? = null,
    val modelListState: ModelListState = ModelListState.IDLE,
    val tavernStartCommand: String = "",
    val tavernOperation: TermuxOperation? = null,
    val tavernOverlayPermissionRequired: Boolean = false,
    val tavernStartPending: Boolean = false,
    val proxyOperation: TermuxOperation? = null,
    val visibleProxyStartId: String? = null,
    /** 最近一次网络结论；null 表示网络正常或尚未判定，不显示提示 */
    val networkVerdict: NetworkVerdict? = null,
    /** 最近一次识别到的错误（只读展示用，悬浮窗与账号页共用） */
    val lastError: ErrorFinding? = null,
    val lastErrorAt: Long? = null
) {
    val statusLoaded: Boolean get() = service.health != ProxyHealthState.CHECKING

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
        private const val PROXY_PORT_CONFLICT = ProxyHealthState.PORT_CONFLICT_MESSAGE
        private const val PROXY_UNCONFIRMED = "暂无法确认反代启停结果。请在 Termux 检查对应会话后重试。"
        private const val TERMUX_PROBE_UNCONFIRMED = "未收到 Termux 检测结果，请重新检测。"
        private const val DEPLOY_UNCONFIRMED = "尚未确认部署结果。请打开 Termux 查看原会话，确认原请求已结束或取消后再重试。"
        private const val RUNTIME_UNCONFIRMED = "现象：暂时无法确认执行结果。\n原因：Termux 未返回可核实的状态。\n下一步：打开 Termux 检查是否正常运行，再返回「反代」页查看。"
        private const val RUNTIME_COMMAND_FAILED = "现象：Termux 未能完成操作。\n原因：后台命令执行失败。\n下一步：打开 Termux 检查环境，返回后重试。"
        private const val START_PERMISSION_REQUIRED =
            "无法调用 Termux。尚未授予 Termux 调用权限。点击『申请 Termux 调用』授权后继续。"
        private const val EXTERNAL_APPS_DISABLED =
            "Termux 拒绝启动请求。外部调用未开启。请在 Termux 启用外部调用后重试。"
        private const val TERMUX_FOREGROUND_FAILED =
            "Termux 未切到前台。系统可能限制了切换。请点击 Termux 通知继续，或复制命令后手动运行。"
        private const val TAVERN_OVERLAY_REQUIRED = "请允许 Termux 显示在其他应用上层，返回后再点启动。"
        private const val TERMUX_OVERLAY_REQUIRED = "请在系统设置中允许 Termux 显示在其他应用上层，再试一次。"
        private const val PROXY_ALREADY_ONLINE = "反代已在运行"
        private const val START_CLICK_INTERVAL_MS = 750L
        private const val START_HEALTH_MAX_AGE_MS = 12_000L
        private const val MODEL_REFRESH_INTERVAL_MS = 60_000L
    }

    private val settingsRepo = SettingsRepository(application)
    private val dependencyPrefs = application.getSharedPreferences("termux_dependency_setup", Context.MODE_PRIVATE)
    private val apiClient = ProxyApiClient()
    private var acknowledgedNetworkKey: String? = null
    var foreground = false
        set(value) {
            field = value
            if (value) {
                val request = grantedStart
                grantedStart = null
                if (request != null) dispatchVisibleStart(request)
            }
            if (!value && settingsRepo.deploymentId.startsWith("manual-")) {
                settingsRepo.recordDeploymentSignal(settingsRepo.deploymentId, "started")
            }
        }

    private var runtimeStatusJob: Job? = null
    private var runtimeStatusGeneration = 0L
    // 状态刷新、在途请求和启停代次均由主线程协程协调。
    private var serviceGeneration = 0L
    private val healthProbes = mutableMapOf<String, Deferred<ProxyHealthState>>()
    private var statusRefresh: Deferred<Unit>? = null
    private var detailsRefresh: Deferred<ServiceStatus?>? = null
    private var modelRefresh: Job? = null
    private var modelRequestedAt: Long? = null
    private var modelManagementKey: String? = null
    private var confirmedOnlineAt: Long? = null
    private var dependencyJob: Job? = null
    private data class VisibleCommand(val action: TermuxAction, val tavernCommand: String? = null)

    private var pendingStart: VisibleCommand? = null
    private var grantedStart: VisibleCommand? = null
    private val lastStartClicks = mutableMapOf<TermuxAction, Long>()
    private val startResultJobs = mutableMapOf<String, Job>()
    private var deploymentSettings: ProxySettings? = null
    private var deploymentPermissionGeneration: Long? = null

    private val _uiState = MutableStateFlow(
        MainUiState(
            settings = settingsRepo.load(),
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
        val settings = _uiState.value.settings
        val generation = serviceGeneration
        viewModelScope.launch {
            val verdict = NetworkJudge.judge(getApplication(), settings)
            if (generation == serviceGeneration && !_uiState.value.service.online) {
                _uiState.update { it.copy(networkVerdict = verdict) }
            }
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

    internal fun completeTermuxPermissionRequest(granted: Boolean) {
        setTermuxPermissionRequest(false)
        val pending = pendingStart
        pendingStart = null
        if (pending == null) {
            checkTermuxExternalCall()
        } else if (!granted) {
            showVisibleCommandResult(pending.action, START_PERMISSION_REQUIRED)
        } else if (foreground) {
            dispatchVisibleStart(pending)
        } else {
            grantedStart = pending
        }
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

    private fun invalidateServiceRefresh() {
        serviceGeneration++
        healthProbes.clear()
        statusRefresh = null
        cancelServiceDetails()
        cancelModelRefresh()
        _uiState.update { state ->
            state.copy(pendingAccountChanges = emptyMap(), bulkAccountTarget = null)
        }
    }

    private fun cancelServiceDetails() {
        detailsRefresh?.cancel()
        detailsRefresh = null
    }

    private fun cancelModelRefresh() {
        modelRefresh?.cancel()
        modelRefresh = null
        modelRequestedAt = null
        modelManagementKey = null
        _uiState.update { state ->
            state.copy(
                service = state.service.copy(modelsLoaded = false, models = emptyList()),
                modelListState = ModelListState.IDLE
            )
        }
    }

    private fun blocksServicePolling(): Boolean =
        when (_uiState.value.activeProxyAction) {
            TermuxAction.START_SERVICE, TermuxAction.STOP_SERVICE -> true
            TermuxAction.INSTALL_AND_START -> settingsRepo.deploymentId.isEmpty()
            else -> false
        }

    fun refreshServiceStatus(silent: Boolean = false): Deferred<Unit>? {
        if (blocksServicePolling()) return null
        if (!silent) _uiState.update { it.copy(service = it.service.copy(checking = true)) }
        statusRefresh?.takeUnless { it.isCompleted }?.let { return it }

        val settings = _uiState.value.settings
        val generation = serviceGeneration
        val attempt = settingsRepo.deploymentId
        return viewModelScope.async<Unit>(start = CoroutineStart.LAZY) {
            val wasOnline = _uiState.value.service.online
            var health = probeFreshProxyHealth(settings)
            if (!isCurrentRefresh(settings, generation, attempt)) return@async
            if (health == ProxyHealthState.UNKNOWN && wasOnline) {
                delay(350L)
                if (!isCurrentRefresh(settings, generation, attempt)) return@async
                health = probeFreshProxyHealth(settings)
                if (!isCurrentRefresh(settings, generation, attempt)) return@async
            }
            if (attempt.isNotEmpty()) reconcileDeployment(attempt, settings, health)
            val currentAttempt = settingsRepo.deploymentId
            if (currentAttempt.isNotEmpty() && health == ProxyHealthState.ONLINE) {
                _uiState.update { it.copy(service = it.service.copy(checking = false)) }
                return@async
            }
            applyProxyHealth(settings, health)
            if (health == ProxyHealthState.ONLINE) {
                refreshServiceDetails(settings, generation, currentAttempt, loadModels = true)
            } else if (!silent || wasOnline) {
                judgeNetworkOnce()
            }
        }.also {
            statusRefresh = it
            it.start()
        }
    }

    private fun isCurrentRefresh(settings: ProxySettings, generation: Long, attempt: String): Boolean =
        generation == serviceGeneration && settings === _uiState.value.settings &&
            attempt == settingsRepo.deploymentId && !blocksServicePolling()

    private fun refreshServiceDetails(
        settings: ProxySettings,
        generation: Long,
        attempt: String,
        loadModels: Boolean = false
    ): Deferred<ServiceStatus?> {
        detailsRefresh?.takeIf { it.isActive }?.let { return it }
        return viewModelScope.async<ServiceStatus?>(start = CoroutineStart.LAZY) {
            val details = apiClient.fetchServiceDetails(settings)
            val state = _uiState.value
            if (!isCurrentRefresh(settings, generation, attempt) || !state.service.online) return@async null
            val managementKey = details.apiKeys.firstOrNull()?.key
            if (modelRefresh != null && (details.lastError == null || managementKey != null) &&
                managementKey != modelManagementKey
            ) {
                cancelModelRefresh()
            }
            val current = _uiState.value.service
            val pendingValues = current.accounts
                .filter { it.id in state.pendingAccountChanges }
                .associate { it.id to it.enabled }
            val accounts = details.accounts.map { account ->
                pendingValues[account.id]?.let { account.copy(enabled = it) } ?: account
            }
            val status = details.copy(
                health = current.health,
                checking = current.checking,
                accounts = accounts,
                models = current.models,
                modelsLoaded = current.modelsLoaded
            )
            if (status.accounts.isNotEmpty()) markImportConfirmed()
            _uiState.update { it.copy(service = status) }
            updateOverlaySnapshot(status)
            if (loadModels) refreshModels(settings, generation, attempt)
            status
        }.also {
            detailsRefresh = it
            it.start()
        }
    }

    private fun refreshModels(settings: ProxySettings, generation: Long, attempt: String, force: Boolean = false) {
        val state = _uiState.value
        if (!state.service.online || modelRefresh?.isActive == true ||
            !isCurrentRefresh(settings, generation, attempt)
        ) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (!force && modelRequestedAt?.let { now - it < MODEL_REFRESH_INTERVAL_MS } == true) return
        modelRequestedAt = now
        val managementKey = state.service.apiKeys.firstOrNull()?.key
            ?: modelManagementKey.takeIf { state.service.lastError != null }
        modelManagementKey = managementKey
        _uiState.update { it.copy(modelListState = ModelListState.LOADING) }
        modelRefresh = viewModelScope.launch {
            val models = apiClient.fetchModels(settings, managementKey)
            if (!isCurrentRefresh(settings, generation, attempt) || !_uiState.value.service.online) return@launch
            _uiState.update { current ->
                if (models == null) {
                    current.copy(modelListState = ModelListState.UNAVAILABLE)
                } else {
                    current.copy(
                        modelListState = ModelListState.CURRENT,
                        service = current.service.copy(models = models, modelsLoaded = true)
                    )
                }
            }
        }
    }

    private fun updateOverlaySnapshot(status: ServiceStatus) {
        val ctx = getApplication<Application>()
        val termuxInstalled = EnvironmentChecker.isTermuxInstalled(ctx)
        val phase = ProgressTracker.analyze(LogCollector.getLog(200))
        val state = _uiState.value
        val changingProxy = state.activeProxyAction != null || state.visibleProxyStartId != null || state.deploying
        val visibleError = phase.error.takeIf {
            !status.online && (state.deploying ||
                status.health == ProxyHealthState.CONFIRMED_OFFLINE && !changingProxy)
        }
        val verdict = state.networkVerdict
        val guidance = when {
            status.online && status.accountsLoaded && status.accounts.isEmpty() ->
                "反代服务已上线。请在『导入』页点击『登录 AI Studio』。"
            status.online -> "反代运行中 · 本机地址可在悬浮窗复制"
            status.health == ProxyHealthState.PORT_CONFLICT -> PROXY_PORT_CONFLICT
            state.activeProxyAction == TermuxAction.STOP_SERVICE -> "停止中…"
            changingProxy && !state.deploying -> "启动中…"
            status.health == ProxyHealthState.CHECKING -> status.health.label
            status.health == ProxyHealthState.UNKNOWN && !state.deploying -> status.health.label
            verdict != null -> verdict.message
            visibleError != null && visibleError.contains("403") ->
                "Google 拒绝了访问。请先确认网络能正常访问 Google。请前往『导入』页重新登录 AI Studio 并导入该账号。"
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
                health = status.health,
                changingProxy = changingProxy,
                tavernStartPending = state.tavernStartPending,
                accountsLoaded = status.accountsLoaded,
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
        val previous = _uiState.value
        val sameEndpoint = normalized.localBaseUrl == previous.settings.localBaseUrl
        if (!sameEndpoint) {
            confirmedOnlineAt = null
            lastVerdictAt = 0L
        }
        invalidateServiceRefresh()
        settingsRepo.save(normalized)
        _uiState.update {
            it.copy(
                settings = normalized,
                service = ServiceStatus(
                    health = if (sameEndpoint) {
                        previous.service.health
                    } else ProxyHealthState.CHECKING,
                    checking = true
                ),
                networkVerdict = if (sameEndpoint) it.networkVerdict else null,
                visibleProxyStartId = null,
                snackbarMessage = "部署配置已保存（端口 ${normalized.port}）"
            )
        }
        updateOverlaySnapshot(_uiState.value.service)
        refreshServiceStatus(silent = false)
    }

    fun confirmClientConnection() {
        if (!_uiState.value.canConfirmClientConnection) return
        settingsRepo.clientConnectionConfirmed = true
        _uiState.update { it.copy(clientConnectionConfirmed = true) }
    }

    fun refreshRuntimeStatus() {
        if (_uiState.value.runtimeAction != null || runtimeStatusJob?.isActive == true) return
        val generation = runtimeStatusGeneration
        runtimeStatusJob = viewModelScope.launch {
            do {
                val result = TermuxBridge.runRuntimeCommand(getApplication(), RuntimeAction.STATUS, 10_000L)
                if (generation != runtimeStatusGeneration) return@launch
                val report = result.report
                _uiState.update { state ->
                    val recovered = when (state.runtimeFeedbackAction) {
                        RuntimeAction.INSTALL_MPV -> report?.install == RuntimeInstall.NEEDS_SCRIPT
                        RuntimeAction.UNINSTALL -> report?.install == RuntimeInstall.NEEDS_MPV &&
                            state.runtimeFeedback == SILENT_UNINSTALL_FAILED
                        else -> false
                    }
                    state.copy(
                        runtimeReport = report,
                        runtimeQueryFailed = report == null,
                        runtimeFeedbackAction = state.runtimeFeedbackAction.takeUnless { recovered },
                        runtimeFeedback = state.runtimeFeedback.takeUnless { recovered }
                    )
                }
                if (report?.install != RuntimeInstall.INSTALLING_MPV || !foreground) break
                delay(4_000L)
            } while (foreground)
        }
    }

    fun performRuntimeAction(action: RuntimeAction) {
        if (action == RuntimeAction.STATUS) {
            refreshRuntimeStatus()
            return
        }
        val state = _uiState.value
        if (state.runtimeAction != null || state.runtimeReport?.allows(action) != true) return
        runtimeStatusGeneration++
        runtimeStatusJob?.cancel()
        runtimeStatusJob = null
        val outputId = java.util.UUID.randomUUID().toString()
        _uiState.update {
            it.copy(runtimeAction = action, runtimeFeedback = null, runtimeFeedbackAction = null)
        }
        viewModelScope.launch {
            val timeout = if (action == RuntimeAction.INSTALL_MPV) 15_000L else 25_000L
            val result = TermuxBridge.runRuntimeCommand(getApplication(), action, timeout, outputId)
            val message = runtimeActionMessage(action, result)
            _uiState.update {
                it.copy(
                    runtimeReport = result.report,
                    runtimeQueryFailed = result.report == null,
                    runtimeAction = null,
                    runtimeFeedback = message,
                    runtimeFeedbackAction = action.takeIf { message != null }
                )
            }
            refreshRuntimeStatus()
        }
    }

    private fun runtimeActionMessage(action: RuntimeAction, result: TermuxRuntimeResult): String? {
        val report = result.report
        if (result.accessUnavailable) {
            return "请授权 Termux 外部调用，重新检测后再试。"
        }
        if (report != null && !result.commandFailed) {
            when (action) {
                RuntimeAction.INSTALL_WAKE -> if (report.wakeInstalled == true) return "唤醒锁自动申请已安装。"
                RuntimeAction.UNINSTALL_WAKE -> if (report.wakeInstalled == false) return "已取消自动申请唤醒锁。"
                RuntimeAction.INSTALL_MPV -> if (report.install == RuntimeInstall.NEEDS_SCRIPT) return null
                RuntimeAction.PREPARE -> if (report.install == RuntimeInstall.NEEDS_AUTOSTART) return null
                RuntimeAction.AUTOSTART, RuntimeAction.SILENT_ON ->
                    if (report.silentEnabled == true && report.playback == RuntimePlayback.ON) return null
                RuntimeAction.SILENT_OFF ->
                    if (report.silentEnabled == false && report.playback == RuntimePlayback.OFF) return null
                RuntimeAction.UNINSTALL ->
                    if (report.install == RuntimeInstall.NEEDS_MPV && report.playback == RuntimePlayback.OFF) {
                        return "静音保活已卸载。"
                    }
                RuntimeAction.STATUS -> return null
            }
        }
        if (report?.install == RuntimeInstall.INSTALLING_MPV && action == RuntimeAction.INSTALL_MPV) return null
        if (report == null && !result.commandFailed) return RUNTIME_UNCONFIRMED
        return when (report?.failure) {
            "busy" -> "Termux 正在处理保活设置。请重新检测后再试。"
            "state" -> "静音保活状态已变化。请重新检测。"
            "startup" -> "未能设置 Bash 自启动。请检查 Termux 的 Bash 启动文件是否可写，再重试。"
            else -> when (action) {
                RuntimeAction.INSTALL_MPV -> MPV_INSTALL_FAILED
                RuntimeAction.PREPARE -> "未能准备保活脚本和音轨。请重新检测后重试。"
                RuntimeAction.AUTOSTART, RuntimeAction.SILENT_ON -> "静音保活未能开始播放。请重新检测后重试。"
                RuntimeAction.SILENT_OFF -> "暂无法确认静音保活已停止。请重新检测后重试。"
                RuntimeAction.UNINSTALL -> SILENT_UNINSTALL_FAILED
                else -> RUNTIME_COMMAND_FAILED
            }
        }
    }

    internal fun executeTermuxAction(action: TermuxAction): TermuxActionHandoff =
        executeTermuxActionInternal(action, skipVpnCheck = false)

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

    internal fun stopServiceForNetworkRisk(): TermuxActionHandoff {
        val current = _uiState.value.publicNetworkAlert
        if (current != null) {
            acknowledgedNetworkKey = current.key
        }
        _uiState.update { it.copy(publicNetworkAlert = null) }
        return executeTermuxAction(TermuxAction.STOP_SERVICE)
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

            if (_uiState.value.settings !== oldSettings) {
                _uiState.update { it.copy(savingSecurityKeys = false) }
                return@launch
            }
            val updated = oldSettings.copy(
                webPassword = cleanPwd,
                apiTestKey = cleanApiKey.ifBlank { cleanPwd }.ifBlank { oldSettings.apiTestKey }
            )
            invalidateServiceRefresh()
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
            if (_uiState.value.settings !== currentSettings) return@launch
            if (ok && item != null && item.key.isNotBlank()) {
                val updated = currentSettings.copy(apiTestKey = item.key)
                invalidateServiceRefresh()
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
            val settings = _uiState.value.settings
            val (ok, msg) = apiClient.deleteApiKey(settings, key)
            if (_uiState.value.settings !== settings) return@launch
            if (ok) {
                invalidateServiceRefresh()
                refreshServiceStatus(silent = true)
            }
            _uiState.update { it.copy(snackbarMessage = msg) }
        }
    }

    private fun executeTermuxActionInternal(
        action: TermuxAction,
        skipVpnCheck: Boolean,
        restart: Boolean = false,
        fromOverlay: Boolean = false
    ): TermuxActionHandoff {
        if (fromOverlay && !_uiState.value.environmentLoaded) return TermuxActionHandoff.WAITING
        if (!restart && (action == TermuxAction.START_TAVERN || action == TermuxAction.START_SERVICE ||
                action == TermuxAction.STOP_SERVICE)
        ) {
            if (fromOverlay && _uiState.value.applyingTermuxPermission) return TermuxActionHandoff.WAITING
            val tavernCommand = if (action == TermuxAction.START_TAVERN) settingsRepo.getTavernStartCommand() else null
            if (tavernCommand?.isBlank() == true) {
                showVisibleCommandResult(action, "请先填写酒馆启动指令。")
                return TermuxActionHandoff.FINISHED
            }
            return dispatchVisibleStart(VisibleCommand(action, tavernCommand))
        }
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
        if (state.activeProxyAction != null || state.checkingTermux ||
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
        val tracked = deploy || restart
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
            val id = java.util.UUID.randomUUID().toString()
            if (!deploy) {
                LogCollector.beginOperation(id)
                _uiState.value.proxyOperation?.let { startResultJobs.remove(it.id)?.cancel() }
            }
            invalidateServiceRefresh()
            _uiState.update {
                it.copy(
                    activeProxyAction = action,
                    visibleProxyStartId = null,
                    deploymentOperation = if (deploy) TermuxOperation(id) else it.deploymentOperation,
                    proxyOperation = if (deploy) it.proxyOperation else TermuxOperation(id)
                )
            }
            updateOverlaySnapshot(_uiState.value.service)
            viewModelScope.launch {
                val generation = termuxPermissionGeneration
                try {
                    if (!env.termuxInstalled || !env.termuxRunCommandGranted) {
                        finishOperation(id, "未授予 Termux 调用权限，可再次申请。")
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
                            finishOperation(id, DEPLOY_UNCONFIRMED)
                            return@launch
                        }
                        val missing = probe.missingDependencies
                        if (!probe.externalReady || missing == null) {
                            val result = if (probe.externalDisabled) "Termux 尚未开启外部调用。" else TERMUX_PROBE_UNCONFIRMED
                            finishOperation(id, result)
                            return@launch
                        }
                        if (missing.isNotEmpty()) {
                            setDependencySetup(DependencySetup(missing))
                            finishOperation(id, "请先补装 Termux 依赖。")
                            return@launch
                        }
                    }
                    val health = probeFreshProxyHealth(settings)
                    refreshEnvironment()
                    if (!proxyOperationCurrent(settings, generation)) {
                        finishOperation(id, if (deploy) DEPLOY_UNCONFIRMED else PROXY_UNCONFIRMED)
                        return@launch
                    }
                    when {
                        health == ProxyHealthState.PORT_CONFLICT || health == ProxyHealthState.UNKNOWN -> {
                            if (health == ProxyHealthState.PORT_CONFLICT || !_uiState.value.service.online) {
                                applyProxyHealth(settings, health)
                            }
                            val result = when {
                                health == ProxyHealthState.PORT_CONFLICT -> PROXY_PORT_CONFLICT
                                deploy -> DEPLOY_UNCONFIRMED
                                else -> PROXY_UNCONFIRMED
                            }
                            finishOperation(id, result)
                            return@launch
                        }
                        health == ProxyHealthState.ONLINE && !restart -> {
                            applyProxyHealth(settings, health)
                            finishOperation(id, "反代已在线，继续使用当前服务。")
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
                    val startHandle = if (restart) {
                        if (!TermuxBridge.openTermux(ctx)) showMessage(TERMUX_FOREGROUND_FAILED)
                        TermuxBridge.dispatchProxyStart(ctx, settings, id, restart = restarting)
                    } else null
                    val dispatched = startHandle?.dispatched
                        ?: (TermuxBridge.runInTermux(ctx, action, settings, id) == TermuxDispatchResult.SentToTermux)
                    if (!dispatched) {
                        if (deploy) {
                            settingsRepo.endDeployment(false)
                            deploymentSettings = null
                            deploymentPermissionGeneration = null
                        }
                        finishOperation(id, "Termux 命令发送失败。请检查 Termux 授权后重试。")
                        return@launch
                    }
                    if (deploy) {
                        OverlayState.deployStartedAt = settingsRepo.deploymentTime
                        _uiState.update { it.copy(deploying = true, awaitingConfirmation = false,
                            deployMessage = "Termux 外部调用已就绪。\n正在等待 Termux 部署，请查看原会话的进度。") }
                    } else {
                        try {
                            monitorProxyRestart(settings, generation, id, restarting, startHandle)
                        } finally {
                            startHandle?.cancelWait?.invoke()
                        }
                    }
                } finally {
                    if (!deploy || settingsRepo.deploymentId != id) {
                        invalidateServiceRefresh()
                        _uiState.update { it.copy(activeProxyAction = null) }
                        updateOverlaySnapshot(_uiState.value.service)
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

    private fun finishOperation(id: String, result: String, tavernOverlayPermissionRequired: Boolean = false) {
        _uiState.update { state ->
            when (id) {
                state.deploymentOperation?.id -> state.copy(deploymentOperation = TermuxOperation(id, result))
                state.proxyOperation?.id -> state.copy(proxyOperation = TermuxOperation(id, result))
                state.tavernOperation?.id -> state.copy(
                    tavernOperation = TermuxOperation(id, result),
                    tavernOverlayPermissionRequired = tavernOverlayPermissionRequired
                )
                else -> state
            }
        }
    }

    private fun applyProxyHealth(settings: ProxySettings, health: ProxyHealthState) {
        if (settings !== _uiState.value.settings) return
        val previous = _uiState.value.service
        val online = health == ProxyHealthState.ONLINE
        val status = (if (online && previous.online) previous else ServiceStatus()).copy(
            checking = false, health = health
        )
        if (online) {
            if (!previous.online) LogCollector.append("[部署] verified online port=${settings.port}")
            confirmedOnlineAt = android.os.SystemClock.elapsedRealtime()
            settingsRepo.hasDeployed = true
            settingsRepo.deploySucceeded = true
            OverlayState.deployStartedAt = 0L
        } else {
            confirmedOnlineAt = null
            if (previous.online) invalidateServiceRefresh()
        }
        _uiState.update {
            val confirmedStart = online && it.visibleProxyStartId != null &&
                it.visibleProxyStartId == it.proxyOperation?.id
            it.copy(service = status, networkVerdict = if (online) null else it.networkVerdict,
                proxyOperation = if (confirmedStart) it.proxyOperation?.copy(result = "反代已启动。") else it.proxyOperation,
                visibleProxyStartId = if (online) null else it.visibleProxyStartId,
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
                else -> DEPLOY_UNCONFIRMED
            }
            _uiState.update { it.copy(deploying = false, activeProxyAction = null,
                awaitingConfirmation = false, deploymentOperation = null, deployMessage = if (online) "" else result) }
        } else {
            val elapsed = System.currentTimeMillis() - settingsRepo.deploymentTime
            val unconfirmed = when {
                manual || started -> elapsed > 30 * 60_000L
                else -> elapsed > ACTION_DISPATCH_TIMEOUT_MS
            }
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
        deploymentSettings = null
        deploymentPermissionGeneration = null
        settingsRepo.endDeployment(false)
        OverlayState.deployStartedAt = 0L
        _uiState.update { it.copy(deploying = false, activeProxyAction = null, awaitingConfirmation = false, deployMessage = "", deploymentOperation = null) }
    }

    private suspend fun monitorProxyRestart(
        settings: ProxySettings,
        generation: Long,
        id: String,
        restart: Boolean,
        startHandle: TermuxDispatchHandle?
    ) {
        val deadline = android.os.SystemClock.elapsedRealtime() + ACTION_DISPATCH_TIMEOUT_MS
        var sawOffline = false
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            delay(ACTION_DISPATCH_POLL_INTERVAL_MS)
            val health = probeFreshProxyHealth(settings)
            refreshEnvironment()
            if (!proxyOperationCurrent(settings, generation)) break
            val output = LogCollector.operationOutput(id)
            val receipt = startHandle?.result
            val outcome = if (receipt?.isCompleted == true) receipt.await() else null
            val failure = startFailureMessage(outcome, TermuxAction.START_SERVICE, settings.port)
            val exit = output?.exitCode ?: (outcome as? TermuxCommandOutcome.Exited)?.exitCode
            if (failure != null || (exit != null && exit != 0)) {
                val result = failure ?: if (exit == 78) "无法确认当前监听进程，请检查后重试。"
                    else "重启反代失败（退出码 $exit）。请在 Termux 查看对应会话后重试。"
                finishOperation(id, result)
                return
            }
            if (health == ProxyHealthState.PORT_CONFLICT) {
                applyProxyHealth(settings, health)
                finishOperation(id, PROXY_PORT_CONFLICT)
                return
            }
            if (health == ProxyHealthState.CONFIRMED_OFFLINE) sawOffline = true
            if (health == ProxyHealthState.ONLINE &&
                (!restart || sawOffline || output?.lines?.contains("Termux 已进入反代启动步骤。") == true)
            ) {
                applyProxyHealth(settings, health)
                finishOperation(id, "反代已启动。")
                return
            }
        }
        termuxProbePending = true
        finishOperation(id, PROXY_UNCONFIRMED)
    }

    fun copyActionCommand(action: TermuxAction) {
        val deploy = action == TermuxAction.INSTALL_AND_START
        if ((action != TermuxAction.START_SERVICE && _uiState.value.checkingTermux) ||
            _uiState.value.activeProxyAction != null ||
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

    fun onBuiltInLoginResult(success: Boolean, message: String, importedCount: Int = if (success) 1 else 0) {
        val cleanMsg = message.ifBlank {
            if (success) "账号已导入本机反代。" else "导入失败。请检查反代服务后重试。"
        }
        if (success) {
            val hadAccountBefore = settingsRepo.hasImportedAccount || _uiState.value.service.accounts.isNotEmpty()
            markImportConfirmed()
            cancelServiceDetails()
            refreshServiceStatus(silent = true)
            _uiState.update {
                it.copy(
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
        if (_uiState.value.quotaChecking) return
        _uiState.update { it.copy(quotaChecking = true) }
        viewModelScope.launch {
            val settings = _uiState.value.settings
            val generation = serviceGeneration
            val attempt = settingsRepo.deploymentId
            val previousModelRefresh = modelRefresh
            val modelAlreadyLoading = previousModelRefresh?.isActive == true
            try {
                refreshServiceStatus(silent = true)?.await() ?: return@launch
                if (settings !== _uiState.value.settings || blocksServicePolling()) return@launch
                val status = _uiState.value.service
                val message = when {
                    status.health == ProxyHealthState.PORT_CONFLICT -> PROXY_PORT_CONFLICT
                    !status.online -> status.health.label
                    !isCurrentRefresh(settings, generation, attempt) -> return@launch
                    else -> {
                        // An account write may have invalidated the detail request in the health refresh.
                        val details = detailsRefresh?.takeUnless { it.isCancelled }
                            ?: refreshServiceDetails(settings, generation, attempt)
                        details.join()
                        if (!isCurrentRefresh(settings, generation, attempt)) return@launch
                        if (modelRefresh == null || (!modelAlreadyLoading && modelRefresh === previousModelRefresh)) {
                            refreshModels(settings, generation, attempt, force = true)
                        }
                        val current = _uiState.value
                        val service = current.service
                        val todayCalls = service.accounts.sumOf { it.todayTotalRequests }
                        val modelCount = if (current.modelListState == ModelListState.CURRENT) {
                            "，可用模型 ${service.models.size} 个"
                        } else ""
                        when {
                            service.lastError != null -> service.lastError
                            details.isCancelled -> return@launch
                            else -> "已同步管理台数据：${service.accounts.size} 个账号，今日调用 $todayCalls 次$modelCount"
                        }
                    }
                }
                if (showToast) showMessage(message)
            } finally {
                _uiState.update { it.copy(quotaChecking = false) }
            }
        }
    }

    fun setUsageRecording(enabled: Boolean) {
        val state = _uiState.value
        val confirmed = state.service.usageRecordingEnabled
        if (state.savingUsageRecording || !state.service.online ||
            confirmed == null || confirmed == enabled || blocksServicePolling()
        ) return

        val generation = serviceGeneration
        _uiState.update { it.copy(savingUsageRecording = true) }
        viewModelScope.launch {
            try {
                val saved = apiClient.setUsageRecording(state.settings, enabled)
                val current = _uiState.value
                if (generation != serviceGeneration || current.settings !== state.settings || !current.service.online) {
                    return@launch
                }
                if (saved == null) {
                    showMessage("记录设置未保存，请重试。")
                } else {
                    // A detail request started before the write may still carry the old switch value.
                    cancelServiceDetails()
                    _uiState.update { it.copy(service = it.service.copy(usageRecordingEnabled = saved)) }
                    refreshServiceDetails(state.settings, generation, settingsRepo.deploymentId)
                }
            } finally {
                _uiState.update { it.copy(savingUsageRecording = false) }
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
        val state = _uiState.value
        if (!state.service.online || blocksServicePolling() || state.bulkAccountTarget != null ||
            accountId in state.pendingAccountChanges || state.busyAccountId == accountId
        ) return
        val account = state.service.accounts.firstOrNull { it.id == accountId } ?: return
        val target = enabled ?: !account.enabled
        if (target == account.enabled) return
        val generation = serviceGeneration
        val attempt = settingsRepo.deploymentId
        viewModelScope.launch {
            val (_, message) = requestAccountEnabled(state.settings, generation, attempt, accountId, target)
                ?: return@launch
            showMessage(message)
            refreshServiceDetails(state.settings, generation, attempt)
        }
    }

    fun setAllAccountsEnabled(enabled: Boolean) {
        val state = _uiState.value
        if (!state.service.online || blocksServicePolling() || state.bulkAccountTarget != null ||
            state.pendingAccountChanges.isNotEmpty() || state.busyAccountId != null
        ) return
        val targets = state.service.accounts.filter { it.enabled != enabled }
        if (targets.isEmpty()) return
        val generation = serviceGeneration
        val attempt = settingsRepo.deploymentId
        _uiState.update { it.copy(bulkAccountTarget = enabled) }
        viewModelScope.launch {
            var success = 0
            var failed = 0
            for (account in targets) {
                val (confirmed, message) = requestAccountEnabled(
                    state.settings, generation, attempt, account.id, enabled
                ) ?: run {
                    if (generation == serviceGeneration && state.settings === _uiState.value.settings) {
                        _uiState.update { it.copy(bulkAccountTarget = null) }
                    }
                    return@launch
                }
                if (confirmed == enabled) {
                    success++
                } else {
                    failed++
                    LogCollector.append(
                        "批量${if (enabled) "启用" else "停用"}账号失败：${account.email ?: account.name} · $message"
                    )
                }
            }
            val action = if (enabled) "启用" else "停用"
            val message = when {
                failed == 0 -> "已全部$action（$success 个账号）"
                success == 0 -> "全部失败：$failed 个账号未能切换，失败原因见日志"
                else -> "部分失败：成功 $success 个，失败 $failed 个，失败原因见日志"
            }
            _uiState.update { it.copy(bulkAccountTarget = null, snackbarMessage = message) }
            refreshServiceDetails(state.settings, generation, attempt)
        }
    }

    private suspend fun requestAccountEnabled(
        settings: ProxySettings,
        generation: Long,
        attempt: String,
        accountId: String,
        enabled: Boolean
    ): Pair<Boolean?, String>? {
        if (!isCurrentRefresh(settings, generation, attempt) || !_uiState.value.service.online) return null
        _uiState.update { it.copy(pendingAccountChanges = it.pendingAccountChanges + (accountId to enabled)) }
        try {
            val result = apiClient.toggleAccount(settings, accountId, enabled)
            if (!isCurrentRefresh(settings, generation, attempt) || !_uiState.value.service.online) return null
            // A detail request started before this reply may still hold the old account value.
            cancelServiceDetails()
            val confirmed = result.first
            _uiState.update { state ->
                val accounts = if (confirmed == null) {
                    state.service.accounts
                } else {
                    state.service.accounts.map {
                        if (it.id == accountId) it.copy(enabled = confirmed) else it
                    }
                }
                state.copy(
                    pendingAccountChanges = state.pendingAccountChanges - accountId,
                    service = state.service.copy(accounts = accounts)
                )
            }
            if (confirmed != null) updateOverlaySnapshot(_uiState.value.service)
            return result
        } finally {
            if (generation == serviceGeneration && settings === _uiState.value.settings &&
                accountId in _uiState.value.pendingAccountChanges
            ) {
                _uiState.update { it.copy(pendingAccountChanges = it.pendingAccountChanges - accountId) }
            }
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
            val health = state.service.health
            val status = if (health == ProxyHealthState.PORT_CONFLICT) PROXY_PORT_CONFLICT else health.label
            _uiState.update {
                it.copy(agentAnswer = "当前书签为「本地反代」。$status 请到「反代」页检查服务，或切换书签。")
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

    private fun showVisibleCommandResult(
        action: TermuxAction,
        message: String,
        tavernOverlayPermissionRequired: Boolean = false
    ) {
        val operation = TermuxOperation(java.util.UUID.randomUUID().toString(), message)
        _uiState.update {
            if (action == TermuxAction.START_TAVERN) it.copy(
                tavernOperation = operation,
                tavernOverlayPermissionRequired = tavernOverlayPermissionRequired
            ) else it.copy(proxyOperation = operation)
        }
    }

    private fun dispatchVisibleStart(request: VisibleCommand): TermuxActionHandoff {
        val action = request.action
        val tavern = action == TermuxAction.START_TAVERN
        val stopping = action == TermuxAction.STOP_SERVICE
        val state = _uiState.value
        if ((tavern && state.tavernStartPending) ||
            (!tavern && (state.activeProxyAction != null || state.visibleProxyStartId != null))
        ) return TermuxActionHandoff.FINISHED
        if (dependencyJob?.isActive == true || state.dependencySetup != null || state.deploying ||
            settingsRepo.deploymentId.isNotEmpty() || state.applyingTermuxPermission
        ) {
            showVisibleCommandResult(action, "Termux 正在执行其他操作，请在操作结束后重试。")
            return TermuxActionHandoff.FINISHED
        }

        val env = refreshEnvironment()
        if (!env.termuxInstalled) {
            showVisibleCommandResult(action, "请先安装 Termux。")
            return TermuxActionHandoff.NEEDS_INSTALL
        }
        if (!env.termuxRunCommandGranted) {
            if (pendingStart == null) pendingStart = request
            showVisibleCommandResult(action, START_PERMISSION_REQUIRED)
            return TermuxActionHandoff.NEEDS_PERMISSION
        }
        pendingStart = null
        val now = android.os.SystemClock.elapsedRealtime()
        val onlineAge = confirmedOnlineAt?.let { now - it }
        if (action == TermuxAction.START_SERVICE && state.service.health == ProxyHealthState.ONLINE &&
            onlineAge != null && onlineAge in 0..START_HEALTH_MAX_AGE_MS
        ) {
            showVisibleCommandResult(action, PROXY_ALREADY_ONLINE)
            return TermuxActionHandoff.FINISHED
        }

        val ctx = getApplication<Application>()
        if (_uiState.value.termuxExternalCall == TermuxExternalCallState.DISABLED) {
            showVisibleCommandResult(action, EXTERNAL_APPS_DISABLED)
            return TermuxActionHandoff.FINISHED
        }
        if (TermuxBridge.termuxOverlayAllowed(ctx) == false) {
            showVisibleCommandResult(
                action,
                if (tavern) TAVERN_OVERLAY_REQUIRED else TERMUX_OVERLAY_REQUIRED,
                tavernOverlayPermissionRequired = tavern
            )
            return TermuxActionHandoff.FINISHED
        }
        if (lastStartClicks[action]?.let { now - it < START_CLICK_INTERVAL_MS } == true) {
            return TermuxActionHandoff.FINISHED
        }
        lastStartClicks[action] = now

        val id = java.util.UUID.randomUUID().toString()
        val settings = state.settings
        val previous = if (tavern) state.tavernOperation else state.proxyOperation
        previous?.let { startResultJobs.remove(it.id)?.cancel() }
        val operation = TermuxOperation(id)
        _uiState.update {
            if (tavern) it.copy(
                tavernOperation = operation,
                tavernOverlayPermissionRequired = false,
                tavernStartPending = true
            ) else it.copy(
                proxyOperation = operation,
                activeProxyAction = if (stopping) action else null,
                visibleProxyStartId = if (stopping) null else id
            )
        }
        if (!tavern) invalidateServiceRefresh()
        updateOverlaySnapshot(_uiState.value.service)

        // Proxy actions keep the launcher handoff. Tavern opens its own session through RUN_COMMAND.
        if (!tavern && !TermuxBridge.openTermux(ctx)) {
            finishOperation(id, TERMUX_FOREGROUND_FAILED)
            finishVisibleCommand(action, id)
            return TermuxActionHandoff.FINISHED
        }
        val handle = when (action) {
            TermuxAction.START_TAVERN -> TermuxBridge.dispatchTavernStart(ctx, requireNotNull(request.tavernCommand), id)
            TermuxAction.START_SERVICE -> TermuxBridge.dispatchProxyStart(ctx, settings, id, keepFailureWindow = true)
            TermuxAction.STOP_SERVICE -> TermuxBridge.dispatchProxyStop(ctx, settings, id)
            else -> error("不支持的 Termux 前台操作")
        }
        if (!handle.dispatched) {
            val granted = refreshEnvironment().termuxRunCommandGranted
            val failure = if (granted) "Termux 命令发送失败。请检查 Termux 调用权限和对应会话。"
                else START_PERMISSION_REQUIRED
            finishOperation(id, failure)
            finishVisibleCommand(action, id)
            return TermuxActionHandoff.FINISHED
        }

        finishOperation(id, if (stopping) "正在等待停服结果…" else "已发送${action.title}命令")
        if (action == TermuxAction.START_SERVICE) refreshServiceStatus(silent = true)
        recordVisibleCommand(action, id, handle, settings)
        return TermuxActionHandoff.COMMAND
    }

    private fun finishVisibleCommand(action: TermuxAction, id: String) {
        val state = _uiState.value
        when (action) {
            TermuxAction.START_TAVERN -> {
                if (state.tavernOperation?.id != id || !state.tavernStartPending) return
                _uiState.update { it.copy(tavernStartPending = false) }
            }
            TermuxAction.START_SERVICE -> {
                if (state.visibleProxyStartId != id) return
                _uiState.update { it.copy(visibleProxyStartId = null) }
            }
            TermuxAction.STOP_SERVICE -> {
                if (state.proxyOperation?.id != id || state.activeProxyAction != action) return
                invalidateServiceRefresh()
                _uiState.update { it.copy(activeProxyAction = null) }
            }
            else -> return
        }
        updateOverlaySnapshot(_uiState.value.service)
        if (action != TermuxAction.START_TAVERN) refreshServiceStatus(silent = true)
    }

    private fun recordVisibleCommand(
        action: TermuxAction,
        id: String,
        handle: TermuxDispatchHandle,
        settings: ProxySettings
    ) {
        val stopping = action == TermuxAction.STOP_SERVICE
        val proxyStart = action == TermuxAction.START_SERVICE
        val tavern = action == TermuxAction.START_TAVERN
        val port = if (tavern) null else settings.port.coerceIn(1024, 65535)
        val unconfirmed = if (tavern) "暂未确认酒馆启动结果。请查看 Termux 酒馆会话。"
            else "暂无法确认${action.title}结果。请检查 Termux 的上层显示权限和对应会话。"
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                val result = requireNotNull(handle.result)
                val early = withTimeoutOrNull(ACTION_DISPATCH_TIMEOUT_MS) { result.await() }
                if (early == null) {
                    if (!proxyStart || !_uiState.value.service.online) finishOperation(id, unconfirmed)
                    finishVisibleCommand(action, id)
                }
                val outcome = early ?: result.await()
                val overlayPermissionDenied = tavern &&
                    (outcome as? TermuxCommandOutcome.TermuxError)?.overlayPermissionDenied == true
                val failure = startFailureMessage(outcome, action, port)
                val message = when {
                    overlayPermissionDenied -> TAVERN_OVERLAY_REQUIRED
                    failure != null -> failure
                    outcome == TermuxCommandOutcome.Unconfirmed ->
                        if (proxyStart && _uiState.value.service.online) "反代已启动。" else unconfirmed
                    !stopping -> "${action.title}命令已执行结束。"
                    _uiState.value.proxyOperation?.id != id || settings !== _uiState.value.settings -> PROXY_UNCONFIRMED
                    else -> {
                        val health = probeFreshProxyHealth(settings)
                        if (_uiState.value.proxyOperation?.id != id || settings !== _uiState.value.settings) {
                            PROXY_UNCONFIRMED
                        } else if (health == ProxyHealthState.ONLINE || health == ProxyHealthState.PORT_CONFLICT) {
                            applyProxyHealth(settings, health)
                            "停服会话已结束，当前端口仍有响应。请检查后重试。"
                        } else {
                            getApplication<Application>().getSharedPreferences("aistudio_tutorial", Context.MODE_PRIVATE)
                                .edit().putLong("manual_stop_at", System.currentTimeMillis()).apply()
                            applyProxyHealth(settings, ProxyHealthState.CONFIRMED_OFFLINE)
                            "反代已停止。"
                        }
                    }
                }
                finishOperation(id, message, tavernOverlayPermissionRequired = overlayPermissionDenied)
            } finally {
                handle.cancelWait()
                finishVisibleCommand(action, id)
                startResultJobs.remove(id)
            }
        }
        startResultJobs[id] = job
        job.start()
    }

    private fun startFailureMessage(
        outcome: TermuxCommandOutcome?,
        action: TermuxAction,
        proxyPort: Int?
    ): String? = when (outcome) {
        TermuxCommandOutcome.ExternalAppsDisabled -> EXTERNAL_APPS_DISABLED
        is TermuxCommandOutcome.TermuxError ->
            if (action == TermuxAction.START_TAVERN) {
                "Termux 未能执行酒馆启动请求（错误 ${outcome.err}）。请查看 Termux 酒馆会话。"
            } else {
                "Termux 拒绝执行请求（错误 ${outcome.err}）。请检查 Termux 的上层显示权限和对应会话。"
            }
        is TermuxCommandOutcome.Exited -> when {
            outcome.exitCode == 0 -> null
            proxyPort != null && outcome.exitCode == 98 -> portOccupiedMessage(proxyPort)
            proxyPort != null && outcome.exitCode == 66 -> "找不到反代安装目录。请检查『安装目录』设置。"
            proxyPort != null && outcome.exitCode == 78 -> "无法确认当前监听进程，请检查后重试。"
            proxyPort != null && outcome.exitCode == 79 -> "已请求停止反代，仍无法确认服务已退出。请查看 Termux 停服会话。"
            outcome.exitCode == 126 && action == TermuxAction.START_TAVERN ->
                "启动酒馆失败（退出码 126）。请查看 Termux 酒馆会话中的报错。"
            outcome.exitCode == 126 ->
                "${action.title} 失败（退出码 126）。请检查 Termux 的上层显示权限和对应会话。"
            else -> "${action.title} 失败（退出码 ${outcome.exitCode}）。请在 Termux 查看对应会话后重试。"
        }
        else -> null
    }

    private fun portOccupiedMessage(port: Int): String =
        "反代未启动。端口 $port 已被占用。请确认占用程序后重试。"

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

    private suspend fun probeFreshProxyHealth(settings: ProxySettings): ProxyHealthState {
        val endpoint = settings.localBaseUrl
        val probe = healthProbes[endpoint]?.takeUnless { it.isCompleted }
            ?: viewModelScope.async(start = CoroutineStart.LAZY) { apiClient.probeProxyHealth(settings) }
                .also {
                    healthProbes[endpoint] = it
                    it.start()
                }
        return try {
            probe.await()
        } finally {
            if (probe.isCompleted && healthProbes[endpoint] === probe) healthProbes.remove(endpoint)
        }
    }

    override fun onCleared() {
        interruptDependencyWait()
        if (OverlayState.dependencyOwner === this) OverlayState.dependencyOwner = null
        super.onCleared()
    }

    private suspend fun buildStatusText(): String {
        val ctx = getApplication<Application>()
        val env = EnvironmentChecker.inspect(ctx)
        val settings = _uiState.value.settings
        val health = probeFreshProxyHealth(settings)
        val status = if (health == ProxyHealthState.ONLINE) {
            apiClient.fetchServiceDetails(settings).copy(health = health)
        } else ServiceStatus(health = health)
        return buildString {
            appendLine("服务在线：${status.online}")
            appendLine("端口：${settings.port}")
            if (status.online) {
                appendLine("签名引擎：ready=${status.signerReady} running=${status.signerRunning}")
                appendLine("账号数：${status.accounts.size}")
                val current = _uiState.value
                val modelCount = if (current.settings === settings && current.service.online &&
                    current.service.modelsLoaded
                ) current.service.models.size.toString() else "未确认"
                appendLine("模型数：$modelCount")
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
