package com.aistudio.proxyhelper.data

internal const val DEFAULT_PROXY_REPO_URL = "https://github.com/Arigels/AIStudioProxyHelper-Stable-Release.git"

data class ProxySettings(
    val port: Int = 8080,
    val proxyUrl: String = "",
    val webPassword: String = "",
    val installDir: String = "\$HOME/aistudio-api",
    val repoUrl: String = DEFAULT_PROXY_REPO_URL,
    val apiTestKey: String = "aistudio-api"
) {
    val localBaseUrl: String
        get() = "http://127.0.0.1:$port"

    fun lanBaseUrl(lanIp: String?): String? {
        return lanIp?.takeIf { it.isNotBlank() }?.let { "http://$it:$port" }
    }
}

data class EnvironmentStatus(
    val is64BitArm: Boolean = true,
    val abiSummary: String = "",
    val termuxInstalled: Boolean = false,
    val termuxVersionName: String? = null,
    val termuxRunCommandGranted: Boolean = false,
    val batteryOptimizationIgnored: Boolean = false,
    val lanIpAddress: String? = null
)

data class ModelDailyQuotaDetail(
    val modelId: String,
    val requests: Int = 0,
    val success: Int = 0,
    val rateLimited: Int = 0,
    val errors: Int = 0,
    val totalTokens: Long = 0L,
    val reasoningTokens: Long = 0L,
    val cachedTokens: Long = 0L,
    val configuredQuota: Int = 20,
    val configuredTokenQuota: Long? = null,
    val quotaUsedPercent: Double = 0.0,
    val tokenQuotaUsedPercent: Double = 0.0,
    val cooldownRemainingSec: Int = 0,
    val dripMode: Boolean = false,
    val isAvailable: Boolean = true
)

sealed interface RecentRequest {
    object Unavailable : RecentRequest
    object Unsupported : RecentRequest
    object Empty : RecentRequest

    data class Completed(
        val completedAtMillis: Long,
        val durationMillis: Long,
        val outcome: Outcome,
        val inputTokens: Long?,
        val outputTokens: Long?,
        val cachedTokens: Long?
    ) : RecentRequest

    enum class Outcome {
        SUCCESS, RATE_LIMITED, AUTH, TRANSPORT, CANCELLED, OTHER
    }
}

data class AccountSummary(
    val id: String,
    val name: String,
    val email: String?,
    val authUser: String,
    val tier: String,
    val enabled: Boolean,
    val group: String,
    val totalRequests: Int = 0,
    val totalSuccess: Int = 0,
    val totalRateLimited: Int = 0,
    val totalErrors: Int = 0,
    val todayTotalRequests: Int = 0,
    val todayTotalTokens: Long = 0L,
    val lastUsed: String? = null,
    val isAvailable: Boolean = true,
    val sessionExpired: Boolean = false,
    val cooldownRemainingSec: Int = 0,
    val modelCooldowns: Map<String, Int> = emptyMap(),
    val todayModels: Map<String, ModelDailyQuotaDetail> = emptyMap(),
    val recentRequest: RecentRequest = RecentRequest.Unavailable
)

data class ModelMatchRule(
    val exact: List<String> = emptyList(),
    val prefixes: List<String> = emptyList(),
    val contains: List<String> = emptyList()
) {
    fun matches(normalizedModel: String): Boolean {
        val clean = normalizedModel.trim().removePrefix("models/").lowercase()
        if (clean.isEmpty()) return false
        if (exact.any { it.trim().removePrefix("models/").lowercase() == clean }) return true
        if (prefixes.any { clean.startsWith(it.trim().lowercase()) }) return true
        if (contains.any { clean.contains(it.trim().lowercase()) }) return true
        return false
    }
}

data class TierQuotaRuleEntry(
    val ruleKey: String,
    val match: ModelMatchRule,
    val dailyLimit: Int,
    val dailyTokenLimit: Long? = null
)

data class TierQuotaConfig(
    val tierName: String,
    val rules: List<TierQuotaRuleEntry> = emptyList(),
    val defaultLimit: Int = 20,
    val defaultTokenLimit: Long? = null
)

data class QuotaOverrideEntry(
    val modelId: String,
    val dailyLimit: Int? = null,
    val dailyTokenLimit: Long? = null
)

data class PaidModelRuleEntry(
    val ruleKey: String,
    val match: ModelMatchRule,
    val requiredTiers: List<String>
)

data class QuotaPolicySnapshot(
    val tierOrder: List<String> = emptyList(),
    val tiers: Map<String, TierQuotaConfig> = emptyMap(),
    val overrides: Map<String, QuotaOverrideEntry> = emptyMap(),
    val paidRules: List<PaidModelRuleEntry> = emptyList(),
    val syncedFromServer: Boolean = false
)

data class ApiKeySummary(
    val name: String,
    val key: String,
    val createdAt: String? = null
)

enum class ProxyHealthState(val label: String) {
    CHECKING("正在确认反代状态…"),
    UNKNOWN("暂无法确认"),
    ONLINE("运行中"),
    CONFIRMED_OFFLINE("反代未运行"),
    PORT_CONFLICT("端口响应异常");

    companion object {
        const val PORT_CONFLICT_MESSAGE = "反代暂不可用。当前端口由其他服务响应。请检查端口后再试。"
    }
}

