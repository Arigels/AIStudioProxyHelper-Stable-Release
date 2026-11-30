package com.aistudio.proxyhelper

import android.os.Bundle
import android.os.SystemClock
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Login
import androidx.compose.material.icons.filled.MenuBook
import androidx.compose.material.icons.filled.RocketLaunch
import androidx.compose.material.icons.filled.VpnKey
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.security.SecureRandom
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import com.aistudio.proxyhelper.data.SettingsRepository
import com.aistudio.proxyhelper.data.TermuxAction
import com.aistudio.proxyhelper.overlay.OverlayState
import com.aistudio.proxyhelper.net.LogCollector
import com.aistudio.proxyhelper.network.EnvironmentChecker
import com.aistudio.proxyhelper.overlay.OverlayService
import com.aistudio.proxyhelper.termux.TermuxBridge
import com.aistudio.proxyhelper.ui.AccountsScreen
import com.aistudio.proxyhelper.ui.AgentScreen
import com.aistudio.proxyhelper.ui.DisclaimerDialog
import com.aistudio.proxyhelper.ui.ImportScreen
import com.aistudio.proxyhelper.ui.MainViewModel
import com.aistudio.proxyhelper.ui.PermissionWizardDialog
import com.aistudio.proxyhelper.ui.SetupScreen
import com.aistudio.proxyhelper.ui.TERMUX_OVERLAY_SETTINGS_ACTION
import com.aistudio.proxyhelper.ui.TERMUX_OVERLAY_SETTINGS_HINT
import com.aistudio.proxyhelper.ui.TermuxActionHandoff
import com.aistudio.proxyhelper.ui.UsageScreen
import com.aistudio.proxyhelper.ui.theme.AIStudioProxyTheme

class MainActivity : ComponentActivity() {

    /** Compose 和悬浮窗请求使用同一个 ViewModel。 */
    private val appViewModel: MainViewModel by lazy {
        ViewModelProvider(this)[MainViewModel::class.java]
    }
    private var requestedTab by mutableStateOf<Int?>(null)

