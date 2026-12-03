package com.aistudio.proxyhelper.data

import android.content.Context
import android.content.SharedPreferences

class SettingsRepository(context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): ProxySettings {
        val storedPort = prefs.getInt(KEY_PORT, 8080)
        return ProxySettings(
            port = if (storedPort < 1024) 8080 else storedPort.coerceAtMost(65535),
            proxyUrl = prefs.getString(KEY_PROXY_URL, "") ?: "",
            webPassword = prefs.getString(KEY_WEB_PASSWORD, "") ?: "",
            installDir = prefs.getString(KEY_INSTALL_DIR, "\$HOME/aistudio-api")
                ?.takeIf { it.isNotBlank() } ?: "\$HOME/aistudio-api",
            repoUrl = resolveRepoUrl(prefs.getString(KEY_REPO_URL, "").orEmpty()),
            apiTestKey = prefs.getString(KEY_API_TEST_KEY, "aistudio-api")
                ?.takeIf { it.isNotBlank() } ?: "aistudio-api"
        )
    }

    fun save(settings: ProxySettings) {
        prefs.edit()
            .putInt(KEY_PORT, settings.port.coerceIn(1024, 65535))
            .putString(KEY_PROXY_URL, settings.proxyUrl.trim())
            .putString(KEY_WEB_PASSWORD, settings.webPassword.trim())
            .putString(KEY_INSTALL_DIR, settings.installDir.trim().ifBlank { "\$HOME/aistudio-api" })
            .putString(KEY_REPO_URL, resolveRepoUrl(settings.repoUrl))
            .putString(KEY_API_TEST_KEY, settings.apiTestKey.trim().ifBlank { "aistudio-api" })
            .apply()
    }

    fun resolveRepoUrl(value: String): String = value.ifBlank {
        val startedWithCurrentSourcePolicy = prefs.getBoolean(KEY_STARTED_WITH_CURRENT_SOURCE_POLICY, false)
        if ((hasDeployed || deploySucceeded) && !startedWithCurrentSourcePolicy) {
            LEGACY_PROXY_REPO_URL
        } else {
            DEFAULT_PROXY_REPO_URL
        }
    }

    fun saveMigratedRepoUrl(expectedRepoUrl: String): Boolean {
        val currentRepoUrl = resolveRepoUrl(prefs.getString(KEY_REPO_URL, "").orEmpty())
        if (currentRepoUrl != expectedRepoUrl || !isLegacyProxyRepoUrl(currentRepoUrl)) return false
        prefs.edit().putString(KEY_REPO_URL, DEFAULT_PROXY_REPO_URL).apply()
        return true
    }

    /** 是否成功发起过安装（用于区分首次安装 / 日常启动）。 */
    var hasDeployed: Boolean
        get() = prefs.getBoolean(KEY_HAS_DEPLOYED, false)
        set(value) {
            prefs.edit().putBoolean(KEY_HAS_DEPLOYED, value).apply()
        }

    val deploymentId: String get() = prefs.getString("deployment_id", "").orEmpty()
    val deploymentPort: Int get() = prefs.getInt("deployment_port", 0)
    val deploymentTime: Long get() = prefs.getLong("deployment_time", 0L)
    val deploymentNotice: Boolean get() = prefs.getBoolean("deployment_notice", false)
    val deploymentSignal: String get() = prefs.getString("deployment_signal", "").orEmpty()
    val deploymentSourceMigrated: Boolean get() = prefs.getBoolean("deployment_source_migrated", false)

    fun recordDeploymentSignal(id: String, signal: String): Unit = synchronized(deploymentLock) {
        if (id.isEmpty() || deploymentId != id) return@synchronized
        val started = signal == "started" || signal == "started-migrated"
        if (!started && signal.toIntOrNull() == null) return@synchronized
        val edit = prefs.edit()
        if (signal == "started-migrated") edit.putBoolean("deployment_source_migrated", true)
        if (!started || deploymentSignal.isEmpty()) {
            edit.putString("deployment_signal", if (started) "started" else signal)
        }
        edit.apply()
    }

    fun beginDeployment(id: String, port: Int) = synchronized(deploymentLock) {
        val edit = prefs.edit().putString("deployment_id", id).putInt("deployment_port", port)
            .remove("deployment_signal").remove("deployment_source_migrated")
            .putLong("deployment_time", System.currentTimeMillis())
        // 成功记录出现后，仍能区分本版新部署与升级前的老安装。
        if (!hasDeployed && !deploySucceeded) {
            edit.putBoolean(KEY_STARTED_WITH_CURRENT_SOURCE_POLICY, true)
        }
        edit.apply()
    }

    fun endDeployment(completed: Boolean, notify: Boolean = false) = synchronized(deploymentLock) {
        val edit = prefs.edit().remove("deployment_id").remove("deployment_time")
            .remove("deployment_port").remove("deployment_signal").remove("deployment_source_migrated")
        if (completed) {
            edit.putBoolean(KEY_HAS_DEPLOYED, true).putBoolean(KEY_DEPLOY_SUCCEEDED, true)
            edit.putBoolean("deployment_notice", notify).remove("deployment_notice_shown")
        }
        edit.apply()
    }

    fun markDeploymentNoticeShown(): Boolean {
        if (!deploymentNotice || prefs.getBoolean("deployment_notice_shown", false)) return false
        prefs.edit().putBoolean("deployment_notice_shown", true).apply()
        return true
    }

    fun dismissDeploymentNotice() {
        prefs.edit().remove("deployment_notice").apply()
    }

    /** AI 助手使用的接口地址（OpenAI 兼容）。 */
    var agentBaseUrl: String
        get() = prefs.getString(KEY_AGENT_BASE_URL, "https://api.deepseek.com") ?: ""
        set(value) {
            prefs.edit().putString(KEY_AGENT_BASE_URL, value.trim()).apply()
        }

    /** AI 助手使用的 API Key。 */
    var agentApiKey: String
        get() = prefs.getString(KEY_AGENT_API_KEY, "") ?: ""
        set(value) {
            prefs.edit().putString(KEY_AGENT_API_KEY, value.trim()).apply()
        }

    /** AI 助手使用的模型名（默认留空，等用户拉取后选择）。 */
    var agentModel: String
        get() = prefs.getString(KEY_AGENT_MODEL, "") ?: ""
        set(value) {
            prefs.edit().putString(KEY_AGENT_MODEL, value.trim()).apply()
        }

    /** AI 助手是否改用本机反代出来的模型（免费，无需外部 Key）。 */
    var agentUseLocal: Boolean
        get() = prefs.getBoolean(KEY_AGENT_USE_LOCAL, false)
        set(value) {
            prefs.edit().putBoolean(KEY_AGENT_USE_LOCAL, value).apply()
        }

    /** 本机反代模型名（默认留空，等拉取后选择）。 */
    var agentLocalModel: String
        get() = prefs.getString(KEY_AGENT_LOCAL_MODEL, "") ?: ""
        set(value) {
            prefs.edit().putString(KEY_AGENT_LOCAL_MODEL, value.trim()).apply()
        }

    /** 本机反代使用的 API Key（服务未配置鉴权时任意非空即可）。 */
    var agentLocalKey: String
        get() = prefs.getString(KEY_AGENT_LOCAL_KEY, "aistudio-api") ?: ""
        set(value) {
            prefs.edit().putString(KEY_AGENT_LOCAL_KEY, value.trim()).apply()
        }

    /** 用户是否希望开启悬浮窗（默认开启，授权后自动拉起）。 */
    var overlayDesired: Boolean
        get() = prefs.getBoolean(KEY_OVERLAY_DESIRED, true)
        set(value) {
            prefs.edit().putBoolean(KEY_OVERLAY_DESIRED, value).apply()
        }

    /** 是否已经主动提示过一次悬浮窗授权。 */
    var overlayPromptShown: Boolean
        get() = prefs.getBoolean(KEY_OVERLAY_PROMPTED, false)
        set(value) {
            prefs.edit().putBoolean(KEY_OVERLAY_PROMPTED, value).apply()
        }

    /** 是否已阅读并同意首次打开的风险与开源免费免责声明。 */
    var disclaimerAccepted: Boolean
        get() = prefs.getBoolean(KEY_DISCLAIMER_ACCEPTED, false)
        set(value) {
            prefs.edit().putBoolean(KEY_DISCLAIMER_ACCEPTED, value).apply()
        }

    /** 是否已经展示过「首次使用权限设置」引导。 */
    var permissionWizardShown: Boolean
        get() = prefs.getBoolean(KEY_PERMISSION_WIZARD, false)
        set(value) {
            prefs.edit().putBoolean(KEY_PERMISSION_WIZARD, value).apply()
        }

    /** 是否至少成功启动过一次服务（用于「部署完成」后才显示启动反代）。 */
    var deploySucceeded: Boolean
        get() = prefs.getBoolean(KEY_DEPLOY_SUCCEEDED, false)
        set(value) {
            prefs.edit().putBoolean(KEY_DEPLOY_SUCCEEDED, value).apply()
        }

    var clientConnectionConfirmed: Boolean
        get() = prefs.getBoolean(KEY_CLIENT_CONNECTION_CONFIRMED, false)
        set(value) {
            prefs.edit().putBoolean(KEY_CLIENT_CONNECTION_CONFIRMED, value).apply()
        }

    /** 是否已通过本机反代确认导入过至少一个账号（用于首次导入后跳转账号页）。 */
    var hasImportedAccount: Boolean
        get() = prefs.getBoolean(KEY_HAS_IMPORTED_ACCOUNT, false)
        set(value) {
            prefs.edit().putBoolean(KEY_HAS_IMPORTED_ACCOUNT, value).apply()
        }

    companion object {
        private val deploymentLock = Any()
        private const val PREFS_NAME = "aistudio_proxy_helper_prefs"
        private const val KEY_PORT = "port"
        private const val KEY_CLIENT_CONNECTION_CONFIRMED = "client_connection_confirmed"
        private const val KEY_PROXY_URL = "proxy_url"
        private const val KEY_WEB_PASSWORD = "web_password"
        private const val KEY_INSTALL_DIR = "install_dir"
        private const val KEY_REPO_URL = "repo_url"
        private const val KEY_STARTED_WITH_CURRENT_SOURCE_POLICY = "started_with_current_source_policy"
        internal const val LEGACY_PROXY_REPO_URL = "https://github.com/DeconstructedCube/aistudio-api.git"

        internal fun proxyRepoUrlKey(value: String): String =
            value.trim().trimEnd('/').removeSuffix(".git").lowercase()

        internal fun isLegacyProxyRepoUrl(value: String): Boolean =
            proxyRepoUrlKey(value) == proxyRepoUrlKey(LEGACY_PROXY_REPO_URL)
        private const val KEY_API_TEST_KEY = "api_test_key"
        private const val KEY_HAS_DEPLOYED = "has_deployed"
        private const val KEY_AGENT_BASE_URL = "agent_base_url"
        private const val KEY_AGENT_API_KEY = "agent_api_key"
        private const val KEY_AGENT_MODEL = "agent_model"
        private const val KEY_AGENT_USE_LOCAL = "agent_use_local"
        private const val KEY_AGENT_LOCAL_MODEL = "agent_local_model"
        private const val KEY_AGENT_LOCAL_KEY = "agent_local_key"
        private const val KEY_OVERLAY_DESIRED = "overlay_desired"
        private const val KEY_OVERLAY_PROMPTED = "overlay_prompted"
        private const val KEY_DISCLAIMER_ACCEPTED = "disclaimer_accepted"
        private const val KEY_PERMISSION_WIZARD = "permission_wizard"
        private const val KEY_DEPLOY_SUCCEEDED = "deploy_succeeded"
        private const val KEY_HAS_IMPORTED_ACCOUNT = "has_imported_account"
    }
}