data class TermuxOperation(
    val id: String,
    val result: String = "正在等待 Termux 执行。"
)

data class TavernRequest(
    val completedAtMs: Long,
    val durationMs: Long,
    val inputTokens: Long?,
    val outputTokens: Long?
)

enum class TavernRecordsAvailability {
    UNAVAILABLE,
    UNAUTHORIZED,
    UNSUPPORTED,
    AVAILABLE
}

data class ServiceStatus(
    val checking: Boolean = false,
    val signerReady: Boolean? = null,
    val signerRunning: Boolean? = null,
    val authEnabled: Boolean = false,
    val accounts: List<AccountSummary> = emptyList(),
    val activeAccountId: String? = null,
    val rotationEnabled: Boolean = false,
    val quotaPolicy: QuotaPolicySnapshot? = null,
    val apiKeys: List<ApiKeySummary> = emptyList(),
    val models: List<String> = emptyList(),
    val lastError: String? = null,
    val lastCheckedAt: Long = 0L,
    val health: ProxyHealthState = ProxyHealthState.CHECKING,
    val accountsLoaded: Boolean = false,
    val modelsLoaded: Boolean = false,
    val tavernRecordsAvailability: TavernRecordsAvailability = TavernRecordsAvailability.UNAVAILABLE,
    val usageRecordingEnabled: Boolean? = null,
    val tavernRecentRequests: List<TavernRequest> = emptyList()
) {
    val online: Boolean get() = health == ProxyHealthState.ONLINE
}

data class ImportResult(
    val success: Boolean,
    val message: String,
    val importedCount: Int = 0
)

enum class RuntimeAction(val argument: String) {
    STATUS("status"),
    INSTALL_WAKE("install-wake"),
    UNINSTALL_WAKE("uninstall-wake"),
    SILENT_ON("silent-on"),
    SILENT_OFF("silent-off"),
    INSTALL_MPV("install-mpv"),
    PREPARE("prepare"),
    AUTOSTART("autostart"),
    UNINSTALL("uninstall")
}

enum class RuntimePlayback { ON, OFF, UNKNOWN }
enum class RuntimeInstall {
    NEEDS_MPV, INSTALLING_MPV, MPV_FAILED, NEEDS_SCRIPT, NEEDS_AUTOSTART,
    INSTALLED, REMOVE_PENDING, EXTERNAL, OTHER, UNKNOWN
}

data class RuntimeReport(
    val wakeInstalled: Boolean?,
    val silentEnabled: Boolean?,
    val playback: RuntimePlayback,
    val install: RuntimeInstall,
    val mpvAvailable: Boolean,
    val wakeRefreshOk: Boolean?,
    val failure: String?
) {
    fun allows(action: RuntimeAction): Boolean = when (action) {
        RuntimeAction.STATUS -> true
        RuntimeAction.INSTALL_WAKE -> wakeInstalled == false
        RuntimeAction.UNINSTALL_WAKE -> wakeInstalled == true
        RuntimeAction.INSTALL_MPV -> install == RuntimeInstall.NEEDS_MPV || install == RuntimeInstall.MPV_FAILED
        RuntimeAction.PREPARE -> install == RuntimeInstall.NEEDS_SCRIPT
        RuntimeAction.AUTOSTART -> install == RuntimeInstall.NEEDS_AUTOSTART
        RuntimeAction.SILENT_ON -> install == RuntimeInstall.INSTALLED &&
            silentEnabled == false && playback == RuntimePlayback.OFF
        RuntimeAction.SILENT_OFF -> install == RuntimeInstall.INSTALLED && silentEnabled == true
        RuntimeAction.UNINSTALL -> install == RuntimeInstall.INSTALLED || install == RuntimeInstall.REMOVE_PENDING
    }
}

data class PublicNetworkRisk(
    val key: String,
    val reason: String,
    val address: String
)

enum class TermuxAction(
    val title: String,
    val subtitle: String
) {
    INSTALL_AND_START(
        title = "一键部署反代",
        subtitle = "自动安装 Git/Python/uv/Go/Zig、编译本地 WAA 签名引擎并启动反代服务"
    ),
    INSTALL_ONLY(
        title = "仅安装与编译依赖",
        subtitle = "克隆仓库并执行 bash install.sh，完成后不立即启动"
    ),
    START_SERVICE(
        title = "启动反代",
        subtitle = "执行 bash start.sh --port，拉起 FastAPI 网关与本地 IPC 签名器"
    ),
    START_TAVERN(
        title = "启动酒馆",
        subtitle = "在独立的 Termux 会话中执行已保存的酒馆指令"
    ),
    STOP_SERVICE(
        title = "停止反代",
        subtitle = "在独立的 Termux 会话中确认并停止 aistudio-api"
    ),
    UPDATE_AND_REBUILD(
        title = "拉取更新并重编引擎",
        subtitle = "执行 git pull && bash install.sh --rebuild 修复或升级版本"
    ),
    ENABLE_EXTERNAL_APPS(
        title = "开启 Termux 外部调用权限",
        subtitle = "写入 allow-external-apps = true 并重载 Termux 配置（首次需要粘贴到 Termux 执行一次）"
    )
}