    /** 上一次按下返回键的时刻（单调计时），用于判断两秒内是否连按 */
    private var lastBackPressedAt = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        LogCollector.start(applicationContext)
        enableEdgeToEdge()
        handleLaunchIntent(intent)
        // 返回键双击退出：首次按下只提示，两秒内再按一次才退出；页面内弹窗、抽屉等自行消费返回的组件优先处理，不受影响
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val now = SystemClock.elapsedRealtime()
                if (now - lastBackPressedAt <= BACK_PRESS_EXIT_WINDOW_MS) {
                    finish()
                } else {
                    lastBackPressedAt = now
                    Toast.makeText(this@MainActivity, "再按一次返回键退出应用", Toast.LENGTH_SHORT).show()
                }
            }
        })
        setContent {
            AIStudioProxyTheme {
                AIStudioProxyApp(
                    activity = this@MainActivity,
                    viewModel = appViewModel,
                    requestedTab = requestedTab,
                    onTabHandled = { requestedTab = null }
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        appViewModel.foreground = true
    }

    override fun onPause() {
        appViewModel.foreground = false
        super.onPause()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleLaunchIntent(intent)
    }

    /** 将悬浮窗请求转交给 ViewModel，反代操作进入反代页。 */
    private fun handleLaunchIntent(intent: Intent?) {
        intent ?: return
        val tab = intent.getIntExtra(EXTRA_TAB, -1)
        if (tab in 0..3) {
            requestedTab = tab
            intent.removeExtra(EXTRA_TAB)
        }
        val deploy = intent.getBooleanExtra(EXTRA_DEPLOY_NOW, false) && OverlayState.deployRequested
        val action = when {
            deploy -> TermuxAction.INSTALL_AND_START
            OverlayState.consumeStartRequest(TermuxAction.START_SERVICE, intent.getStringExtra(EXTRA_START_SERVICE)) ->
                TermuxAction.START_SERVICE
            OverlayState.consumeStartRequest(TermuxAction.START_TAVERN, intent.getStringExtra(EXTRA_START_TAVERN)) ->
                TermuxAction.START_TAVERN
            else -> return
        }
        appViewModel.queueOverlayRequest(action)
        if (deploy) OverlayState.deployRequested = false
        intent.removeExtra(EXTRA_DEPLOY_NOW)
        intent.removeExtra(EXTRA_START_SERVICE)
        intent.removeExtra(EXTRA_START_TAVERN)
        if (action != TermuxAction.START_TAVERN) requestedTab = TAB_SETUP
    }

    companion object {
        /** 返回键双击退出的判定窗口：2 秒内再按一次才退出 */
        private const val BACK_PRESS_EXIT_WINDOW_MS = 2000L

        const val TAB_SETUP = 0
        const val TAB_ACCOUNTS = 1
        const val TAB_USAGE = 2
        const val TAB_IMPORT = 3

        const val EXTRA_TAB = "extra_tab"
        const val EXTRA_DEPLOY_NOW = "extra_deploy_now"
        const val EXTRA_START_SERVICE = "extra_start_service"
        const val EXTRA_START_TAVERN = "extra_start_tavern"
    }
}

private data class NavTab(
    val routeId: Int,
    val title: String,
    val icon: ImageVector
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AIStudioProxyApp(
    activity: MainActivity,
    viewModel: MainViewModel = viewModel(),
    requestedTab: Int? = null,
    onTabHandled: () -> Unit = {}
) {
    val uiState by viewModel.uiState.collectAsState()
    val snackbarHostState = remember { SnackbarHostState() }
    val context = LocalContext.current
    val prefs = remember { SettingsRepository(context) }
    var selectedTab by rememberSaveable { mutableIntStateOf(MainActivity.TAB_SETUP) }
    var initialRouteDone by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(requestedTab) {
        if (requestedTab != null) {
            selectedTab = requestedTab
            initialRouteDone = true
            onTabHandled()
        }
    }
    LaunchedEffect(uiState.navigateToAccountsSeq) {
        if (uiState.navigateToAccountsSeq > 0L) {
            selectedTab = MainActivity.TAB_ACCOUNTS
        }
    }
    // 首次启动默认落在「反代」页；悬浮窗带 requestedTab 时优先（requestedTab 的 LaunchedEffect 已经把 initialRouteDone 置 true）。
    LaunchedEffect(uiState.statusLoaded, requestedTab) {
        if (uiState.statusLoaded && !initialRouteDone && requestedTab == null) {
            selectedTab = MainActivity.TAB_SETUP
            initialRouteDone = true
        }
    }
    val saveableStateHolder = rememberSaveableStateHolder()
    val versionName = remember {
        runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        }.getOrNull() ?: ""
    }

    val tabs = remember {
        listOf(
            NavTab(MainActivity.TAB_SETUP, "反代", Icons.Filled.RocketLaunch),
            NavTab(MainActivity.TAB_ACCOUNTS, "账号", Icons.Filled.VpnKey),
            NavTab(MainActivity.TAB_IMPORT, "导入", Icons.Filled.Login),
            NavTab(MainActivity.TAB_USAGE, "解疑", Icons.Filled.MenuBook)
        )
    }

    val permissionPrefs = remember(activity) { activity.getPreferences(Context.MODE_PRIVATE) }
    val permissionHint = "Termux 调用权限未授予，请在系统的反代助手应用权限中授权后返回。"
    var awaitingTermuxPermissionSettings by rememberSaveable { mutableStateOf(false) }
    val termuxPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        viewModel.completeTermuxPermissionRequest(granted)
    }

    val requestTermuxPermission: () -> Unit = request@{
        val permissionState = viewModel.uiState.value
        if (permissionState.applyingTermuxPermission) return@request
        val environment = viewModel.refreshEnvironment()
        when {
            !environment.termuxInstalled ->
                Toast.makeText(context, "请先下载并安装 Termux。", Toast.LENGTH_LONG).show()
            environment.termuxRunCommandGranted -> viewModel.completeTermuxPermissionRequest(granted = true)
            else -> {
                viewModel.setTermuxPermissionRequest(true)
                if (!permissionPrefs.getBoolean("termux_permission_requested", false) ||
                    activity.shouldShowRequestPermissionRationale(TermuxBridge.PERMISSION_RUN_COMMAND)
                ) {
                    runCatching { termuxPermLauncher.launch(TermuxBridge.PERMISSION_RUN_COMMAND) }
                        .onSuccess { permissionPrefs.edit().putBoolean("termux_permission_requested", true).apply() }
                        .onFailure {
                            viewModel.completeTermuxPermissionRequest(granted = false)
                            viewModel.showMessage(permissionHint)
                        }
                } else {
                    awaitingTermuxPermissionSettings = true
                    if (!com.aistudio.proxyhelper.data.BrandGuide.openPermissionEditor(context)) {
                        EnvironmentChecker.openAppDetails(context)
                    }
                }
            }
        }
    }
    val configureTermux: () -> Unit = {
        viewModel.executeTermuxAction(TermuxAction.ENABLE_EXTERNAL_APPS)
    }
    val openOrDownloadTermux: () -> Unit = {
        if (uiState.environment.termuxInstalled) TermuxBridge.openTermux(context)
        else TermuxBridge.downloadTermux(context)
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    if (selectedTab == MainActivity.TAB_SETUP) {
        DisposableEffect(lifecycleOwner, viewModel) {
            // Adding an observer to an already resumed owner also delivers ON_RESUME on tab entry.
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) viewModel.refreshRuntimeStatus()
            }
            lifecycleOwner.lifecycle.addObserver(observer)
            onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
        }
    }
    LaunchedEffect(selectedTab, lifecycleOwner, viewModel) {
        if (selectedTab == MainActivity.TAB_ACCOUNTS &&
            lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        ) {
            viewModel.refreshServiceStatus(silent = true)
        }
    }
    var showDisclaimer by remember { mutableStateOf(!prefs.disclaimerAccepted) }
    var showWizard by remember {
        mutableStateOf(prefs.disclaimerAccepted && !prefs.permissionWizardShown)
    }

    var overlayRequestsResumed by remember(lifecycleOwner) { mutableStateOf(false) }

    // 从 Termux / 系统设置返回时先同步悬浮窗，再刷新 UI 状态，确保按钮立刻变成「开启/关闭」
    DisposableEffect(lifecycleOwner, viewModel) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                if (Settings.canDrawOverlays(context)) {
                    prefs.overlayPromptShown = true
                    if (prefs.overlayDesired && !OverlayService.isRunning) {
                        OverlayService.start(context)
                    }
                }
                if (awaitingTermuxPermissionSettings) {
                    awaitingTermuxPermissionSettings = false
                    viewModel.completeTermuxPermissionRequest(viewModel.refreshEnvironment().termuxRunCommandGranted)
                } else {
                    viewModel.checkTermuxExternalCall()
                }
                viewModel.refreshServiceStatus(silent = true)
                overlayRequestsResumed = true
            } else if (event == Lifecycle.Event.ON_PAUSE) {
                overlayRequestsResumed = false
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    LaunchedEffect(
        uiState.pendingOverlayAction,
        uiState.environmentLoaded,
        uiState.applyingTermuxPermission,
        uiState.checkingTermux,
        uiState.termuxExternalCall,
        overlayRequestsResumed,
        showWizard,
        showDisclaimer
    ) {
        if (!overlayRequestsResumed || showWizard || showDisclaimer) return@LaunchedEffect
        when (viewModel.handlePendingOverlayRequest()) {
            TermuxActionHandoff.NEEDS_INSTALL -> TermuxBridge.downloadTermux(context)
            TermuxActionHandoff.NEEDS_PERMISSION -> requestTermuxPermission()
            TermuxActionHandoff.WAITING, TermuxActionHandoff.COMMAND,
            TermuxActionHandoff.VPN_CONFIRMATION, TermuxActionHandoff.FINISHED -> Unit
        }
    }

    LaunchedEffect(uiState.snackbarMessage) {
        val msg = uiState.snackbarMessage ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(msg)
        viewModel.consumeMessage()
    }

    val openTermuxOverlaySettings: () -> Unit = {
        if (!EnvironmentChecker.openOverlayPermissionSettings(context, TermuxBridge.TERMUX_PACKAGE)) {
            viewModel.showMessage("请手动打开系统设置，搜索「显示在其他应用上层」，选择 Termux 并允许。")
        }
    }
    val tavernFeedback = uiState.tavernOperation.takeUnless { uiState.tavernStartPending }
    val tavernOverlayPermissionRequired = uiState.tavernOverlayPermissionRequired
    LaunchedEffect(tavernFeedback) {
        val message = tavernFeedback?.result ?: return@LaunchedEffect
        if (selectedTab == MainActivity.TAB_SETUP) return@LaunchedEffect
        val result = if (tavernOverlayPermissionRequired) {
            snackbarHostState.showSnackbar(
                message = "$message $TERMUX_OVERLAY_SETTINGS_HINT",
                actionLabel = TERMUX_OVERLAY_SETTINGS_ACTION,
                withDismissAction = true,
                duration = SnackbarDuration.Long
            )
        } else {
            snackbarHostState.showSnackbar(message)
        }
        if (result == SnackbarResult.ActionPerformed) openTermuxOverlaySettings()
    }

    if (uiState.showVpnReminder) {
        AlertDialog(
            onDismissRequest = { viewModel.dismissVpnReminder() },
            title = { Text("部署前请先开启 VPN") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("反代的部署和运行都需要访问 Google：")
                    Text("1. 先打开 VPN（梯子）")
                    Text("2. 确认能正常打开 Google 再继续")
                    Text("3. 装好之后也别关，反代服务要一直用它")
                    Text(
                        "没开 VPN 的话，部署会卡在下载依赖那一步。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            },
            confirmButton = {
                Button(onClick = { viewModel.confirmVpnReminder() }) {
                    Text("VPN 已开启，继续部署")
                }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.dismissVpnReminder() }) {
                    Text("还没开，先不部署")
                }
            }
        )
    }

    if (uiState.showPasteDialog) {
        AlertDialog(
            onDismissRequest = { viewModel.dismissPasteDialog() },
            title = { Text("命令已复制，准备去 Termux 粘贴") },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("命令已复制。请在 Termux 粘贴并回车执行。")
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        shape = RoundedCornerShape(8.dp)
                    ) {
                        Text(
                            text = uiState.pasteDialogCommand,
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.padding(8.dp)
                        )
                    }
                }
            },
            confirmButton = {
                Button(onClick = { viewModel.openTermuxForPaste() }) {
                    Text("打开 Termux")
                }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.recopyPasteCommand() }) {
                    Text("重新复制")
                }
            }
        )
    }

    uiState.publicNetworkAlert?.let { risk ->
        val adminProtected = uiState.service.authEnabled
        val apiProtected = uiState.service.apiKeys.isNotEmpty()
        val bothProtected = adminProtected && apiProtected
        AlertDialog(
            onDismissRequest = { viewModel.acknowledgePublicNetworkRisk() },
            title = {
                Text(
                    text = if (bothProtected) {
                        "⚠️ 公共/企业网域提示（已设密钥保护）"
                    } else {
                        "⚠️ 检测到公共/企业网域，建议关闭或设密钥"
                    },
                    fontWeight = FontWeight.Bold
                )
            },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "${risk.reason}（端口 ${uiState.settings.port}）。",
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    Surface(
                        color = if (bothProtected) Color(0xFFDCFCE7) else MaterialTheme.colorScheme.errorContainer,
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(3.dp)
                        ) {
                            Text(
                                text = "当前防护状态：",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold,
                                color = if (bothProtected) Color(0xFF14532D) else MaterialTheme.colorScheme.onErrorContainer
                            )
                            Text(
                                text = "• API 访问密钥：${if (apiProtected) "已保护（${uiState.service.apiKeys.size} 个）" else "未设置（同网段可免密盗刷额度）"}",
                                style = MaterialTheme.typography.bodySmall,
                                color = if (bothProtected) Color(0xFF14532D) else MaterialTheme.colorScheme.onErrorContainer
                            )
                            Text(
                                text = "• 管理后台密码：${if (adminProtected) "已启用" else "未启用（同网段可打开 http://${risk.address}:${uiState.settings.port} 操作账号）"}",
                                style = MaterialTheme.typography.bodySmall,
                                color = if (bothProtected) Color(0xFF14532D) else MaterialTheme.colorScheme.onErrorContainer
                            )
                        }
                    }
                    if (!bothProtected) {
                        Text(
                            text = "1. 同网段他人可盗刷额度/改账号：反代默认监听 0.0.0.0:${uiState.settings.port}，未同时设置「API 密钥 + 管理密码」时，公司/公共 Wi-Fi 下其他人扫到你的 IP 即可直接调用或打开后台。",
                            style = MaterialTheme.typography.bodySmall
                        )
                    } else {
                        Text(
                            text = "1. 已开启密钥隔离：同网段陌生设备无法盗刷你的 Gemini 额度，也无法进入管理后台。",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    Text(
                        text = "2. 公司网络审计与 HTTP 明文风险：局域网访问为明文 HTTP，且公司网关仍能看到设备开放监听端口与高频外连 Google 流量，存在 IT 安全审计风险。",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text(
                        text = "建议：如非必须，在公司/公共 Wi-Fi 下建议关闭反代改用手机 4G/5G 流量；若需在公共网络继续使用，请点下方按钮一键设置访问密钥，是否关闭由你个人决定。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    FilledTonalButton(
                        onClick = { viewModel.openSecurityKeyDialog(fromNetworkAlert = true) },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Icon(Icons.Filled.Key, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(if (bothProtected) "查看 / 修改安全密钥" else "一键设置密钥保护（推荐）")
                    }
                }
            },
            confirmButton = {
                Button(onClick = {
                    when (viewModel.stopServiceForNetworkRisk()) {
                        TermuxActionHandoff.NEEDS_PERMISSION -> requestTermuxPermission()
                        TermuxActionHandoff.NEEDS_INSTALL -> openOrDownloadTermux()
                        else -> Unit
                    }
                }) {
                    Text("立即关闭反代")
                }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.acknowledgePublicNetworkRisk() }) {
                    Text("我知道风险，继续用")
                }
            }
        )
    }

    if (uiState.showSecurityKeyDialog) {
        SecurityKeyDialog(
            initialAdminPwd = uiState.settings.webPassword,
            initialApiKey = uiState.service.apiKeys.firstOrNull()?.key
                ?: uiState.settings.apiTestKey.takeUnless { it == "aistudio-api" }.orEmpty(),
            serviceOnline = uiState.service.online,
            saving = uiState.savingSecurityKeys,
            onDismiss = { viewModel.dismissSecurityKeyDialog() },
            onSave = { pwd, apiKey, restart ->
                viewModel.applySecurityKeys(pwd, apiKey, restart)
            }
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = "AI Studio 反代助手",
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = "v$versionName",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface
                )
            )
        },
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        bottomBar = {
            NavigationBar {
                tabs.forEach { tab ->
                    NavigationBarItem(
                        selected = selectedTab == tab.routeId,
                        onClick = { selectedTab = tab.routeId },
                        icon = { Icon(tab.icon, contentDescription = tab.title) },
                        label = { Text(tab.title) }
                    )
                }
            }
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            saveableStateHolder.SaveableStateProvider(key = selectedTab) {
                when (selectedTab) {
                    MainActivity.TAB_SETUP -> SetupScreen(
                        uiState = uiState,
                        onConfirmClient = viewModel::confirmClientConnection,
                        onRuntimeAction = viewModel::performRuntimeAction,
                        onRequestTermuxPermission = requestTermuxPermission,
                        onConfigureTermux = configureTermux,
                        onOpenTermux = openOrDownloadTermux,
                        onOpenTermuxOverlaySettings = openTermuxOverlaySettings,
                        onEndDeploy = viewModel::confirmDeployEnded,
                        onDependencyCommand = viewModel::runDependencyCommand,
                        onContinueDependencySetup = viewModel::continueDependencySetup,
                        onRefreshStatus = { viewModel.refreshServiceStatus(silent = false) },
                        onSaveSettings = viewModel::saveSettings,
                        onExecuteAction = { action ->
                            when (viewModel.executeTermuxAction(action)) {
                                TermuxActionHandoff.NEEDS_PERMISSION -> requestTermuxPermission()
                                TermuxActionHandoff.NEEDS_INSTALL -> openOrDownloadTermux()
                                else -> Unit
                            }
                        },
                        onCopyActionCommand = viewModel::copyActionCommand,
                        onCopyText = viewModel::copyText,
                        onOpenConsole = {
                            TermuxBridge.openUrl(context, uiState.settings.localBaseUrl)
                        },
                        onGoToAccounts = { selectedTab = MainActivity.TAB_ACCOUNTS },
                        onGoToImport = { selectedTab = MainActivity.TAB_IMPORT },
                        onGoToClients = { selectedTab = MainActivity.TAB_USAGE },
                        onOpenGuide = { selectedTab = MainActivity.TAB_USAGE },
                        onAiAssist = {
                            selectedTab = MainActivity.TAB_USAGE
                            viewModel.showMessage("已切到「解疑」页，向下滑到底部即可使用 AI 助手")
                        },
                        onSaveTavernCommand = viewModel::saveTavernCommand,
                        onClearTavernCommand = viewModel::clearTavernCommand,
                        onToggleOverlay = viewModel::toggleOverlay,
                        onOpenSecurityKeys = { viewModel.openSecurityKeyDialog(fromNetworkAlert = false) },
                        onDeleteApiKey = viewModel::deleteApiKey
                    )

                    MainActivity.TAB_ACCOUNTS -> AccountsScreen(
                        uiState = uiState,
                        onSetUsageRecording = viewModel::setUsageRecording,
                        onRefreshQuota = { viewModel.refreshQuotaDetection(showToast = true) },
                        onSetQuotaAccountsExpanded = viewModel::setQuotaAccountsExpanded,
                        onOpenConsole = {
                            TermuxBridge.openUrl(context, uiState.settings.localBaseUrl)
                        },
                        onActivateAccount = viewModel::activateAccount,
                        onToggleAccount = viewModel::toggleAccountEnabled,
                        onToggleAllAccounts = viewModel::setAllAccountsEnabled,
                        onDetectAccount = viewModel::detectAccountEmailAndTier,
                        onForceNextAccount = viewModel::forceNextAccount,
                        onDeleteAccount = viewModel::deleteAccount,
                        onGoToImport = { selectedTab = MainActivity.TAB_IMPORT }
                    )

                    MainActivity.TAB_IMPORT -> ImportScreen(
                        uiState = uiState,
                        onBuiltInLoginResult = viewModel::onBuiltInLoginResult,
                        onGoToAccounts = { selectedTab = MainActivity.TAB_ACCOUNTS },
                        onShowMessage = viewModel::showMessage
                    )

                    MainActivity.TAB_USAGE -> UsageScreen(
                        uiState = uiState,
                        agentContent = {
                            AgentScreen(
                                uiState = uiState,
                                onSwitchSource = viewModel::switchAgentSource,
                                onSaveConfig = viewModel::saveAgentConfig,
                                onFetchModels = viewModel::fetchAgentModels,
                                onRun = viewModel::runAgent,
                                onAskTavern = viewModel::askTavern,
                                initialProblem = when {
                                    uiState.deployError != null -> "反代部署报错：${uiState.deployError}"
                                    uiState.service.lastError != null -> uiState.service.lastError
                                    else -> null
                                },
                                embedded = true
                            )
                        }
                    )
                }
            }
        }
    }

    // 首次打开顺序：① 风险与开源免费免责声明 -> ② 权限引导
    if (showDisclaimer) {
        DisclaimerDialog(
            onAccept = {
                prefs.disclaimerAccepted = true
                showDisclaimer = false
                if (!prefs.permissionWizardShown) {
                    showWizard = true
                }
            }
        )
    } else if (showWizard) {
        PermissionWizardDialog(
            onDismiss = {
                showWizard = false
                prefs.permissionWizardShown = true
            },
            onOpenOverlay = {
                val ok = EnvironmentChecker.openOverlayPermissionSettings(context)
                if (!ok) {
                    viewModel.showMessage("打不开悬浮窗授权页，请在系统设置里手动找「显示在其他应用上层」")
                }
            },
            uiState = uiState,
            onConfigureTermux = configureTermux,
            onRequestPermission = requestTermuxPermission,
            onOpenTermux = openOrDownloadTermux
        )
    }
}

