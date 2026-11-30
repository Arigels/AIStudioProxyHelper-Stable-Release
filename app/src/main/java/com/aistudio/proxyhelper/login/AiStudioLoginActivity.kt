package com.aistudio.proxyhelper.login

import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.aistudio.proxyhelper.data.CookiePreflight
import com.aistudio.proxyhelper.data.ProxySettings
import com.aistudio.proxyhelper.data.SettingsRepository
import com.aistudio.proxyhelper.network.ProxyApiClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import org.mozilla.geckoview.AllowOrDeny
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoRuntimeSettings
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSessionSettings
import org.mozilla.geckoview.GeckoView
import org.mozilla.geckoview.WebExtension
import org.mozilla.geckoview.WebRequestError
import java.io.File

class AiStudioLoginActivity : Activity() {

    companion object {
        const val EXTRA_RESULT_SUCCESS = "extra_result_success"
        const val EXTRA_RESULT_MESSAGE = "extra_result_message"
        const val EXTRA_RESULT_COUNT = "extra_result_count"

        private const val EXTRACT_TIMEOUT_MS = 8_000L
        private const val LOGIN_UNAVAILABLE = "内置登录暂不可用。请返回『导入』页重试。"
        private const val SESSION_NOT_READY = "暂时无法导入账号。AI Studio 会话尚未就绪。请回到 Playground 后重试。"
        private const val SESSION_CHANGED = "本次导入已结束。AI Studio 的当前账号或页面已变化。请确认目标账号后重试。"
        private var runtimeCreatedInProcess = false
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val activityScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val sessions = mutableListOf<GeckoSession>()

    private var runtime: GeckoRuntime? = null
    private var session: GeckoSession? = null
    private var geckoView: GeckoView? = null
    private var extension: WebExtension? = null
    private var bridgePort: WebExtension.Port? = null
    private var sessionDir: File? = null

    private var ownsRuntime = false
    private var closing = false
    private var active = false

    private var currentUrl = AiStudioLoginSession.HOME_URL
    private var epoch = 0
    private var loaded = false
    private var secure = false
    private var secureHost = ""
    private var canGoBack = false

    private data class ImportRequest(
        val id: Int,
        val epoch: Int,
        val revision: Int,
        val settings: ProxySettings
    )

    private var readyRevision: Int? = null
    private var nextRequestId = 0
    private var pendingExtraction: ImportRequest? = null
    private var submitting = false
    private val importing: Boolean get() = pendingExtraction != null || submitting
    private var imported = false
    private var fatalErrorText: String? = null
    private var inlineNoticeText: String? = null
    private var detailedStepsVisible = false

    private lateinit var stepLoginView: TextView
    private lateinit var stepPlaygroundView: TextView
    private lateinit var stepImportView: TextView
    private lateinit var statusBannerView: TextView
    private lateinit var openPlaygroundBtn: Button
    private lateinit var importBtn: Button
    private lateinit var detailToggleBtn: Button
    private lateinit var detailPanelScroll: ScrollView
    private lateinit var errorContainer: LinearLayout
    private lateinit var errorMessageView: TextView
    private lateinit var retryBtn: Button

    private val extractTimeoutRunnable = Runnable {
        if (pendingExtraction != null) {
            pendingExtraction = null
            inlineNoticeText = "未收到登录会话。读取会话耗时过长。请点击『导入到本机反代』重试。"
            updateHeaderUi()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (currentProcessName() != "$packageName:login" || runtimeCreatedInProcess) {
            setResult(RESULT_CANCELED)
            super.finish()
            return
        }

        val root = buildContentView()
        setContentView(root)
        updateHeaderUi()

        try {
            val dir = AiStudioLoginSession.createEphemeralProfileDir(this)
            sessionDir = dir
            val profilePath = File(dir, "profile").absolutePath

            val runtimeSettings = GeckoRuntimeSettings.Builder()
                .arguments(arrayOf("-profile", profilePath))
                .configFilePath("")
                .consoleOutput(false)
                .remoteDebuggingEnabled(false)
                .build()

            ownsRuntime = true
            runtimeCreatedInProcess = true
            val createdRuntime = GeckoRuntime.create(applicationContext, runtimeSettings)
            runtime = createdRuntime
            createdRuntime.setDelegate {
                stopLoginProcess()
            }

            val gv = GeckoView(this)
            geckoView = gv
            root.addView(gv, LinearLayout.LayoutParams(-1, 0, 1f))

            val initialSession = createSession()
            session = initialSession
            initialSession.open(createdRuntime)
            gv.setSession(initialSession)

            createdRuntime.webExtensionController
                .ensureBuiltIn(AiStudioLoginSession.EXTENSION_LOCATION, AiStudioLoginSession.EXTENSION_ID)
                .accept(
                    { installed ->
                        if (closing || isFinishing || isDestroyed) return@accept
                        if (installed == null) {
                            showFatalState(
                                message = LOGIN_UNAVAILABLE,
                                allowRetry = false
                            )
                            return@accept
                        }
                        extension = installed
                        registerBridgeDelegate(installed)
                        createdRuntime.webExtensionController.setTabActive(initialSession, true)
                        initialSession.loadUri(AiStudioLoginSession.HOME_URL)
                    },
                    {
                        if (closing || isFinishing || isDestroyed) return@accept
                        showFatalState(
                            message = LOGIN_UNAVAILABLE,
                            allowRetry = false
                        )
                    }
                )
        } catch (_: UnsatisfiedLinkError) {
            showFatalState(
                message = LOGIN_UNAVAILABLE,
                allowRetry = false
            )
        } catch (_: NoClassDefFoundError) {
            showFatalState(
                message = LOGIN_UNAVAILABLE,
                allowRetry = false
            )
        } catch (_: Throwable) {
            showFatalState(
                message = LOGIN_UNAVAILABLE,
                allowRetry = false
            )
        }
    }

    private fun buildContentView(): LinearLayout {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#F8FAFC"))
            setOnApplyWindowInsetsListener { v, insets ->
                if (Build.VERSION.SDK_INT >= 30) {
                    val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                    v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                } else {
                    @Suppress("DEPRECATION")
                    v.setPadding(
                        insets.systemWindowInsetLeft,
                        insets.systemWindowInsetTop,
                        insets.systemWindowInsetRight,
                        insets.systemWindowInsetBottom
                    )
                }
                insets
            }
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setBackgroundColor(Color.WHITE)
        }

        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleView = TextView(this).apply {
            text = "登录 AI Studio"
            setTextColor(Color.parseColor("#0F172A"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            setTypeface(typeface, Typeface.BOLD)
        }
        val backBtn = Button(this).apply {
            text = "返回导入页"
            isAllCaps = false
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setOnClickListener { cancelAndClose() }
        }
        titleRow.addView(titleView, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        titleRow.addView(backBtn)
        header.addView(titleRow)

        val stepRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(6), 0, dp(4))
        }
        stepLoginView = buildStepChip("1. 登录 Google")
        stepPlaygroundView = buildStepChip("2. 进入 Playground")
        stepImportView = buildStepChip("3. 导入账号")
        stepRow.addView(stepLoginView, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = dp(4)
        })
        stepRow.addView(stepPlaygroundView, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = dp(4)
        })
        stepRow.addView(stepImportView, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(stepRow)

        statusBannerView = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.parseColor("#1E3A8A"))
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = GradientDrawable().apply {
                cornerRadius = dp(8).toFloat()
                setColor(Color.parseColor("#EFF6FF"))
            }
        }
        header.addView(statusBannerView, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = dp(4)
        })

        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, 0)
        }
        openPlaygroundBtn = Button(this).apply {
            text = "打开 Playground"
            isAllCaps = false
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setOnClickListener { navigateToPlayground() }
        }
        importBtn = Button(this).apply {
            text = "导入到本机反代"
            isAllCaps = false
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setOnClickListener { triggerImport() }
        }
        detailToggleBtn = Button(this).apply {
            text = "查看详细步骤"
            isAllCaps = false
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setOnClickListener {
                detailedStepsVisible = !detailedStepsVisible
                updateHeaderUi()
            }
        }
        actionRow.addView(openPlaygroundBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = dp(4)
        })
        actionRow.addView(importBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.15f).apply {
            marginEnd = dp(4)
        })
        actionRow.addView(detailToggleBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(actionRow)

        val detailText = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.parseColor("#334155"))
            setLineSpacing(dp(2).toFloat(), 1.15f)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            text = buildString {
                appendLine("第一次登录")
                appendLine("1. 确认「反代」页显示服务正在运行，再回到「导入」页点击「登录 AI Studio」。")
                appendLine("2. 如果页面显示「Start」「Get started」或「开始使用」，请点击页面上的按钮。用自己的 Google 账号登录，按网页提示完成验证码、安全确认和使用条款。")
                appendLine("3. 如果仍在欢迎页，请打开网页左上角菜单并选择「Playground」，也可以点击「打开 Playground」。出现可以输入提示词的页面后，点击「导入到本机反代」。")
                appendLine("4. 看到「账号已导入本机反代」后，在「账号」页核对刚导入的账号。内置登录已包含 Cookie 获取功能。")
                appendLine()
                appendLine("导入多个账号")
                appendLine("1. 完成一个账号的导入后，回到「导入」页，再次点击「登录 AI Studio」。App 会开启新的登录会话。")
                appendLine("2. 在 Google 账号选择页选择下一个账号。如果显示上一账号，请返回「导入」页重新打开登录，在 Google 页面选择「使用其他账号」。进入 Playground 并确认当前账号，再点击「导入到本机反代」。")
                append("3. 回到「账号」页确认两个账号均已显示。需要切换反代使用的账号时，点击「切换下一账号」。")
            }
            background = GradientDrawable().apply {
                cornerRadius = dp(8).toFloat()
                setColor(Color.parseColor("#F1F5F9"))
            }
        }
        detailPanelScroll = ScrollView(this).apply {
            visibility = View.GONE
            addView(detailText, LinearLayout.LayoutParams(-1, -2))
        }
        header.addView(detailPanelScroll, LinearLayout.LayoutParams(-1, dp(180)).apply {
            topMargin = dp(6)
        })

        root.addView(header)

        val divider = View(this).apply {
            setBackgroundColor(Color.parseColor("#E2E8F0"))
        }
        root.addView(divider, LinearLayout.LayoutParams(-1, dp(1)))

        errorContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(24), dp(24), dp(24))
            visibility = View.GONE
        }
        errorMessageView = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextColor(Color.parseColor("#991B1B"))
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(16))
        }
        retryBtn = Button(this).apply {
            text = "重试"
            isAllCaps = false
            setOnClickListener { retryCurrentPage() }
        }
        val errorBackBtn = Button(this).apply {
            text = "返回导入页"
            isAllCaps = false
            setOnClickListener { cancelAndClose() }
        }
        errorContainer.addView(errorMessageView)
        errorContainer.addView(retryBtn, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        errorContainer.addView(errorBackBtn, LinearLayout.LayoutParams(-1, -2))
        root.addView(errorContainer, LinearLayout.LayoutParams(-1, 0, 1f))

        return root
    }

    private fun buildStepChip(label: String): TextView = TextView(this).apply {
        text = label
        gravity = Gravity.CENTER
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        setPadding(dp(4), dp(4), dp(4), dp(4))
        maxLines = 1
    }

    private fun registerBridgeDelegate(ext: WebExtension) {
        ext.setMessageDelegate(object : WebExtension.MessageDelegate {
            override fun onConnect(port: WebExtension.Port) {
                if (closing || isFinishing || isDestroyed) return
                val sender = port.sender
                if (sender.webExtension.id != AiStudioLoginSession.EXTENSION_ID ||
                    sender.session != null ||
                    sender.environmentType != WebExtension.MessageSender.ENV_TYPE_EXTENSION
                ) {
                    runCatching { port.disconnect() }
                    return
                }
                bridgePort?.setDelegate(null)
                invalidateSession()
                bridgePort = port
                updateHeaderUi()
                port.setDelegate(object : WebExtension.PortDelegate {
                    override fun onPortMessage(message: Any, p: WebExtension.Port) {
                        if (closing || isFinishing || isDestroyed || p !== bridgePort) return
                        val json = message as? JSONObject ?: return
                        handleBridgeMessage(json)
                    }

                    override fun onDisconnect(p: WebExtension.Port) {
                        if (p === bridgePort) {
                            bridgePort = null
                            invalidateSession()
                            updateHeaderUi()
                        }
                    }
                })
            }
        }, AiStudioLoginSession.BRIDGE_APP)
    }

    private fun handleBridgeMessage(json: JSONObject) {
        val revision = json.optInt("revision", -1)
        when (json.optString("op")) {
            "ready_state" -> {
                if (json.optString("url") != currentUrl) return
                val ready = json.optBoolean("ready") && revision >= 0
                val nextRevision = revision.takeIf { ready }
                if (readyRevision != null && readyRevision != nextRevision) invalidateSession()
                readyRevision = nextRevision
                if (!ready && inlineNoticeText == null && isSessionEligible()) {
                    inlineNoticeText = SESSION_NOT_READY
                } else if (ready && inlineNoticeText == SESSION_NOT_READY) {
                    inlineNoticeText = null
                }
                updateHeaderUi()
            }
            "extract_error", "cookies_payload" -> {
                val request = pendingExtraction ?: return
                if (json.optInt("requestId", -1) != request.id ||
                    json.optInt("epoch", -1) != request.epoch || revision != request.revision
                ) return

                mainHandler.removeCallbacks(extractTimeoutRunnable)
                pendingExtraction = null
                val cookies = json.optJSONArray("cookies")
                when {
                    request.epoch != epoch || readyRevision != request.revision ||
                        !isSessionEligible() || !matchesImportSettings(request.settings) ||
                        json.optString("reason") == "session_changed" -> {
                        invalidateSession()
                        inlineNoticeText = SESSION_CHANGED
                    }
                    json.optString("op") != "cookies_payload" || cookies == null ->
                        inlineNoticeText = SESSION_NOT_READY
                    else -> {
                        performLoopbackImport(request, cookies)
                        return
                    }
                }
                updateHeaderUi()
            }
        }
    }

    private fun matchesImportSettings(snapshot: ProxySettings): Boolean {
        val current = SettingsRepository(applicationContext).load()
        return current.localBaseUrl == snapshot.localBaseUrl && current.webPassword == snapshot.webPassword
    }

    private fun performLoopbackImport(request: ImportRequest, cookies: JSONArray) {
        val rawCookies = cookies.toString()
        if (!CookiePreflight.inspect(rawCookies)) {
            inlineNoticeText = SESSION_NOT_READY
            updateHeaderUi()
            return
        }

        submitting = true
        updateHeaderUi()
        activityScope.launch {
            val result = ProxyApiClient().importCookiesDirect(request.settings, rawCookies)
            if (closing || isFinishing || isDestroyed) return@launch
            submitting = false
            if (request.epoch != epoch || !isSessionEligible() || !matchesImportSettings(request.settings)) {
                inlineNoticeText = SESSION_CHANGED
            } else if (result.success) {
                imported = true
                val out = Intent().apply {
                    putExtra(EXTRA_RESULT_SUCCESS, true)
                    putExtra(EXTRA_RESULT_MESSAGE, result.message)
                    putExtra(EXTRA_RESULT_COUNT, result.importedCount)
                }
                setResult(RESULT_OK, out)
                finish()
            } else {
                inlineNoticeText = result.message
            }
            updateHeaderUi()
        }
    }

    private fun invalidateSession() {
        epoch++
        readyRevision = null
        if (importing) inlineNoticeText = SESSION_CHANGED
        if (pendingExtraction != null) {
            pendingExtraction = null
            mainHandler.removeCallbacks(extractTimeoutRunnable)
        }
    }

    private fun createSession(): GeckoSession {
        val next = GeckoSession(GeckoSessionSettings.Builder().build())
        sessions.add(next)
        next.contentDelegate = object : GeckoSession.ContentDelegate {}
        next.navigationDelegate = object : GeckoSession.NavigationDelegate {
            override fun onLocationChange(
                s: GeckoSession,
                url: String?,
                permissions: MutableList<GeckoSession.PermissionDelegate.ContentPermission>,
                gesture: Boolean
            ) {
                if (!acceptsPageEvents(s)) return
                val nextUrl = url.orEmpty()
                if (nextUrl != currentUrl) invalidateSession()
                currentUrl = nextUrl
                if (AiStudioLoginSession.isGoogleRejectedUrl(currentUrl)) {
                    showFatalState(
                        message = "无法完成 AI Studio 登录。请检查网络后重试。",
                        allowRetry = true
                    )
                    return
                }
                updateHeaderUi()
            }

            override fun onCanGoBack(s: GeckoSession, value: Boolean) {
                if (acceptsPageEvents(s)) canGoBack = value
            }

            override fun onLoadRequest(
                s: GeckoSession,
                request: GeckoSession.NavigationDelegate.LoadRequest
            ): GeckoResult<AllowOrDeny> {
                if (imported || closing || isFinishing || isDestroyed) {
                    return GeckoResult.fromValue(AllowOrDeny.DENY)
                }
                val permitted = AiStudioLoginSession.allowsNavigation(request.uri)
                if (permitted && s === session && importing && request.uri != currentUrl) {
                    invalidateSession()
                    updateHeaderUi()
                }
                return GeckoResult.fromValue(if (permitted) AllowOrDeny.ALLOW else AllowOrDeny.DENY)
            }

            override fun onLoadError(
                s: GeckoSession,
                uri: String?,
                error: WebRequestError
            ): GeckoResult<String>? {
                if (acceptsPageEvents(s) && fatalErrorText == null) {
                    loaded = false
                    secure = false
                    showFatalState(
                        message = "无法完成 AI Studio 登录。请检查网络后重试。",
                        allowRetry = true
                    )
                }
                return null
            }

            override fun onNewSession(old: GeckoSession, uri: String): GeckoResult<GeckoSession>? {
                if (!acceptsPageEvents(old)) return null
                if (!AiStudioLoginSession.allowsNavigation(uri)) return null
                val popup = createSession()
                session = popup
                loaded = false
                secure = false
                invalidateSession()
                mainHandler.post {
                    if (acceptsPageEvents(popup)) {
                        geckoView?.releaseSession()
                        geckoView?.setSession(popup)
                        runtime?.webExtensionController?.apply {
                            setTabActive(old, false)
                            setTabActive(popup, true)
                        }
                        updateHeaderUi()
                    }
                }
                return GeckoResult.fromValue(popup)
            }
        }
        next.progressDelegate = object : GeckoSession.ProgressDelegate {
            override fun onPageStart(s: GeckoSession, url: String) {
                if (!acceptsPageEvents(s)) return
                loaded = false
                secure = false
                invalidateSession()
                currentUrl = url
                updateHeaderUi()
            }

            override fun onPageStop(s: GeckoSession, success: Boolean) {
                if (!acceptsPageEvents(s)) return
                loaded = success
                if (!success && fatalErrorText == null) {
                    invalidateSession()
                }
                updateHeaderUi()
            }

            override fun onSecurityChange(
                s: GeckoSession,
                info: GeckoSession.ProgressDelegate.SecurityInformation
            ) {
                if (!acceptsPageEvents(s)) return
                secure = info.isSecure && !info.isException
                secureHost = info.host.orEmpty()
                if (!secure || secureHost != "aistudio.google.com") {
                    invalidateSession()
                }
                updateHeaderUi()
            }
        }
        return next
    }

    private fun acceptsPageEvents(source: GeckoSession): Boolean =
        source === session && !imported && !closing && !isFinishing && !isDestroyed

    private fun isSessionEligible(): Boolean {
        if (!active || closing || isFinishing || isDestroyed || fatalErrorText != null || imported) return false
        if (session == null || !AiStudioLoginSession.allowsNavigation(currentUrl)) return false
        return AiStudioLoginSession.isPlaygroundEligible(currentUrl, loaded, secure, secureHost)
    }

    private fun navigateToPlayground() {
        if (importing || imported || closing || fatalErrorText != null) return
        inlineNoticeText = null
        invalidateSession()
        session?.loadUri(AiStudioLoginSession.HOME_URL)
        updateHeaderUi()
    }

    private fun triggerImport() {
        if (importing || imported || closing || fatalErrorText != null) return
        val revision = readyRevision
        if (revision == null || !isSessionEligible()) {
            inlineNoticeText = SESSION_NOT_READY
            updateHeaderUi()
            return
        }
        val activePort = bridgePort
        if (activePort == null) {
            inlineNoticeText = LOGIN_UNAVAILABLE
            updateHeaderUi()
            return
        }

        val request = ImportRequest(
            ++nextRequestId, epoch, revision, SettingsRepository(applicationContext).load()
        )
        pendingExtraction = request
        inlineNoticeText = "正在导入账号。"
        updateHeaderUi()

        mainHandler.removeCallbacks(extractTimeoutRunnable)
        mainHandler.postDelayed(extractTimeoutRunnable, EXTRACT_TIMEOUT_MS)
        runCatching {
            activePort.postMessage(
                JSONObject()
                    .put("op", "extract_cookies")
                    .put("epoch", request.epoch)
                    .put("requestId", request.id)
                    .put("revision", request.revision)
                    .put("url", currentUrl)
            )
        }.onFailure {
            mainHandler.removeCallbacks(extractTimeoutRunnable)
            pendingExtraction = null
            inlineNoticeText = LOGIN_UNAVAILABLE
            updateHeaderUi()
        }
    }

    private fun showFatalState(message: String, allowRetry: Boolean) {
        fatalErrorText = message
        invalidateSession()
        geckoView?.visibility = View.GONE
        errorMessageView.text = message
        retryBtn.visibility = if (allowRetry) View.VISIBLE else View.GONE
        errorContainer.visibility = View.VISIBLE
        updateHeaderUi()
    }

    private fun retryCurrentPage() {
        fatalErrorText = null
        inlineNoticeText = null
        errorContainer.visibility = View.GONE
        geckoView?.visibility = View.VISIBLE
        val target = currentUrl.takeIf { AiStudioLoginSession.allowsNavigation(it) }
            ?: AiStudioLoginSession.HOME_URL
        session?.loadUri(target)
        updateHeaderUi()
    }

    private fun updateHeaderUi() {
        val readyNow = readyRevision != null && isSessionEligible()
        val currentStep = AiStudioLoginSession.resolveStep(currentUrl, readyNow)

        styleStepChip(stepLoginView, currentStep == AiStudioLoginSession.LoginStep.GOOGLE_LOGIN, currentStep.ordinal > 0)
        styleStepChip(stepPlaygroundView, currentStep == AiStudioLoginSession.LoginStep.ENTER_PLAYGROUND, currentStep.ordinal > 1)
        styleStepChip(stepImportView, currentStep == AiStudioLoginSession.LoginStep.IMPORT_ACCOUNT, imported)

        val bannerText = when {
            fatalErrorText != null -> fatalErrorText!!
            importing && inlineNoticeText != SESSION_CHANGED -> "正在导入账号。"
            imported -> "账号已导入本机反代。"
            inlineNoticeText != null -> inlineNoticeText!!
            readyNow -> "已进入 Playground。请点击「导入到本机反代」。"
            else -> "请在 Google 页面完成登录和安全验证。进入 Playground 后，再点击「导入到本机反代」。"
        }
        statusBannerView.text = bannerText
        val isErrorBanner = fatalErrorText != null ||
            (inlineNoticeText != null && (!importing || inlineNoticeText == SESSION_CHANGED) && !imported)
        statusBannerView.setTextColor(
            Color.parseColor(
                when {
                    imported -> "#14532D"
                    isErrorBanner -> "#991B1B"
                    else -> "#1E3A8A"
                }
            )
        )
        statusBannerView.background = GradientDrawable().apply {
            cornerRadius = dp(8).toFloat()
            setColor(
                Color.parseColor(
                    when {
                        imported -> "#DCFCE7"
                        isErrorBanner -> "#FEE2E2"
                        else -> "#EFF6FF"
                    }
                )
            )
        }

        openPlaygroundBtn.isEnabled = !importing && !imported && fatalErrorText == null
        importBtn.isEnabled = !importing && !imported && fatalErrorText == null && readyNow
        detailPanelScroll.visibility = if (detailedStepsVisible) View.VISIBLE else View.GONE
        detailToggleBtn.text = if (detailedStepsVisible) "收起详细步骤" else "查看详细步骤"
    }

    private fun styleStepChip(view: TextView, activeStep: Boolean, completedStep: Boolean) {
        val bgColor = when {
            activeStep -> "#DBEAFE"
            completedStep -> "#DCFCE7"
            else -> "#F1F5F9"
        }
        val textColor = when {
            activeStep -> "#1D4ED8"
            completedStep -> "#15803D"
            else -> "#64748B"
        }
        view.setTextColor(Color.parseColor(textColor))
        view.setTypeface(null, if (activeStep) Typeface.BOLD else Typeface.NORMAL)
        view.background = GradientDrawable().apply {
            cornerRadius = dp(6).toFloat()
            setColor(Color.parseColor(bgColor))
        }
    }

    private fun cancelAndClose() {
        setResult(RESULT_CANCELED)
        finish()
    }

    override fun onResume() {
        super.onResume()
        active = true
        if (!closing && fatalErrorText == null) {
            updateHeaderUi()
        }
    }

    override fun onPause() {
        active = false
        if (importing) invalidateSession()
        super.onPause()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (detailedStepsVisible) {
            detailedStepsVisible = false
            updateHeaderUi()
        } else if (!importing && canGoBack && fatalErrorText == null) {
            session?.goBack()
        } else {
            cancelAndClose()
        }
    }

    override fun onDestroy() {
        if (runtimeCreatedInProcess && !ownsRuntime) {
            super.onDestroy()
            return
        }
        closing = true
        mainHandler.removeCallbacksAndMessages(null)
        activityScope.cancel()
        runCatching {
            bridgePort?.setDelegate(null)
            bridgePort?.disconnect()
        }
        bridgePort = null
        runCatching {
            extension?.setMessageDelegate(null, AiStudioLoginSession.BRIDGE_APP)
        }
        extension = null
        runCatching { geckoView?.releaseSession() }
        geckoView = null
        sessions.forEach { s ->
            s.navigationDelegate = null
            s.progressDelegate = null
            s.contentDelegate = null
            runCatching { s.close() }
        }
        sessions.clear()
        session = null
        val rt = runtime
        runtime = null
        if (rt != null) {
            runCatching { rt.shutdown() }
        }
        mainHandler.postDelayed({ stopLoginProcess() }, 1000L)
        super.onDestroy()
    }

    private fun stopLoginProcess() {
        AiStudioLoginSession.deleteSessionDir(sessionDir)
        sessionDir = null
        if (currentProcessName() == "$packageName:login") {
            android.os.Process.killProcess(android.os.Process.myPid())
        }
    }

    private fun currentProcessName(): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            return Application.getProcessName()
        }
        val pid = android.os.Process.myPid()
        val am = getSystemService(ACTIVITY_SERVICE) as? ActivityManager
        return am?.runningAppProcesses?.firstOrNull { it.pid == pid }?.processName.orEmpty()
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()
}
