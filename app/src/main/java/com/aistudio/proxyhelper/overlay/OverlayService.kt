package com.aistudio.proxyhelper.overlay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextPaint
import android.text.method.LinkMovementMethod
import android.text.style.ClickableSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.aistudio.proxyhelper.MainActivity
import com.aistudio.proxyhelper.agent.AgentConfig
import com.aistudio.proxyhelper.agent.AgentEngine
import com.aistudio.proxyhelper.agent.AgentMode
import com.aistudio.proxyhelper.data.ErrorCodeRules
import com.aistudio.proxyhelper.data.ProxyHealthState
import com.aistudio.proxyhelper.data.ErrorFinding
import com.aistudio.proxyhelper.data.ErrorKind
import com.aistudio.proxyhelper.data.SettingsRepository
import com.aistudio.proxyhelper.data.TermuxAction
import com.aistudio.proxyhelper.net.LogCollector
import com.aistudio.proxyhelper.termux.TermuxBridge
import com.aistudio.proxyhelper.ui.DependencySetup
import com.aistudio.proxyhelper.ui.DependencySetupPhase
import com.aistudio.proxyhelper.ui.MainViewModel
import com.aistudio.proxyhelper.ui.TermuxExternalCallState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** 悬浮窗展示的快照，由 App 主界面轮询时写入。 */
data class OverlaySnapshot(
    val health: ProxyHealthState = ProxyHealthState.CHECKING,
    val changingProxy: Boolean = false,
    val tavernStartPending: Boolean = false,
    val accountsLoaded: Boolean = false,
    val accountsReady: Boolean = false,
    val port: Int = 8080,
    val stage: String = "准备中",
    val error: String? = null,
    val guidance: String = "打开 App 开始搭建",
    val aiHint: String? = null,
    val deploying: Boolean = false,
    val hasDeployed: Boolean = false,
    val termuxInstalled: Boolean = false,
    /** 运行时完整本机地址（scheme + host + port）；为空时 UI 显示「地址获取中」，不拼默认值 */
    val localBaseUrl: String = ""
) {
    val online: Boolean get() = health == ProxyHealthState.ONLINE
}

object OverlayState {
    private var startRequestToken: Pair<TermuxAction, String>? = null

    internal fun prepareStartRequest(action: TermuxAction): String =
        java.util.UUID.randomUUID().toString().also { startRequestToken = action to it }

    internal fun consumeStartRequest(action: TermuxAction, token: String?): Boolean {
        if (startRequestToken != (action to token)) return false
        startRequestToken = null
        return true
    }

    var deployRequested = false
    internal var dependencySetup: DependencySetup? = null
    internal var dependencyOwner: MainViewModel? = null

    @Volatile
    var deployStartedAt: Long = 0L

    @Volatile
    var snapshot: OverlaySnapshot = OverlaySnapshot()

    /** 最近一次收到 App 状态快照的时刻（0 = 本进程还从未收到过） */
    @Volatile
    var lastStatusAt: Long = 0L

    /** App 主界面心跳是 6 秒一次；超过 20 秒没收到就不能再断言「反代断线」 */
    private const val STATUS_TIMEOUT_MS = 20_000L

    fun update(snapshot: OverlaySnapshot) {
        this.snapshot = snapshot
        lastStatusAt = System.currentTimeMillis()
    }

    /** 状态是否已失联（App 进程被杀 / 主界面长时间没轮询到） */
    fun statusStale(now: Long = System.currentTimeMillis()): Boolean =
        lastStatusAt == 0L || now - lastStatusAt > STATUS_TIMEOUT_MS

    private val logScanLock = Any()
    private var lastScannedTail: List<String> = emptyList()
    private val lastRefreshedAtByKind = mutableMapOf<ErrorKind, Long>()

    @Volatile
    var lastErrorFinding: ErrorFinding? = null
        private set

    @Volatile
    var lastErrorAt: Long = 0L
        private set

    private val _lastErrorState = MutableStateFlow<Pair<ErrorFinding?, Long?>>(null to null)
    val lastErrorState: StateFlow<Pair<ErrorFinding?, Long?>> = _lastErrorState.asStateFlow()
    /** B09：按 acc_ ID 保留每个账号最近一次服务端错误，供账号页标注异常状态。 */
    private val _accountErrorMarks = MutableStateFlow<Map<String, Pair<ErrorFinding, Long>>>(emptyMap())
    val accountErrorMarks: StateFlow<Map<String, Pair<ErrorFinding, Long>>> = _accountErrorMarks.asStateFlow()
    private val _accountMarkBaselines = java.util.concurrent.ConcurrentHashMap<String, Int>()

    /**
     * B09：该账号仍需显示的异常标记。判据是「累计成功次数是否增长」，不是时间：
     * 标记写入时记下当时的成功次数作基线，之后成功次数增长即视为账号已恢复、标记消失。
     * 30 分钟一直没成功才兜底隐藏，防止标记永久挂在卡片上。
     */
    fun accountMarkFor(accId: String, totalSuccess: Int): ErrorFinding? {
        val map = _accountErrorMarks.value
        val mark = map[accId] ?: return null
        val baseline = _accountMarkBaselines.getOrPut(accId) { totalSuccess }
        if (totalSuccess > baseline) {
            _accountErrorMarks.value = map - accId
            _accountMarkBaselines.remove(accId)
            return null
        }
        if (System.currentTimeMillis() - mark.second >= 30 * 60 * 1000L) return null
        return mark.first
    }

    /**
     * 增量扫描 LogCollector 最近 60 行：只处理新增行，同 kind 60 秒内只刷新一次，新 kind 覆盖旧的。
     */
    fun scanIncrementalLogs(now: Long = System.currentTimeMillis()) {
        val rawLog = LogCollector.getLog(60)
        synchronized(logScanLock) {
            if (rawLog.isBlank()) {
                lastScannedTail = emptyList()
                return
            }
            val currentLines = rawLog.lines().filter { it.isNotBlank() }
            if (currentLines.isEmpty()) {
                lastScannedTail = emptyList()
                return
            }
            val maxOverlap = minOf(lastScannedTail.size, currentLines.size)
            var overlap = 0
            for (k in maxOverlap downTo 1) {
                if (lastScannedTail.subList(lastScannedTail.size - k, lastScannedTail.size) ==
                    currentLines.subList(0, k)
                ) {
                    overlap = k
                    break
                }
            }
            val newLines = if (overlap > 0) currentLines.drop(overlap) else currentLines
            lastScannedTail = currentLines
            for (line in newLines) {
                val finding = ErrorCodeRules.scanLogLine(line) ?: continue
                val current = lastErrorFinding
                val sameError = current != null &&
                    current.kind == finding.kind &&
                    current.title == finding.title
                if (!sameError || now - lastErrorAt >= 5 * 60 * 1000L) {
                    lastRefreshedAtByKind[finding.kind] = now
                    lastErrorFinding = finding
                    lastErrorAt = now
                    _lastErrorState.value = finding to now
                }
                val accId = finding.account
                if (accId != null) {
                    _accountErrorMarks.value = _accountErrorMarks.value + (accId to (finding to now))
                    _accountMarkBaselines.remove(accId)
                }
            }
        }
    }
}