@Composable
private fun SecurityKeyDialog(
    initialAdminPwd: String,
    initialApiKey: String,
    serviceOnline: Boolean,
    saving: Boolean,
    onDismiss: () -> Unit,
    onSave: (adminPwd: String, apiKey: String, restartService: Boolean) -> Unit
) {
    var apiKeyInput by rememberSaveable { mutableStateOf(initialApiKey) }
    var adminPwdInput by rememberSaveable { mutableStateOf(initialAdminPwd) }
    var restartToApply by rememberSaveable { mutableStateOf(true) }

    AlertDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        title = {
            Text(
                text = "设置反代安全密钥",
                fontWeight = FontWeight.Bold
            )
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "同时设置「API 访问密钥 + 管理后台密码」，可有效防止同网段陌生人盗刷你的 Gemini 额度或打开后台修改账号。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                OutlinedTextField(
                    value = apiKeyInput,
                    onValueChange = { apiKeyInput = it },
                    label = { Text("1. API 访问密钥（酒馆/客户端填此 Key）") },
                    placeholder = { Text("如 sk-aistudio-xxxxxx") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = {
                            val generated = generateRandomApiKey()
                            apiKeyInput = generated
                            if (adminPwdInput.isBlank()) {
                                adminPwdInput = generated
                            }
                        },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Text("随机生成强密钥", maxLines = 1)
                    }
                    OutlinedButton(
                        onClick = {
                            if (apiKeyInput.isNotBlank()) {
                                adminPwdInput = apiKeyInput.trim()
                            }
                        },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Text("同步到后台密码", maxLines = 1)
                    }
                }

                OutlinedTextField(
                    value = adminPwdInput,
                    onValueChange = { adminPwdInput = it },
                    label = { Text("2. 管理后台密码（保护账号面板）") },
                    placeholder = { Text("留空则不限制打开网页后台") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                if (serviceOnline && adminPwdInput.trim() != initialAdminPwd) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Checkbox(
                            checked = restartToApply,
                            onCheckedChange = { restartToApply = it }
                        )
                        Text(
                            text = "保存后自动重启反代，让管理后台密码立即生效",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }

                Text(
                    text = "提示：设置后，酒馆（代理密码）需要填这里的密钥；在报错页让 AI 排查时会自动使用新密钥。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onSave(adminPwdInput, apiKeyInput, restartToApply) },
                enabled = !saving && (apiKeyInput.isNotBlank() || adminPwdInput.isNotBlank())
            ) {
                if (saving) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onPrimary
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                }
                Text("保存并启用保护")
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                enabled = !saving
            ) {
                Text("取消")
            }
        }
    )
}

private fun generateRandomApiKey(): String {
    val bytes = ByteArray(10)
    SecureRandom().nextBytes(bytes)
    val hex = bytes.joinToString("") { "%02x".format(it) }
    return "sk-aistudio-$hex"
}