/**
 * 悬浮窗：在 Termux / 酒馆上方显示当前状态与下一步提示。
 * 支持拖拽、日志和服务状态排障。
 */
class OverlayService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private val diagnosisScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var diagnoseJob: Job? = null
    private var windowManager: WindowManager? = null
    private var panelParams: WindowManager.LayoutParams? = null
    private var detailsScroll: ScrollView? = null
    private var closeButton: TextView? = null
    private var minimizeButton: TextView? = null
    private var fullContent: LinearLayout? = null
    private var titleRow: LinearLayout? = null
    private var miniBar: LinearLayout? = null
    private var miniDot: View? = null
    private var miniText: TextView? = null
    private var miniAddress: TextView? = null
    private var proxyAddressRow: LinearLayout? = null
    private var proxyAddressText: TextView? = null
    private var reportMode = false
    private var savedX = 0
    private var savedY = 0

    private var root: LinearLayout? = null
    private var dot: View? = null
    private var titleText: TextView? = null
    private var stageText: TextView? = null
    private var lastErrorMainText: TextView? = null
    private var lastErrorNextText: TextView? = null
    private var lastErrorSolveButton: TextView? = null
    private var guideText: TextView? = null
    private var tutorialText: TextView? = null
    private var tutorialButton: TextView? = null
    private var tutorialAltButton: TextView? = null
    private var startTavernButton: TextView? = null
    private var startProxyButton: TextView? = null
    private var detailsBox: LinearLayout? = null
    private var aiText: TextView? = null
    private var elapsedText: TextView? = null

    private var running = true

    /** 详情区（AI 结论 / 已用时）是否展开，和窗口「收起成长条」是两件事 */
    private var detailsExpanded = false

    /** 悬浮窗是否收成横向长条；持久化，重新拉起悬浮窗仍保持 */
    private var minimized = false

    /** 上次应用的收起态；避免每次 render 都 updateViewLayout */
    private var chromeApplied: Boolean? = null

    /** 当前地址连续确认离线的起点。 */
    private var offlineSince: Long = 0L
    private var lastStatusEndpoint: String? = null

    /** 本次服务运行期间是否已经收到过「在线」状态；用于排除服务刚拉起时那次假掉线 */
    private var sawOnlineThisRun = false

    /** 服务重建时刻：头 3 秒不判抢占，等第一次心跳结果 */
    private val rebuiltAt: Long = System.currentTimeMillis()

    private val offlineThresholdMs = 15_000L
    private val rebuildGraceMs = 3_000L

    private val guidePrefs by lazy {
        getSharedPreferences("aistudio_tutorial", MODE_PRIVATE)
    }

    /** 账号导入已确认完成：置 true 后悬浮窗引导永久结束 */
    private var cookieDone: Boolean
        get() = guidePrefs.getBoolean("cookie_done", false)
        set(value) = guidePrefs.edit().putBoolean("cookie_done", value).apply()

    /** 反代曾经连上过；一旦 true 永不回退，用于区分「从没启动」和「连上又断」 */
    private var proxyEverOnline: Boolean
        get() = guidePrefs.getBoolean("proxy_ever_online", false)
        set(value) = guidePrefs.edit().putBoolean("proxy_ever_online", value).apply()

    private val ticker = object : Runnable {
        override fun run() {
            if (!running) return
            render()
            handler.postDelayed(this, 1500L)
        }
    }

    private val logScanRunnable = object : Runnable {
        override fun run() {
            if (!running) return
            if (OverlayState.snapshot.online) {
                val prevFinding = OverlayState.lastErrorFinding
                val prevAt = OverlayState.lastErrorAt
                OverlayState.scanIncrementalLogs()
                if (OverlayState.lastErrorFinding != prevFinding || OverlayState.lastErrorAt != prevAt) {
                    render()
                }
            }
            handler.postDelayed(this, LOG_SCAN_INTERVAL_MS)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startForegroundSafely()
        if (!Settings.canDrawOverlays(this)) {
            isRunning = false
            stopSelf()
            return
        }
        isRunning = true
        windowManager = getSystemService(WINDOW_SERVICE) as? WindowManager
        buildViews()
        minimized = guidePrefs.getBoolean("overlay_minimized", false)
        applyOverlaySize()
        handler.post(ticker)
        handler.post(logScanRunnable)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        running = false
        isRunning = false
        handler.removeCallbacksAndMessages(null)
        diagnosisScope.cancel()
        dismissCopyTip()
        root?.let { view -> runCatching { windowManager?.removeView(view) } }
        root = null
        super.onDestroy()
    }

    private fun buildViews() {
        if (root != null) return
        if (!Settings.canDrawOverlays(this)) return

        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(Color.parseColor("#EB111827"))
                setStroke(dp(1), Color.parseColor("#40FFFFFF"))
            }
        }

        // 标题行：状态点 + 标题 + — 收起 + ✕ 关闭悬浮窗（任何状态都显示）
        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val dotView = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#94A3B8"))
            }
            layoutParams = LinearLayout.LayoutParams(dp(9), dp(9))
        }
        val title = TextView(this).apply {
            text = "反代助手"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(8), 0, 0, 0)
        }
        val minimizeBtn = TextView(this).apply {
            text = "—"
            setTextColor(Color.parseColor("#E5E7EB"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            minWidth = dp(40)
            minHeight = dp(40)
            setOnClickListener { toggleMinimized() }
        }
        val closeBtn = TextView(this).apply {
            text = "✕"
            setTextColor(Color.parseColor("#FCA5A5"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            minWidth = dp(40)
            minHeight = dp(40)
            setOnClickListener { closeOverlay() }
        }
        this.minimizeButton = minimizeBtn
        this.closeButton = closeBtn
        titleRow.addView(dotView)
        titleRow.addView(title, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        titleRow.addView(minimizeBtn)
        titleRow.addView(closeBtn)
        this.titleRow = titleRow

        // 常驻本机地址行：只有地址文字可点复制，「本机地址：」标签不响应
        val addressRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, 0)
        }
        val addressLabel = TextView(this).apply {
            text = "本机地址："
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        }
        val addressValue = TextView(this).apply {
            setTextColor(Color.parseColor("#93C5FD"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            maxLines = 1
            setOnClickListener { copyLocalAddress(this) }
        }
        addressRow.addView(addressLabel)
        addressRow.addView(
            addressValue,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )

        val stage = TextView(this).apply {
            setTextColor(Color.parseColor("#CBD5E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, dp(6), 0, 0)
        }

        val lastErrorMain = TextView(this).apply {
            setTextColor(Color.parseColor("#FCA5A5"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, dp(4), 0, 0)
            visibility = View.GONE
        }
        val lastErrorNext = TextView(this).apply {
            setTextColor(Color.parseColor("#CBD5E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(0, dp(2), 0, 0)
            visibility = View.GONE
        }
        val lastErrorSolveBtn = TextView(this).apply {
            text = "如何解决"
            setTextColor(Color.parseColor("#93C5FD"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            gravity = Gravity.START
            setPadding(0, dp(2), dp(8), dp(2))
            background = null
            visibility = View.GONE
            setOnClickListener { openApp(tab = MainActivity.TAB_USAGE) }
        }

        val guide = TextView(this).apply {
            setTextColor(Color.parseColor("#93C5FD"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, dp(4), 0, 0)
            setOnClickListener { openApp() }
        }
        // 悬浮窗简化引导卡：部署中 / 上线待导入 / 断线恢复时显示
        val tutorial = TextView(this).apply {
            setTextColor(Color.parseColor("#DBEAFE"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setLineSpacing(dp(2).toFloat(), 1.1f)
            setPadding(dp(8), dp(5), dp(8), dp(5))
            visibility = View.GONE
        }
        val tutorialBtn = TextView(this).apply {
            setTextColor(Color.parseColor("#86EFAC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(8), dp(6), dp(8), dp(2))
            visibility = View.GONE
        }
        val tutorialAltBtn = TextView(this).apply {
            setTextColor(Color.parseColor("#93C5FD"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(dp(8), dp(2), dp(8), dp(2))
            visibility = View.GONE
        }
        val existingStartButtons = listOf(TermuxAction.START_TAVERN, TermuxAction.START_SERVICE).associateWith { action ->
            TextView(this).apply {
                text = action.title
                setTextColor(Color.parseColor("#86EFAC"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTypeface(typeface, Typeface.BOLD)
                setPadding(dp(8), dp(6), dp(8), dp(4))
                visibility = View.GONE
                setOnClickListener { startServiceFromOverlay(action) }
            }
        }
        val details = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val ai = TextView(this).apply {
            setTextColor(Color.parseColor("#FDE68A"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setLineSpacing(dp(2).toFloat(), 1.15f)
            setPadding(0, dp(6), 0, dp(4))
        }
        val elapsed = TextView(this).apply {
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(0, dp(4), 0, 0)
        }

        // 操作行：报错 + 打开 App，始终可见
        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        val diagnoseText = TextView(this).apply {
            text = "🩺 报错"
            setTextColor(Color.parseColor("#FDE68A"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(12), dp(5), dp(12), dp(5))
            background = GradientDrawable().apply {
                cornerRadius = dp(8).toFloat()
                setColor(Color.parseColor("#33FFFFFF"))
            }
            setOnClickListener { runDiagnose() }
        }
        val openAppText = TextView(this).apply {
            text = "打开 App"
            setTextColor(Color.parseColor("#93C5FD"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(dp(14), dp(5), dp(6), dp(5))
            setOnClickListener { openApp() }
        }
        actionRow.addView(diagnoseText)
        actionRow.addView(openAppText)

        details.addView(ai)
        details.addView(elapsed)

        // 报错结果放在可滚动区域里，文字多了显示上下滑块
        val scroll = ScrollView(this).apply {
            visibility = View.GONE
            isVerticalScrollBarEnabled = true
            isScrollbarFadingEnabled = false
            isFillViewport = false
            setPadding(0, dp(6), dp(4), 0)
            addView(
                details,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            )
        }
        detailsScroll = scroll

        // 展开态完整内容；收起时整块隐藏，只留下面那条横条
        val full = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        full.addView(addressRow)
        full.addView(stage)
        full.addView(lastErrorMain)
        full.addView(lastErrorNext)
        full.addView(
            lastErrorSolveBtn,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )
        full.addView(guide)
        full.addView(tutorial)
        full.addView(tutorialBtn)
        full.addView(tutorialAltBtn)
        existingStartButtons.values.forEach { full.addView(it) }
        full.addView(actionRow)
        full.addView(
            scroll,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        // 收起态横条：● 反代 :端口  地址 … - ×
        val mini = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
        }
        val miniDot = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#94A3B8"))
            }
            layoutParams = LinearLayout.LayoutParams(dp(8), dp(8))
        }
        val miniTitle = TextView(this).apply {
            text = "反代"
            setTextColor(Color.parseColor("#E5E7EB"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(6), 0, dp(8), 0)
            maxLines = 1
        }
        val miniAddressView = TextView(this).apply {
            setTextColor(Color.parseColor("#93C5FD"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
            setPadding(0, 0, dp(10), 0)
            setOnClickListener { copyLocalAddress(this) }
        }
        val miniExpand = TextView(this).apply {
            text = "−"
            setTextColor(Color.parseColor("#E5E7EB"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            setOnClickListener { toggleMinimized() }
        }
        val miniClose = TextView(this).apply {
            text = "×"
            setTextColor(Color.parseColor("#FCA5A5"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            setOnClickListener { closeOverlay() }
        }
        mini.addView(miniDot)
        mini.addView(miniTitle)
        mini.addView(
            miniAddressView,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        mini.addView(miniExpand, LinearLayout.LayoutParams(dp(36), dp(36)))
        mini.addView(miniClose, LinearLayout.LayoutParams(dp(36), dp(36)))

        panel.addView(titleRow)
        panel.addView(full)
        panel.addView(mini)

        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            dp(280),
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(12)
            y = dp(72)
        }
        panelParams = params
        savedX = params.x
        savedY = params.y

        // 支持拖拽：按下记录起点，移动更新窗口位置；非报错放大模式下轻点可展开/收起
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var dragging = false
        panel.setOnTouchListener { _, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = ev.rawX
                    downRawY = ev.rawY
                    startX = params.x
                    startY = params.y
                    dragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (ev.rawX - downRawX).toInt()
                    val dy = (ev.rawY - downRawY).toInt()
                    if (kotlin.math.abs(dx) > 12 || kotlin.math.abs(dy) > 12) {
                        dragging = true
                    }
                    if (dragging) {
                        params.x = startX + dx
                        params.y = startY + dy
                        if (!reportMode) {
                            savedX = params.x
                            savedY = params.y
                        }
                        runCatching { windowManager?.updateViewLayout(panel, params) }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    // 收起态只响应拖动与子 View（地址 / - / ×）点击，空白处不做任何事
                    if (!dragging && !reportMode && !minimized) {
                        detailsExpanded = !detailsExpanded
                        details.visibility = if (detailsExpanded) View.VISIBLE else View.GONE
                        scroll.visibility = if (detailsExpanded) View.VISIBLE else View.GONE
                        render()
                    }
                    true
                }
                else -> false
            }
        }

        runCatching {
            windowManager?.addView(panel, params)
            root = panel
            dot = dotView
            titleText = title
            stageText = stage
            lastErrorMainText = lastErrorMain
            lastErrorNextText = lastErrorNext
            lastErrorSolveButton = lastErrorSolveBtn
            guideText = guide
            tutorialText = tutorial
            tutorialButton = tutorialBtn
            tutorialAltButton = tutorialAltBtn
            startTavernButton = existingStartButtons[TermuxAction.START_TAVERN]
            startProxyButton = existingStartButtons[TermuxAction.START_SERVICE]
            detailsBox = details
            aiText = ai
            elapsedText = elapsed
            fullContent = full
            miniBar = mini
            this.miniDot = miniDot
            miniText = miniTitle
            miniAddress = miniAddressView
            proxyAddressRow = addressRow
            proxyAddressText = addressValue
        }
    }

    private fun render() {
        val snapshot = OverlayState.snapshot
        val elapsedSec = if (OverlayState.deployStartedAt > 0L) {
            ((System.currentTimeMillis() - OverlayState.deployStartedAt) / 1000L).coerceAtLeast(0L)
        } else {
            0L
        }

        val now = System.currentTimeMillis()
        val statusStale = OverlayState.statusStale(now)
        if (lastStatusEndpoint != snapshot.localBaseUrl) {
            lastStatusEndpoint = snapshot.localBaseUrl
            offlineSince = 0L
            sawOnlineThisRun = false
        }
        val confirmedOffline = snapshot.health == ProxyHealthState.CONFIRMED_OFFLINE &&
            !statusStale && !snapshot.changingProxy
        // 仅在连续持有确认离线证据时累计时长。
        val wasOnlineBefore = sawOnlineThisRun
        if (snapshot.online) {
            if (snapshot.hasDeployed && !proxyEverOnline) proxyEverOnline = true
            if (offlineSince > 0L && !statusStale && wasOnlineBefore) {
                recordDropRecovery(now, now - offlineSince)
            }
            sawOnlineThisRun = true
            offlineSince = 0L
        } else if (!confirmedOffline) {
            offlineSince = 0L
        } else if (offlineSince == 0L) {
            offlineSince = now
        }
        val takeover = proxyEverOnline && confirmedOffline &&
            offlineSince > 0L && now - offlineSince >= offlineThresholdMs &&
            now - rebuiltAt >= rebuildGraceMs

        // 按服务和账号的实际状态恢复进度，确认导入成功后直接关闭悬浮窗教程
        val deploymentPrefs = SettingsRepository(applicationContext)
        if (snapshot.accountsReady || deploymentPrefs.hasImportedAccount) {
            if (!cookieDone) cookieDone = true
            if (deploymentPrefs.deploymentNotice) deploymentPrefs.dismissDeploymentNotice()
        }

        val showDeploymentNotice = deploymentPrefs.deploymentNotice && snapshot.online && !statusStale &&
            !cookieDone && !snapshot.accountsReady && !reportMode
        val cookieMode = !cookieDone && !statusStale && !snapshot.changingProxy &&
            (confirmedOffline || snapshot.online && snapshot.accountsLoaded)
        val tutorialDone = cookieDone
        val showTakeover = takeover && !reportMode && tutorialDone
        val showDependencySetup = !snapshot.online && OverlayState.dependencySetup != null && !reportMode
        val guideMode = (showDeploymentNotice || cookieMode || showTakeover || showDependencySetup) && !reportMode
        val needCookie = snapshot.online && snapshot.accountsLoaded && !snapshot.accountsReady

        val color = when {
            snapshot.error != null -> "#EF4444"
            showTakeover -> "#EF4444"
            needCookie -> "#22C55E"
            snapshot.online -> "#22C55E"
            OverlayState.deployStartedAt > 0L -> "#F59E0B"
            else -> "#94A3B8"
        }
        (dot?.background as? GradientDrawable)?.setColor(Color.parseColor(color))
        (miniDot?.background as? GradientDrawable)?.setColor(Color.parseColor(color))
        val addressShown = snapshot.localBaseUrl.ifBlank { "地址获取中" }
        miniText?.text = "反代："
        miniAddress?.text = addressShown
        proxyAddressText?.text = addressShown

        titleText?.text = when {
            snapshot.error != null -> "反代助手 · 出错了"
            showTakeover -> "反代助手 · 反代断线"
            needCookie -> "反代助手 · 待导入账号"
            snapshot.online -> "反代助手 · 运行中 :${snapshot.port}"
            OverlayState.deployStartedAt > 0L -> "反代助手 · 搭建中"
            else -> "反代助手"
        }

        val offlineSec = if (offlineSince > 0L) ((now - offlineSince) / 1000L).coerceAtLeast(0L) else 0L
        stageText?.text = when {
            showTakeover -> "已掉线 ${offlineSec} 秒"
            statusStale -> "状态待同步 · 打开 App 刷新"
            snapshot.error != null -> "阶段：失败（${snapshot.error}）"
            needCookie -> "反代服务已上线。请在『导入』页点击『登录 AI Studio』。"
            snapshot.online -> "阶段：服务已启动"
            snapshot.changingProxy -> snapshot.guidance
            !snapshot.deploying -> snapshot.health.label
            else -> "阶段：${snapshot.stage}"
        }
        // 引导/断线卡期间隐藏阶段行，避免和卡片抢位置
        stageText?.visibility = if (guideMode) View.GONE else View.VISIBLE

        if (!reportMode) {
            val errFinding = OverlayState.lastErrorFinding
            val errAt = OverlayState.lastErrorAt
            if (!guideMode && errFinding != null && errAt > 0L) {
                lastErrorMainText?.text = ErrorCodeRules.formatSummaryLine(errFinding, errAt)
                lastErrorMainText?.visibility = View.VISIBLE
                if (errFinding.kind != ErrorKind.UNKNOWN && errFinding.nextStep.isNotBlank()) {
                    lastErrorNextText?.text = errFinding.nextStep
                    lastErrorNextText?.visibility = View.VISIBLE
                    lastErrorSolveButton?.visibility = View.VISIBLE
                } else {
                    lastErrorNextText?.visibility = View.GONE
                    lastErrorSolveButton?.visibility = View.GONE
                }
            } else {
                lastErrorMainText?.visibility = View.GONE
                lastErrorNextText?.visibility = View.GONE
                lastErrorSolveButton?.visibility = View.GONE
            }

            guideText?.text = if (statusStale) "状态待同步 · 打开 App 刷新" else "👉 ${snapshot.guidance}"
            guideText?.setTextColor(Color.parseColor("#93C5FD"))
            guideText?.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            guideText?.setTypeface(null, Typeface.NORMAL)
            guideText?.setPadding(0, dp(4), 0, 0)
            guideText?.background = null

            aiText?.text = snapshot.aiHint?.let { "AI：$it" }
                ?: "AI：还没有结论，点「🩺 报错」让我自动分析"
        }

        elapsedText?.text = if (OverlayState.deployStartedAt > 0L) {
            "已用时 ${elapsedSec / 60} 分 ${elapsedSec % 60} 秒 · 拖动可移动"
        } else {
            "拖动可移动 · 点「🩺 报错」自动分析后台错误"
        }

        if (!reportMode) {
            val guideVisibility = if (guideMode) View.GONE else View.VISIBLE
            aiText?.visibility = guideVisibility
            elapsedText?.visibility = guideVisibility
            guideText?.visibility = guideVisibility
        }

        if (!detailsExpanded && !reportMode) {
            detailsBox?.visibility = View.GONE
            detailsScroll?.visibility = View.GONE
        }

        when {
            showDeploymentNotice -> {
                if (deploymentPrefs.markDeploymentNoticeShown() && minimized) {
                    minimized = false
                    guidePrefs.edit().putBoolean("overlay_minimized", false).apply()
                }
                renderTutorial(false)
                tutorialText?.apply {
                    visibility = View.VISIBLE
                    setTextColor(Color.parseColor("#DBEAFE"))
                    background = tutorialPanelBackground()
                    text = "反代服务已上线。请在『导入』页点击『登录 AI Studio』。"
                    setOnClickListener(null)
                }
                tutorialButton?.apply {
                    visibility = View.VISIBLE
                    isEnabled = true
                    alpha = 1f
                    text = "前往导入页"
                    setOnClickListener {
                        if (openApp(tab = MainActivity.TAB_IMPORT)) {
                            deploymentPrefs.dismissDeploymentNotice()
                        }
                    }
                }
                tutorialAltButton?.visibility = View.GONE
            }
            showDependencySetup -> {
                renderTakeoverCard(false)
                renderTutorial(true)
            }
            showTakeover -> {
                renderTutorial(false)
                if (shouldWarnFrequentDrops(now)) {
                    guidePrefs.edit().putLong("drop_tip_shown_at", now).apply()
                    renderFrequentDropCard(dropCount(now))
                } else {
                    renderTakeoverCard(true)
                }
            }
            cookieMode -> {
                renderTakeoverCard(false)
                renderTutorial(!reportMode)
            }
            else -> {
                renderTutorial(false)
                renderTakeoverCard(false)
            }
        }
        val hasDeployment = snapshot.hasDeployed || deploymentPrefs.hasDeployed ||
            deploymentPrefs.deploySucceeded || proxyEverOnline
        val allowStart = hasDeployment && !reportMode && !snapshot.deploying &&
            deploymentPrefs.deploymentId.isEmpty() && OverlayState.dependencySetup == null
        startTavernButton?.visibility = if (allowStart && !snapshot.tavernStartPending) View.VISIBLE else View.GONE
        startProxyButton?.visibility = if (allowStart && !snapshot.online && !snapshot.changingProxy) View.VISIBLE else View.GONE
        applyOverlaySize()
    }

    /** 收起 / 展开切换：收起时只留横条；报错放大态先退出再收起。 */
    private fun toggleMinimized() {
        if (reportMode) exitReportMode()
        minimized = !minimized
        guidePrefs.edit().putBoolean("overlay_minimized", minimized).apply()
        chromeApplied = null
        applyOverlaySize(force = true)
        render()
    }

    /** ✕：关闭整个悬浮窗，并写 overlayDesired=false，避免回 App 时被 ON_RESUME 自动拉起。 */
    private fun closeOverlay() {
        SettingsRepository(applicationContext).overlayDesired = false
        guidePrefs.edit().putBoolean("overlay_minimized", false).apply()
        Toast.makeText(this, "悬浮窗已关闭，可在 App「反代」页重新开启", Toast.LENGTH_SHORT).show()
        OverlayService.stop(this)
    }

    /** 展开 280dp / 收起 240dp 的宽度、显隐和位置夹取。 */
    private fun applyOverlaySize(force: Boolean = false) {
        if (reportMode && !force) return
        val panel = root ?: return
        val params = panelParams ?: return
        val targetWidth = dp(if (minimized) 240 else 280)
        if (!force && chromeApplied == minimized && params.width == targetWidth) return
        chromeApplied = minimized
        fullContent?.visibility = if (minimized) View.GONE else View.VISIBLE
        titleRow?.visibility = if (minimized) View.GONE else View.VISIBLE
        miniBar?.visibility = if (minimized) View.VISIBLE else View.GONE
        val h = dp(if (minimized) 8 else 14)
        val v = dp(if (minimized) 6 else 10)
        panel.setPadding(h, v, h, v)
        params.width = targetWidth
        val screenW = resources.displayMetrics.widthPixels
        params.x = params.x.coerceIn(0, (screenW - targetWidth).coerceAtLeast(0))
        runCatching { windowManager?.updateViewLayout(panel, params) }
    }

    private var copyTipView: TextView? = null
    private var copyTipHideRunnable: Runnable? = null

    /** 复制本机地址：只读快照里的完整 URL，UI 层不拼任何 scheme/host/port。 */
    private fun copyLocalAddress(anchor: View? = null) {
        val url = OverlayState.snapshot.localBaseUrl
        if (url.isBlank()) {
            Toast.makeText(this, "地址还没准备好，稍等一下", Toast.LENGTH_SHORT).show()
            return
        }
        TermuxBridge.copyToClipboard(this, "本机地址", url)
        showCopyTip(anchor)
    }

    private fun showCopyTip(anchor: View?, text: String = "本机地址已复制") {
        val tipText = text
        // 屏幕上已有提示时不重建：连点只重置停留时长，动画只播一次，避免叠影和闪烁
        copyTipView?.let { existing ->
            existing.text = tipText
            cancelCopyTipHide()
            existing.animate().cancel()
            existing.alpha = 1f
            scheduleCopyTipHide(existing)
            return
        }

        val tip = TextView(this).apply {
            this.text = tipText
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(dp(12), dp(7), dp(12), dp(7))
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(Color.parseColor("#E6111827"))
                setStroke(dp(1), Color.parseColor("#40FFFFFF"))
            }
            alpha = 0f
        }

        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }

        val loc = IntArray(2)
        anchor?.getLocationOnScreen(loc)

        runCatching {
            windowManager?.addView(tip, params)
            copyTipView = tip

            tip.post {
                val screenW = resources.displayMetrics.widthPixels
                val screenH = resources.displayMetrics.heightPixels
                val ax = if (anchor != null) loc[0] else dp(16)
                val ay = if (anchor != null) loc[1] else dp(96)
                val ah = anchor?.height ?: 0
                params.x = (ax + (anchor?.width ?: 0) / 2 - tip.width / 2)
                    .coerceIn(dp(8), (screenW - tip.width - dp(8)).coerceAtLeast(dp(8)))
                params.y = if (ay + ah + dp(6) + tip.height <= screenH - dp(8)) {
                    ay + ah + dp(6)
                } else {
                    (ay - tip.height - dp(6)).coerceAtLeast(dp(8))
                }
                runCatching { windowManager?.updateViewLayout(tip, params) }
            }

            tip.animate().alpha(1f).setDuration(120L).start()
            scheduleCopyTipHide(tip)
        }
    }

    /** 停留到点后只渐隐一次，渐隐结束即移除视图 */
    private fun scheduleCopyTipHide(tip: TextView) {
        cancelCopyTipHide()
        val runnable = Runnable {
            copyTipHideRunnable = null
            if (copyTipView === tip) {
                tip.animate().alpha(0f).setDuration(180L).withEndAction {
                    dismissCopyTip()
                }.start()
            }
        }
        copyTipHideRunnable = runnable
        handler.postDelayed(runnable, COPY_TIP_HOLD_MS)
    }

    private fun cancelCopyTipHide() {
        copyTipHideRunnable?.let { handler.removeCallbacks(it) }
        copyTipHideRunnable = null
    }

    private fun dismissCopyTip() {
        cancelCopyTipHide()
        copyTipView?.let { tip ->
            copyTipView = null
            tip.animate().cancel()
            runCatching { windowManager?.removeView(tip) }
        }
    }

    /** 悬浮窗简化引导：只保留部署与上线后前往「导入」页两阶段，账号导入确认后结束。 */
    private fun renderTutorial(show: Boolean) {
        val tut = tutorialText ?: return
        val btn = tutorialButton
        val altBtn = tutorialAltButton
        tut.movementMethod = null
        tut.isClickable = false
        if (!show) {
            tut.visibility = View.GONE
            btn?.visibility = View.GONE
            altBtn?.visibility = View.GONE
            return
        }
        tut.visibility = View.VISIBLE
        tut.setTypeface(null, Typeface.NORMAL)
        tut.background = tutorialPanelBackground()
        tut.setOnClickListener(null)

        val snapshot = OverlayState.snapshot
        val dependencySetup = OverlayState.dependencySetup
        val repo = SettingsRepository(applicationContext)
        val deployingNow =
            snapshot.deploying || OverlayState.deployStartedAt > 0L || repo.deploymentId.isNotEmpty()
        val everDeployed = snapshot.hasDeployed ||
            repo.hasDeployed ||
            repo.deploySucceeded ||
            proxyEverOnline

        when {
            snapshot.online && snapshot.accountsLoaded && !snapshot.accountsReady -> renderImportStage(tut, btn, altBtn)
            !snapshot.online && dependencySetup != null -> renderDependencySetup(dependencySetup, tut, btn, altBtn)
            deployingNow || !everDeployed -> renderDeployStage(tut, btn, altBtn)
            else -> {
                tut.text = "反代未运行。请启动服务后再导入。"
                tut.setTextColor(Color.parseColor("#DBEAFE"))
                btn?.visibility = View.GONE
                altBtn?.visibility = View.VISIBLE
                altBtn?.isEnabled = true
                altBtn?.alpha = 1f
                altBtn?.text = "前往导入页"
                altBtn?.setOnClickListener { openApp(tab = MainActivity.TAB_IMPORT) }
            }
        }
    }

    private fun renderImportStage(
        tut: TextView,
        btn: TextView?,
        altBtn: TextView?
    ) {
        tut.setTextColor(Color.parseColor("#DBEAFE"))
        tut.text = "反代服务已上线。请在『导入』页点击『登录 AI Studio』。"
        btn?.visibility = View.VISIBLE
        btn?.isEnabled = true
        btn?.alpha = 1f
        btn?.text = "前往导入页"
        btn?.setOnClickListener { openApp(tab = MainActivity.TAB_IMPORT) }
        altBtn?.visibility = View.GONE
    }

    /** 断线卡：优先级高于引导卡，但只显示一块 */
    private fun renderTakeoverCard(show: Boolean) {
        val tut = tutorialText ?: return
        val btn = tutorialButton
        val altBtn = tutorialAltButton
        tut.movementMethod = null
        tut.isClickable = false
        if (!show) {
            tut.visibility = View.GONE
            btn?.visibility = View.GONE
            altBtn?.visibility = View.GONE
            return
        }
        val sec = if (offlineSince > 0L) {
            ((System.currentTimeMillis() - offlineSince) / 1000L).coerceAtLeast(0L)
        } else {
            0L
        }
        tut.visibility = View.VISIBLE
        tut.text = "反代断线了（已掉线 $sec 秒）\n服务未在运行，可点击下方按钮重新启动"
        tut.setTextColor(Color.parseColor("#FCA5A5"))
        tut.background = tutorialPanelBackground()
        btn?.visibility = View.GONE
        altBtn?.visibility = View.VISIBLE
        altBtn?.isEnabled = true
        altBtn?.alpha = 1f
        altBtn?.text = "诊断"
        altBtn?.setOnClickListener { runDiagnose() }
    }

    /** 频繁掉线提示：复用断线卡的位置，不新增第二张卡。 */
    private fun renderFrequentDropCard(count: Int) {
        val tut = tutorialText ?: return
        val btn = tutorialButton
        val altBtn = tutorialAltButton
        val minuteTotal = (offlineTotal(System.currentTimeMillis()) / 1000L).toInt()
        val reason = if (count >= 3) "10 分钟内 $count 次" else "30 分钟内累计离线 ${minuteTotal} 秒"
        tut.visibility = View.VISIBLE
        tut.text = "反代在频繁掉线（$reason）\n" +
            "安卓可能把 Termux 挂起了：\n" +
            "把 Termux 拉成小窗 / 分屏挂在前台，\n" +
            "并在系统设置里允许 Termux 后台运行、关闭电池优化。"
        tut.setTextColor(Color.parseColor("#FDE68A"))
        tut.background = tutorialPanelBackground()
        tut.setOnClickListener(null)
        btn?.visibility = View.VISIBLE
        btn?.isEnabled = true
        btn?.alpha = 1f
        btn?.text = "打开 Termux"
        btn?.setOnClickListener {
            if (!TermuxBridge.openTermux(this)) {
                Toast.makeText(this, "没能打开 Termux，请从桌面手动启动", Toast.LENGTH_LONG).show()
            }
        }
        altBtn?.visibility = View.VISIBLE
        altBtn?.isEnabled = true
        altBtn?.alpha = 1f
        altBtn?.text = "知道了"
        altBtn?.setOnClickListener { ackDropTip() }
    }

    // ── P1 频繁掉线统计 ────────────────────────────────────────────────────────

    /**
     * 记录一次「掉线 → 恢复」事件。只在恢复时刻记一次，避免同一段掉线被重复计数。
     * 用户主动点「停止反代」造成的那一次下线不计入。
     */
    private fun recordDropRecovery(now: Long, offlineMs: Long) {
        val manualStopAt = guidePrefs.getLong("manual_stop_at", 0L)
        if (manualStopAt > 0L && now - manualStopAt < 2 * 60_000L) return
        if (OverlayState.snapshot.deploying || OverlayState.deployStartedAt > 0L) return

        var winStart = guidePrefs.getLong("drop_window_start", 0L)
        var count = guidePrefs.getInt("drop_count", 0)
        if (winStart <= 0L || now - winStart > DROP_WINDOW_MS) {
            winStart = now
            count = 0
        }
        var offStart = guidePrefs.getLong("offline_window_start", 0L)
        var total = guidePrefs.getLong("offline_total_ms", 0L)
        if (offStart <= 0L || now - offStart > OFFLINE_WINDOW_MS) {
            offStart = now
            total = 0L
        }
        guidePrefs.edit()
            .putLong("drop_window_start", winStart)
            .putInt("drop_count", count + 1)
            .putLong("offline_window_start", offStart)
            .putLong("offline_total_ms", total + offlineMs.coerceAtLeast(0L))
            .apply()
        LogCollector.append("[掉线] 掉线恢复第 ${count + 1} 次，本次离线 ${offlineMs / 1000} 秒")
    }

    /** 当前是否该提示「频繁掉线」（含冷却、手动停服、部署中、刚启动的排除条件）。 */
    private fun shouldWarnFrequentDrops(now: Long): Boolean {
        if (!proxyEverOnline) return false
        val snapshot = OverlayState.snapshot
        if (snapshot.deploying || OverlayState.deployStartedAt > 0L) return false
        if (now - rebuiltAt < DROP_GRACE_MS) return false
        val manualStopAt = guidePrefs.getLong("manual_stop_at", 0L)
        if (manualStopAt > 0L && now - manualStopAt < DROP_GRACE_MS) return false
        val ackAt = guidePrefs.getLong("drop_tip_ack_at", 0L)
        if (ackAt > 0L && now - ackAt < DROP_TIP_ACK_MS) return false
        val shownAt = guidePrefs.getLong("drop_tip_shown_at", 0L)
        if (shownAt > 0L && now - shownAt < DROP_TIP_COOLDOWN_MS) return false
        return dropCount(now) >= 3 || offlineTotal(now) >= OFFLINE_TOTAL_LIMIT_MS
    }

    private fun dropCount(now: Long): Int {
        val start = guidePrefs.getLong("drop_window_start", 0L)
        if (start <= 0L || now - start > DROP_WINDOW_MS) return 0
        return guidePrefs.getInt("drop_count", 0)
    }

    private fun offlineTotal(now: Long): Long {
        val start = guidePrefs.getLong("offline_window_start", 0L)
        if (start <= 0L || now - start > OFFLINE_WINDOW_MS) return 0L
        return guidePrefs.getLong("offline_total_ms", 0L)
    }

    /** 用户点「知道了」：7 天内不再提示，并把计数清零。 */
    private fun ackDropTip() {
        guidePrefs.edit()
            .putLong("drop_tip_ack_at", System.currentTimeMillis())
            .putInt("drop_count", 0)
            .putLong("offline_total_ms", 0L)
            .apply()
        render()
    }

    private fun renderDependencySetup(
        setup: DependencySetup,
        tut: TextView,
        btn: TextView?,
        altBtn: TextView?
    ) {
        val owner = OverlayState.dependencyOwner
        val state = owner?.uiState?.value
        val canRun = state != null && state.termuxExternalCall == TermuxExternalCallState.READY &&
            state.environment.termuxRunCommandGranted && !state.checkingTermux
        val content = SpannableStringBuilder(DependencySetup.INSTRUCTIONS)
        for (command in setup.commands) {
            content.append('\n')
            val start = content.length
            content.append(command.shellCommand)
            if (canRun && command == setup.nextCommand && owner != null) {
                content.setSpan(object : ClickableSpan() {
                    override fun onClick(widget: View) {
                        owner.runDependencyCommand(command)
                        render()
                    }

                    override fun updateDrawState(ds: TextPaint) {
                        ds.color = Color.parseColor("#93C5FD")
                        ds.isUnderlineText = true
                    }
                }, start, content.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            } else {
                val status = setup.commandStatus(command)
                if (status.isNotBlank()) content.append(" · ").append(status)
            }
        }
        if (setup.message.isNotBlank()) content.append('\n').append(setup.message)
        tut.setTextColor(Color.parseColor("#DBEAFE"))
        tut.text = content
        tut.movementMethod = LinkMovementMethod.getInstance()
        btn?.apply {
            visibility = View.VISIBLE
            isEnabled = true
            alpha = 1f
            text = "打开 Termux"
            setOnClickListener { TermuxBridge.openTermux(this@OverlayService) }
        }
        val secondaryLabel = when (setup.phase) {
            DependencySetupPhase.UNCONFIRMED -> DependencySetup.CONFIRM_ENDED
            DependencySetupPhase.RECHECK -> "检查环境"
            DependencySetupPhase.READY -> if (canRun) null else "前往反代页检查授权"
            else -> null
        }
        altBtn?.apply {
            visibility = if (secondaryLabel == null) View.GONE else View.VISIBLE
            isEnabled = true
            alpha = 1f
            text = secondaryLabel.orEmpty()
            setOnClickListener {
                if (owner == null || setup.phase == DependencySetupPhase.READY ||
                    (setup.phase == DependencySetupPhase.RECHECK && state?.environment?.termuxRunCommandGranted != true)
                ) {
                    openApp(tab = MainActivity.TAB_SETUP)
                } else {
                    owner.continueDependencySetup()
                    render()
                }
            }
        }
    }

    private fun renderDeployStage(
        tut: TextView,
        btn: TextView?,
        altBtn: TextView?
    ) {
        tut.setOnClickListener(null)
        tut.setTextColor(Color.parseColor("#DBEAFE"))
        val installed = isPackageInstalled(TermuxBridge.TERMUX_PACKAGE)
        val pending = SettingsRepository(applicationContext).deploymentId.isNotEmpty()
        tut.text = when {
            !installed -> "下载完成后请手动安装。"
            pending -> "正在等待 Termux 部署，请查看原会话的进度。"
            else -> "点击「一键部署反代」后，将打开 Termux 显示部署进度。请保持 Termux 在前台，部署完成后返回反代助手。"
        }
        btn?.visibility = View.VISIBLE
        btn?.isEnabled = true
        btn?.alpha = 1f
        btn?.text = when {
            !installed -> "下载 Termux"
            pending -> "打开 Termux"
            else -> "一键部署反代"
        }
        btn?.setOnClickListener {
            when {
                !installed -> TermuxBridge.downloadTermux(this)
                pending -> TermuxBridge.openTermux(this)
                else -> startDeployFromOverlay()
            }
        }
        altBtn?.visibility = if (pending) View.VISIBLE else View.GONE
        altBtn?.isEnabled = true
        altBtn?.alpha = 1f
        altBtn?.text = "返回反代助手"
        altBtn?.setOnClickListener { openApp(tab = MainActivity.TAB_SETUP) }
    }

    private fun tutorialPanelBackground(): GradientDrawable = GradientDrawable().apply {
        cornerRadius = dp(8).toFloat()
        setColor(Color.parseColor("#14FFFFFF"))
    }

    private fun isPackageInstalled(pkg: String): Boolean =
        runCatching { packageManager.getPackageInfo(pkg, 0) }.isSuccess

    private fun openApp(tab: Int? = null): Boolean {
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (tab != null) putExtra(MainActivity.EXTRA_TAB, tab)
        }
        val ok = runCatching { startActivity(intent) }.isSuccess
        if (!ok) {
            LogCollector.append("[引导] 打开 App 失败")
            Toast.makeText(this, "打不开 App，请从桌面手动打开「反代助手」", Toast.LENGTH_LONG).show()
        }
        handler.post { render() }
        return ok
    }

    private fun startDeployFromOverlay() {
        if (OverlayState.deployRequested) return
        OverlayState.deployRequested = true
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra(MainActivity.EXTRA_DEPLOY_NOW, true)
        }
        runCatching { startActivity(intent) }.onFailure {
            OverlayState.deployRequested = false
            Toast.makeText(this, "请打开反代助手，在反代页开始部署。", Toast.LENGTH_LONG).show()
        }
    }

    /** 已部署服务的启动请求由前台 App 接手并接续授权。 */
    private fun startServiceFromOverlay(action: TermuxAction) {
        val token = OverlayState.prepareStartRequest(action)
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val extra = if (action == TermuxAction.START_TAVERN) MainActivity.EXTRA_START_TAVERN
                else MainActivity.EXTRA_START_SERVICE
            putExtra(extra, token)
        }
        runCatching { startActivity(intent) }.onFailure {
            OverlayState.consumeStartRequest(action, token)
            Toast.makeText(this, "请打开反代助手，在反代页" + action.title + "。", Toast.LENGTH_LONG).show()
        }
    }

    /** 使用已回传的 Termux 日志、服务状态和用户选中的 AI 书签。 */
    private fun runDiagnose() {
        val prefs = SettingsRepository(applicationContext)
        val settings = prefs.load()
        diagnoseJob?.cancel()
        val snap = OverlayState.snapshot
        val stale = OverlayState.statusStale() || snap.localBaseUrl != settings.localBaseUrl
        val health = if (stale) ProxyHealthState.UNKNOWN else snap.health
        val log = LogCollector.getTermuxLog()
        if (log.isBlank()) {
            showReport("暂无可用日志。请打开 Termux 查看命令输出。\n反代状态=${health.label}，已知报错=${snap.error ?: "无"}", openTerminal = true)
            return
        }
        // 严格隔离：只使用用户在「解疑」页选中的那一个书签，不串用另一个途径
        val useLocal = prefs.agentUseLocal

        if (useLocal) {
            if (health != ProxyHealthState.ONLINE) {
                val status = if (health == ProxyHealthState.PORT_CONFLICT) {
                    ProxyHealthState.PORT_CONFLICT_MESSAGE
                } else health.label
                showReport("当前 AI 书签为「本地反代」。$status\n\n请到「反代」页检查服务，或到「解疑」页切换书签。")
                return
            }
            if (prefs.agentLocalModel.isBlank()) {
                showReport("当前「本地反代」还没有选择模型。\n\n请打开 App →「解疑」页底部 → 选中「本地反代」→ 点「连接并拉取模型」选一个模型并保存。")
                return
            }
        } else {
            if (prefs.agentApiKey.isBlank()) {
                showReport("当前 AI 书签为「自定义」，但还没有填写 API Key。\n\n请打开 App →「解疑」页底部配置 API Key，或切到「本地反代」书签。")
                return
            }
            if (prefs.agentModel.isBlank()) {
                showReport("当前「自定义」还没有选择模型。\n\n请打开 App →「解疑」页底部 → 点「连接并拉取模型」选一个模型并保存。")
                return
            }
        }

        showReport("正在读取日志和服务状态，请稍候。")
        diagnoseJob = diagnosisScope.launch {
            val config = AgentConfig(
                baseUrl = prefs.agentBaseUrl,
                apiKey = prefs.agentApiKey,
                model = prefs.agentModel,
                useLocalProxy = useLocal,
                localBaseUrl = "http://127.0.0.1:${settings.port}",
                localModel = prefs.agentLocalModel,
                localApiKey = prefs.agentLocalKey.ifBlank { "aistudio-api" }
            )
            val payload = buildString {
                appendLine("【当前反代状态】${health.label}，端口=${settings.port}，阶段=${snap.stage}，已知报错=${snap.error ?: "无"}")
                appendLine("【最近命令日志】")
                appendLine(log.ifBlank { "（空）" })
            }
            val answer = runCatching {
                AgentEngine().run(
                    config = config,
                    problem = payload,
                    mode = AgentMode.DIAGNOSE,
                    execute = { _, _ -> "" },
                    onLine = { }
                )
            }.getOrElse { "识别失败：${it.message}" }
            showReport(answer.trim())
            OverlayState.update(
                OverlayState.snapshot.copy(
                    aiHint = answer.lineSequence().firstOrNull()?.take(80)
                )
            )
        }
    }

    /** 放大悬浮窗（最大约分屏尺寸）并显示报错分析结果，字多可上下滑动；点 — 收起，点 ✕ 关闭悬浮窗。 */
    private fun showReport(text: String, openTerminal: Boolean = false) {
        val params = panelParams ?: return
        if (!reportMode) {
            savedX = params.x
            savedY = params.y
        }
        reportMode = true
        lastErrorMainText?.visibility = View.GONE
        lastErrorNextText?.visibility = View.GONE
        lastErrorSolveButton?.visibility = View.GONE
        detailsExpanded = true
        detailsBox?.visibility = View.VISIBLE
        aiText?.text = "AI 报错分析（可上下滑动，点右上角 — 收起、✕ 关闭）：\n\n$text"
        aiText?.visibility = View.VISIBLE
        detailsBox?.let { box ->
            box.findViewWithTag<View>("open-report-termux")?.let { box.removeView(it) }
            if (openTerminal) box.addView(android.widget.Button(this).apply {
                tag = "open-report-termux"
                this.text = "打开 Termux"
                setOnClickListener { TermuxBridge.openTermux(this@OverlayService) }
            })
        }
        elapsedText?.visibility = View.VISIBLE

        detailsScroll?.let { sv ->
            sv.visibility = View.VISIBLE
            sv.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            sv.scrollTo(0, 0)
        }

        val dm = resources.displayMetrics
        params.width = (dm.widthPixels * 0.92f).toInt()
        params.height = (dm.heightPixels * 0.50f).toInt()
        params.x = (dm.widthPixels * 0.04f).toInt()
        params.y = dp(48)
        root?.let { view ->
            runCatching { windowManager?.updateViewLayout(view, params) }
        }
    }

    /** 点 — 收起报错面板，悬浮窗恢复原来的小尺寸与位置。 */
    private fun exitReportMode() {
        detailsBox?.let { box ->
            box.findViewWithTag<View>("open-report-termux")?.let { box.removeView(it) }
        }
        reportMode = false
        detailsExpanded = false
        detailsBox?.visibility = View.GONE
        detailsScroll?.let { sv ->
            sv.visibility = View.GONE
            sv.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val params = panelParams ?: return
        params.height = WindowManager.LayoutParams.WRAP_CONTENT
        params.x = savedX
        params.y = savedY
        chromeApplied = null
        applyOverlaySize(force = true)
    }

    private fun startForegroundSafely() {
        val channelId = "overlay_status"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            if (manager?.getNotificationChannel(channelId) == null) {
                manager?.createNotificationChannel(
                    NotificationChannel(
                        channelId,
                        "悬浮窗状态",
                        NotificationManager.IMPORTANCE_MIN
                    )
                )
            }
        }
        val notification: Notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle("反代助手悬浮窗")
            .setContentText("正在显示状态，点「🩺 报错」可调用 AI 分析错误")
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setOngoing(true)
            .build()
        startForeground(2001, notification)
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    companion object {
        /** 复制提示的固定停留时长；连点时以最后一次触发重新计时 */
        private const val COPY_TIP_HOLD_MS = 520L
        /** 悬浮窗日志增量扫描周期 */
        private const val LOG_SCAN_INTERVAL_MS = 5_000L

        @Volatile
        var isRunning: Boolean = false
            private set

        /** P1 频繁掉线：10 分钟内 >= 3 次，或 30 分钟内累计离线 >= 90 秒 */
        private const val DROP_WINDOW_MS = 10 * 60_000L
        private const val OFFLINE_WINDOW_MS = 30 * 60_000L
        private const val OFFLINE_TOTAL_LIMIT_MS = 90_000L
        /** 同一提示 24 小时内只出现一次；用户点过「知道了」后 7 天不再提示 */
        private const val DROP_TIP_COOLDOWN_MS = 24 * 60 * 60_000L
        private const val DROP_TIP_ACK_MS = 7L * 24 * 60 * 60_000L
        /** 服务刚启动 5 分钟内不统计，避免冷启动误报 */
        private const val DROP_GRACE_MS = 5 * 60_000L

        fun start(context: Context) {
            if (!Settings.canDrawOverlays(context)) return
            val intent = Intent(context, OverlayService::class.java)
            ContextCompat.startForegroundService(context, intent)
            isRunning = true
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, OverlayService::class.java))
            isRunning = false
        }
    }
}
