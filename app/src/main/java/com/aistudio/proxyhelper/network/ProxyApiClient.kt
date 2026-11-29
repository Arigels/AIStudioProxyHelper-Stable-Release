package com.aistudio.proxyhelper.network

import com.aistudio.proxyhelper.data.AccountSummary
import com.aistudio.proxyhelper.data.ApiKeySummary
import com.aistudio.proxyhelper.data.ImportResult
import com.aistudio.proxyhelper.data.ModelDailyQuotaDetail
import com.aistudio.proxyhelper.data.ProxyHealthState
import com.aistudio.proxyhelper.data.ProxySettings
import com.aistudio.proxyhelper.data.QuotaPolicyResolver
import com.aistudio.proxyhelper.data.QuotaPolicySnapshot
import com.aistudio.proxyhelper.data.RecentRequest
import com.aistudio.proxyhelper.data.ServiceStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.ConnectException
import java.net.Proxy
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeParseException
import java.util.concurrent.TimeUnit

class ProxyApiClient {

    private val probeClient = OkHttpClient.Builder()
        .proxy(Proxy.NO_PROXY)
        .followRedirects(false)
        .followSslRedirects(false)
        .callTimeout(5, TimeUnit.SECONDS)
        .connectTimeout(2500, TimeUnit.MILLISECONDS)
        .readTimeout(4000, TimeUnit.MILLISECONDS)
        .writeTimeout(4000, TimeUnit.MILLISECONDS)
        .build()

    private val quickClient = probeClient.newBuilder()
        .retryOnConnectionFailure(false)
        .callTimeout(2, TimeUnit.SECONDS)
        .connectTimeout(1500, TimeUnit.MILLISECONDS)
        .readTimeout(1500, TimeUnit.MILLISECONDS)
        .build()

    private val actionClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    /** 导入 Cookie 专用客户端：严格禁止重定向，防止凭据被转发到非本机环回地址。 */
    private val loopbackImportClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    private val utcRequestTimestamp = Regex(
        """([0-9]{4}-[0-9]{2}-[0-9]{2}[Tt][0-9]{2}:[0-9]{2}:[0-9]{2})(?:\.([0-9]+))?(?:[Zz]|[+-]00:00)"""
    )

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    suspend fun probeHealth(settings: ProxySettings): Boolean =
        probeProxyHealth(settings) == ProxyHealthState.ONLINE

    suspend fun probeProxyHealth(settings: ProxySettings): ProxyHealthState = withContext(Dispatchers.IO) {
        val base = settings.localBaseUrl
        fun fetchJson(path: String, limit: Long): JSONObject? {
            val request = Request.Builder().url("$base$path").build()
            return quickClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                val body = response.peekBody(limit + 1)
                if (body.contentLength() > limit) return@use null
                runCatching { JSONObject(body.string()) }.getOrNull()
            }
        }

        val health = try {
            fetchJson("/health", 1024)
        } catch (error: ConnectException) {
            val refused = generateSequence<Throwable>(error) { it.cause }.any {
                it is android.system.ErrnoException && it.errno == android.system.OsConstants.ECONNREFUSED ||
                    it.message?.contains("ECONNREFUSED") == true ||
                    it.message?.contains("Connection refused", ignoreCase = true) == true
            }
            return@withContext if (refused) ProxyHealthState.CONFIRMED_OFFLINE else ProxyHealthState.UNKNOWN
        } catch (_: java.net.ProtocolException) {
            return@withContext ProxyHealthState.PORT_CONFLICT
        } catch (_: java.io.IOException) {
            return@withContext ProxyHealthState.UNKNOWN
        }
        if (health?.optString("status") != "ok") return@withContext ProxyHealthState.PORT_CONFLICT

        val schema = try {
            fetchJson("/openapi.json", 256 * 1024)
        } catch (_: java.io.IOException) {
            return@withContext ProxyHealthState.UNKNOWN
        }
        val paths = schema?.optJSONObject("paths")
        if (schema?.optJSONObject("info")?.optString("title") == "AI Studio API" &&
            paths?.has("/health") == true && paths.has("/rotation")
        ) ProxyHealthState.ONLINE else ProxyHealthState.PORT_CONFLICT
    }

    suspend fun fetchServiceStatus(settings: ProxySettings): ServiceStatus =
        withContext(Dispatchers.IO) {
            val base = settings.localBaseUrl
            val now = System.currentTimeMillis()
            val health = probeProxyHealth(settings)
            if (health != ProxyHealthState.ONLINE) {
                return@withContext ServiceStatus(
                    health = health,
                    lastError = when (health) {
                        ProxyHealthState.PORT_CONFLICT -> "端口响应异常，请检查是否被其他服务占用。"
                        ProxyHealthState.CONFIRMED_OFFLINE -> "端口 ${settings.port} 未监听"
                        else -> "反代状态待确认，请查看本次输出。"
                    },
                    lastCheckedAt = now
                )
            }

            // 2. Check /config (protected if AISTUDIO_WEB_PASSWORD is set)
            var signerReady: Boolean? = null
            var signerRunning: Boolean? = null
            var authEnabled = false
            var authError: String? = null
            var yamlContent: String? = null

            runCatching {
                val req = Request.Builder()
                    .url("$base/config")
                    .applyWebAuth(settings)
                    .get()
                    .build()
                probeClient.newCall(req).execute().use { resp ->
                    if (resp.code == 401) {
                        authEnabled = true
                        authError = "管理后台已启用密码，请在设置中填写 Web 管理密码"
                    } else if (resp.isSuccessful) {
                        val body = resp.body?.string().orEmpty()
                        val obj = JSONObject(body)
                        signerReady = obj.optBoolean("signer_ready", false)
                        signerRunning = obj.optBoolean("signer_running", false)
                        authEnabled = obj.optBoolean("auth_enabled", false)
                        yamlContent = obj.optCleanString("yaml_content").takeIf { it.isNotBlank() }
                    }
                }
            }

            // 2.5 Check /config/defaults & merge with yaml_content so quota tables sync with Web Admin
            var defaultsJson: JSONObject? = null
            if (authError == null) {
                runCatching {
                    val req = Request.Builder()
                        .url("$base/config/defaults")
                        .applyWebAuth(settings)
                        .header("Accept", "application/json")
                        .get()
                        .build()
                    probeClient.newCall(req).execute().use { resp ->
                        if (resp.isSuccessful) {
                            defaultsJson = JSONObject(resp.body?.string().orEmpty())
                        }
                    }
                }
            }
            val quotaPolicy: QuotaPolicySnapshot = QuotaPolicyResolver.fromConfigSources(
                defaultsJson = defaultsJson,
                yamlContent = yamlContent
            )

            // 3. Check /api/accounts, /api/accounts/active, /rotation
            val rawAccounts = mutableListOf<AccountSummary>()
            runCatching {
                val req = Request.Builder()
                    .url("$base/api/accounts")
                    .applyWebAuth(settings)
                    .header("Accept", "application/json")
                    .get()
                    .build()
                probeClient.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val arr = JSONArray(resp.body?.string().orEmpty())
                        for (i in 0 until arr.length()) {
                            val item = arr.optJSONObject(i) ?: continue
                            val rawTier = listOf(
                                item.optCleanString("tier"),
                                item.optCleanString("plan"),
                                item.optCleanString("subscription_tier"),
                                item.optCleanString("quota_tier")
                            ).firstOrNull { it.isNotBlank() } ?: "Free"
                            rawAccounts.add(
                                AccountSummary(
                                    id = item.optCleanString("id"),
                                    name = item.optCleanString("name").ifBlank { "Google Account" },
                                    email = item.optCleanString("email").takeIf { it.isNotBlank() },
                                    authUser = item.optCleanString("auth_user").ifBlank { "0" },
                                    tier = rawTier,
                                    enabled = item.optBoolean("enabled", true),
                                    group = item.optCleanString("group").ifBlank { "default" },
                                    lastUsed = item.optCleanString("last_used").takeIf { it.isNotBlank() }
                                )
                            )
                        }
                    }
                }
            }

            var activeAccountId: String? = null
            runCatching {
                val req = Request.Builder()
                    .url("$base/api/accounts/active")
                    .applyWebAuth(settings)
                    .header("Accept", "application/json")
                    .get()
                    .build()
                probeClient.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val obj = JSONObject(resp.body?.string().orEmpty())
                        activeAccountId = obj.optCleanString("id").takeIf { it.isNotBlank() }
                    }
                }
            }

            var rotationEnabled = false
            val rotationByAccount = mutableMapOf<String, JSONObject>()
            runCatching {
                val req = Request.Builder()
                    .url("$base/rotation")
                    .applyWebAuth(settings)
                    .header("Accept", "application/json")
                    .get()
                    .build()
                probeClient.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val obj = JSONObject(resp.body?.string().orEmpty())
                        rotationEnabled = obj.optBoolean("enabled", false)
                        val accObj = obj.optJSONObject("accounts")
                        if (accObj != null) {
                            val keys = accObj.keys()
                            while (keys.hasNext()) {
                                val k = keys.next()
                                accObj.optJSONObject(k)?.let { rotationByAccount[k] = it }
                            }
                        }
                    }
                }
            }

            val accounts = rawAccounts.map { acc ->
                val rot = rotationByAccount[acc.id] ?: return@map acc
                val todayModels = mutableMapOf<String, ModelDailyQuotaDetail>()
                val todayObj = rot.optJSONObject("today_models")
                if (todayObj != null) {
                    val mKeys = todayObj.keys()
                    while (mKeys.hasNext()) {
                        val rawModel = mKeys.next()
                        val mObj = todayObj.optJSONObject(rawModel) ?: continue
                        val cleanModel = rawModel.removePrefix("models/").lowercase()
                        val tokenQuota = if (mObj.isNull("configured_token_quota")) {
                            null
                        } else {
                            mObj.optLong("configured_token_quota", 0L).takeIf { it > 0L }
                        }
                        todayModels[cleanModel] = ModelDailyQuotaDetail(
                            modelId = cleanModel,
                            requests = mObj.optInt("requests", 0),
                            success = mObj.optInt("success", 0),
                            rateLimited = mObj.optInt("rate_limited", 0),
                            errors = mObj.optInt("errors", 0),
                            totalTokens = mObj.optLong("total_tokens", 0L),
                            reasoningTokens = mObj.optLong("reasoning_tokens", 0L),
                            cachedTokens = mObj.optLong("cached_tokens", 0L),
                            configuredQuota = mObj.optInt("configured_quota", 20).coerceAtLeast(1),
                            configuredTokenQuota = tokenQuota,
                            quotaUsedPercent = mObj.optDouble("quota_used_percent", 0.0),
                            tokenQuotaUsedPercent = mObj.optDouble("token_quota_used_percent", 0.0),
                            cooldownRemainingSec = mObj.optInt("cooldown_remaining", 0),
                            dripMode = mObj.optBoolean("drip_mode", false),
                            isAvailable = mObj.optBoolean("is_available", true)
                        )
                    }
                }

                val modelCooldowns = mutableMapOf<String, Int>()
                val cdObj = rot.optJSONObject("model_cooldowns")
                if (cdObj != null) {
                    val cdKeys = cdObj.keys()
                    while (cdKeys.hasNext()) {
                        val mk = cdKeys.next()
                        val sec = cdObj.optInt(mk, 0)
                        if (sec > 0) modelCooldowns[mk.removePrefix("models/").lowercase()] = sec
                    }
                }

                val todayReqs = if (rot.has("today_total_requests")) {
                    rot.optInt("today_total_requests", 0)
                } else {
                    todayModels.values.sumOf { it.requests }
                }
                val todayToks = if (rot.has("today_total_tokens")) {
                    rot.optLong("today_total_tokens", 0L)
                } else {
                    todayModels.values.sumOf { it.totalTokens }
                }

                acc.copy(
                    totalRequests = rot.optInt("requests", acc.totalRequests),
                    totalSuccess = rot.optInt("success", acc.totalSuccess),
                    totalRateLimited = rot.optInt("rate_limited", acc.totalRateLimited),
                    totalErrors = rot.optInt("errors", acc.totalErrors),
                    todayTotalRequests = todayReqs,
                    todayTotalTokens = todayToks,
                    lastUsed = rot.optCleanString("last_used").takeIf { it.isNotBlank() } ?: acc.lastUsed,
                    isAvailable = rot.optBoolean("is_available", acc.enabled),
                    sessionExpired = rot.optBoolean("session_expired", false),
                    cooldownRemainingSec = rot.optInt("cooldown_remaining", 0),
                    modelCooldowns = modelCooldowns,
                    todayModels = todayModels,
                    recentRequest = parseRecentRequest(acc.id, rot)
                )
            }

            // 3.5 Check /api-keys
            val apiKeys = mutableListOf<ApiKeySummary>()
            runCatching {
                val req = Request.Builder()
                    .url("$base/api-keys")
                    .applyWebAuth(settings)
                    .header("Accept", "application/json")
                    .get()
                    .build()
                probeClient.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val arr = JSONArray(resp.body?.string().orEmpty())
                        for (i in 0 until arr.length()) {
                            val item = arr.optJSONObject(i) ?: continue
                            val keyVal = item.optCleanString("key")
                            if (keyVal.isNotBlank()) {
                                apiKeys.add(
                                    ApiKeySummary(
                                        name = item.optCleanString("name").ifBlank { "API Key" },
                                        key = keyVal,
                                        createdAt = item.optCleanString("created_at").takeIf { it.isNotBlank() }
                                    )
                                )
                            }
                        }
                    }
                }
            }

            // 4. Check /v1beta/models
            val models = mutableListOf<String>()
            runCatching {
                val apiKey = apiKeys.firstOrNull()?.key
                    ?: settings.webPassword.takeIf { it.isNotBlank() }
                    ?: settings.apiTestKey
                val req = Request.Builder()
                    .url("$base/v1beta/models")
                    .header("x-goog-api-key", apiKey)
                    .get()
                    .build()
                probeClient.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val obj = JSONObject(resp.body?.string().orEmpty())
                        val arr = obj.optJSONArray("models")
                        if (arr != null) {
                            for (i in 0 until arr.length()) {
                                val m = arr.optJSONObject(i) ?: continue
                                val name = m.optCleanString("name").removePrefix("models/")
                                if (name.isNotBlank()) {
                                    models.add(name)
                                }
                            }
                        }
                    }
                }
            }

            ServiceStatus(
                online = true,
                health = ProxyHealthState.ONLINE,
                checking = false,
                signerReady = signerReady,
                signerRunning = signerRunning,
                authEnabled = authEnabled,
                accounts = accounts,
                activeAccountId = activeAccountId,
                rotationEnabled = rotationEnabled,
                quotaPolicy = quotaPolicy,
                apiKeys = apiKeys,
                models = models,
                lastError = authError,
                lastCheckedAt = now
            )
        }

    suspend fun probeAndImportCookies(
        settings: ProxySettings,
        rawCookies: String,
        namePrefix: String? = null
    ): ImportResult = withContext(Dispatchers.IO) {
        val cleaned = rawCookies.trim()
        if (cleaned.isEmpty()) {
            return@withContext ImportResult(false, "请先粘贴或提取 Cookie 内容")
        }

        val targetUrl = "${settings.localBaseUrl}/api/accounts/probe-import"
        if (!isLoopbackUrl(targetUrl)) {
            return@withContext ImportResult(false, "导入失败。请检查反代服务后重试。")
        }

        val payload = JSONObject().apply {
            put("cookies", cleaned)
            if (!namePrefix.isNullOrBlank()) {
                put("name_prefix", namePrefix.trim())
            }
        }

        val req = Request.Builder()
            .url(targetUrl)
            .applyWebAuth(settings)
            .header("Accept", "application/json")
            .post(payload.toString().toRequestBody(jsonMediaType))
            .build()

        return@withContext try {
            loopbackImportClient.newCall(req).execute().use { resp ->
                if (resp.isRedirect) {
                    return@withContext ImportResult(false, "导入失败。请检查反代服务后重试。")
                }
                val body = resp.body?.string().orEmpty()
                if (resp.isSuccessful) {
                    // 服务端 200 但返回非 JSON 时，不能当成「连不上服务」
                    val obj = runCatching { JSONObject(body) }.getOrNull()
                        ?: return@withContext ImportResult(
                            false,
                            "反代返回的不是 JSON（HTTP ${resp.code}）"
                        )
                    val count = obj.optInt("imported_count", 0)
                    ImportResult(
                        success = true,
                        message = "探活成功！已自动识别并导入 $count 个 Google 账号",
                        importedCount = count
                    )
                } else {
                    val detail = sanitizeImportErrorDetail(extractErrorMessage(body, resp.code))
                    ImportResult(false, "自动探活导入失败：$detail")
                }
            }
        } catch (e: Exception) {
            ImportResult(false, "反代服务未运行。请启动服务后再导入。")
        }
    }

    suspend fun importCookiesDirect(
        settings: ProxySettings,
        rawCookies: String,
        name: String? = null
    ): ImportResult = withContext(Dispatchers.IO) {
        val cleaned = rawCookies.trim()
        if (cleaned.isEmpty()) {
            return@withContext ImportResult(false, "尚未取得可导入的账号会话。请确认已登录 AI Studio。")
        }

        val targetUrl = "${settings.localBaseUrl}/api/accounts/import-cookies"
        if (!isLoopbackUrl(targetUrl)) {
            return@withContext ImportResult(false, "导入失败。请检查反代服务后重试。")
        }

        val payload = JSONObject().apply {
            put("cookies", cleaned)
            if (!name.isNullOrBlank()) {
                put("name", name.trim())
            }
        }

        val req = Request.Builder()
            .url(targetUrl)
            .applyWebAuth(settings)
            .header("Accept", "application/json")
            .post(payload.toString().toRequestBody(jsonMediaType))
            .build()

        return@withContext try {
            loopbackImportClient.newCall(req).execute().use { resp ->
                if (resp.isRedirect) {
                    return@withContext ImportResult(false, "导入失败。请检查反代服务后重试。")
                }
                val body = resp.body?.string().orEmpty()
                if (resp.isSuccessful) {
                    val obj = runCatching { JSONObject(body) }.getOrNull()
                    if (obj == null) {
                        return@withContext ImportResult(false, "导入失败。请检查反代服务后重试。")
                    }
                    ImportResult(
                        success = true,
                        message = "账号已导入本机反代。",
                        importedCount = 1
                    )
                } else {
                    val detail = sanitizeImportErrorDetail(extractErrorMessage(body, resp.code))
                    ImportResult(false, "导入失败。请检查反代服务后重试。（$detail）")
                }
            }
        } catch (e: Exception) {
            ImportResult(false, "反代服务未运行。请启动服务后再导入。")
        }
    }

    suspend fun createApiKey(
        settings: ProxySettings,
        name: String,
        customKey: String? = null
    ): Triple<Boolean, String, ApiKeySummary?> = withContext(Dispatchers.IO) {
        val payload = JSONObject().apply {
            put("name", name.trim().ifBlank { "App安全密钥" })
            if (!customKey.isNullOrBlank()) {
                put("key", customKey.trim())
            }
        }
        val req = Request.Builder()
            .url("${settings.localBaseUrl}/api-keys")
            .applyWebAuth(settings)
            .header("Accept", "application/json")
            .post(payload.toString().toRequestBody(jsonMediaType))
            .build()

        return@withContext try {
            actionClient.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (resp.isSuccessful) {
                    val obj = JSONObject(body)
                    val item = ApiKeySummary(
                        name = obj.optCleanString("name").ifBlank { "API Key" },
                        key = obj.optCleanString("key"),
                        createdAt = obj.optCleanString("created_at").takeIf { it.isNotBlank() }
                    )
                    Triple(true, "API 密钥已创建并生效", item)
                } else {
                    val detail = extractErrorMessage(body, resp.code)
                    Triple(false, "创建 API 密钥失败：$detail", null)
                }
            }
        } catch (e: Exception) {
            Triple(false, "无法连接本机服务：${e.message ?: "服务未启动"}", null)
        }
    }

    suspend fun deleteApiKey(
        settings: ProxySettings,
        key: String
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val encoded = android.net.Uri.encode(key, "/")
        val req = Request.Builder()
            .url("${settings.localBaseUrl}/api-keys/$encoded")
            .applyWebAuth(settings)
            .delete()
            .build()
        return@withContext try {
            actionClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    true to "已删除该 API 密钥"
                } else {
                    false to extractErrorMessage(resp.body?.string().orEmpty(), resp.code)
                }
            }
        } catch (e: Exception) {
            false to (e.message ?: "请求失败")
        }
    }

    suspend fun activateAccount(
        settings: ProxySettings,
        accountId: String
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val encoded = android.net.Uri.encode(accountId, "@._-")
        val req = Request.Builder()
            .url("${settings.localBaseUrl}/api/accounts/$encoded/activate")
            .applyWebAuth(settings)
            .post("".toRequestBody(jsonMediaType))
            .build()
        return@withContext try {
            actionClient.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (resp.isSuccessful) {
                    val obj = runCatching { JSONObject(body) }.getOrNull()
                    val label = obj?.optCleanString("email")?.takeIf { it.isNotBlank() }
                        ?: obj?.optCleanString("name")?.takeIf { it.isNotBlank() }
                        ?: accountId
                    true to "已激活账号：$label"
                } else {
                    false to extractErrorMessage(body, resp.code)
                }
            }
        } catch (e: Exception) {
            false to (e.message ?: "切换激活账号失败")
        }
    }

    suspend fun toggleAccount(
        settings: ProxySettings,
        accountId: String,
        enabled: Boolean? = null
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val encoded = android.net.Uri.encode(accountId, "@._-")
        val payload = JSONObject().apply {
            if (enabled != null) put("enabled", enabled)
        }
        val req = Request.Builder()
            .url("${settings.localBaseUrl}/api/accounts/$encoded/toggle")
            .applyWebAuth(settings)
            .post(payload.toString().toRequestBody(jsonMediaType))
            .build()
        return@withContext try {
            actionClient.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (resp.isSuccessful) {
                    val obj = runCatching { JSONObject(body) }.getOrNull()
                    val nowEnabled = obj?.optBoolean("enabled", enabled ?: true) ?: true
                    true to if (nowEnabled) "账号已启用" else "账号已停用"
                } else {
                    false to extractErrorMessage(body, resp.code)
                }
            }
        } catch (e: Exception) {
            false to (e.message ?: "切换账号状态失败")
        }
    }

    suspend fun detectAccountEmailAndTier(
        settings: ProxySettings,
        accountId: String
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val encoded = android.net.Uri.encode(accountId, "@._-")
        val req = Request.Builder()
            .url("${settings.localBaseUrl}/api/accounts/$encoded/detect-email")
            .applyWebAuth(settings)
            .post("".toRequestBody(jsonMediaType))
            .build()
        return@withContext try {
            actionClient.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (resp.isSuccessful) {
                    val obj = runCatching { JSONObject(body) }.getOrNull()
                    val email = obj?.optCleanString("email").orEmpty()
                    val tier = obj?.optCleanString("tier").orEmpty()
                    val detail = buildString {
                        if (email.isNotBlank()) append(email) else append("未识别到邮箱")
                        if (tier.isNotBlank()) append(" · 等级：$tier")
                    }
                    true to "探测完成：$detail"
                } else {
                    false to extractErrorMessage(body, resp.code)
                }
            }
        } catch (e: Exception) {
            false to (e.message ?: "探测失败")
        }
    }

    suspend fun forceNextAccount(settings: ProxySettings): Pair<Boolean, String> =
        withContext(Dispatchers.IO) {
            val req = Request.Builder()
                .url("${settings.localBaseUrl}/rotation/next")
                .applyWebAuth(settings)
                .post("".toRequestBody(jsonMediaType))
                .build()
            return@withContext try {
                actionClient.newCall(req).execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    if (resp.isSuccessful) {
                        val acc = runCatching { JSONObject(body).optJSONObject("account") }.getOrNull()
                        val label = acc?.optCleanString("email")?.takeIf { it.isNotBlank() }
                            ?: acc?.optCleanString("name")?.takeIf { it.isNotBlank() }
                            ?: "下一可用账号"
                        true to "已顺延切换至：$label"
                    } else {
                        false to extractErrorMessage(body, resp.code)
                    }
                }
            } catch (e: Exception) {
                false to (e.message ?: "切换下一账号失败")
            }
        }

    suspend fun deleteAccount(
        settings: ProxySettings,
        accountId: String
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val encoded = android.net.Uri.encode(accountId, "@._-")
        val req = Request.Builder()
            .url("${settings.localBaseUrl}/api/accounts/$encoded")
            .applyWebAuth(settings)
            .delete()
            .build()
        return@withContext try {
            actionClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    true to "已删除该账号"
                } else {
                    false to extractErrorMessage(resp.body?.string().orEmpty(), resp.code)
                }
            }
        } catch (e: Exception) {
            false to (e.message ?: "删除账号失败")
        }
    }

    private fun Request.Builder.applyWebAuth(settings: ProxySettings): Request.Builder {
        val pwd = settings.webPassword.trim()
        if (pwd.isNotEmpty()) {
            header("Authorization", "Bearer $pwd")
        }
        return this
    }

    private fun isLoopbackUrl(rawUrl: String): Boolean = runCatching {
        val uri = java.net.URI(rawUrl)
        val host = uri.host?.lowercase().orEmpty()
        uri.scheme == "http" &&
            (host == "127.0.0.1" || host == "localhost" || host == "::1") &&
            uri.port in 1024..65535 &&
            uri.rawUserInfo == null
    }.getOrDefault(false)

    private fun sanitizeImportErrorDetail(detail: String): String {
        val redacted = detail
            .replace(Regex("(?i)(SAPISID|HSID|SSID|APISID|SID|__Secure-[A-Za-z0-9_-]+)=[^;\\s,\"\\}]+"), "$1=[REDACTED]")
            .replace(Regex("(?i)\"value\"\\s*:\\s*\"[^\"]*\""), "\"value\":\"[REDACTED]\"")
            .replace(Regex("[\\r\\n]+"), " ")
            .trim()
        return redacted.take(160).ifBlank { "HTTP 错误" }
    }

    private fun extractErrorMessage(body: String, httpCode: Int): String {
        return try {
            val obj = JSONObject(body)
            val errObj = obj.optJSONObject("error")
            val errMsg = errObj?.optCleanString("message").orEmpty()
            val detail = obj.optCleanString("detail")
            when {
                errMsg.isNotBlank() -> "HTTP $httpCode - $errMsg"
                detail.isNotBlank() -> "HTTP $httpCode - $detail"
                else -> "HTTP $httpCode"
            }
        } catch (_: Exception) {
            "HTTP $httpCode"
        }
    }

    private fun parseRecentRequest(accountId: String, account: JSONObject): RecentRequest {
        if (accountId.isBlank()) return RecentRequest.Unavailable
        if (!account.has("last_request")) {
            return if (account.opt("name") is String && account.opt("enabled") is Boolean) {
                RecentRequest.Unsupported
            } else {
                RecentRequest.Unavailable
            }
        }
        if (account.isNull("last_request")) return RecentRequest.Empty
        val request = account.optJSONObject("last_request") ?: return RecentRequest.Unavailable
        val timestamp = request.opt("completed_at") as? String ?: return RecentRequest.Unavailable
        val match = utcRequestTimestamp.matchEntire(timestamp) ?: return RecentRequest.Unavailable
        val (seconds, fraction) = match.destructured
        val milliseconds = fraction.take(3).padEnd(3, '0')
        val completedAtMillis = try {
            LocalDateTime.parse("$seconds.$milliseconds").toInstant(ZoneOffset.UTC).toEpochMilli()
        } catch (_: DateTimeParseException) {
            return RecentRequest.Unavailable
        }
        val durationMillis = request.nonNegativeLong("duration_ms") ?: return RecentRequest.Unavailable
        val outcome = when (request.opt("status")) {
            "success" -> RecentRequest.Outcome.SUCCESS
            "failure" -> when (request.opt("error_type")) {
                "rate_limited" -> RecentRequest.Outcome.RATE_LIMITED
                "auth" -> RecentRequest.Outcome.AUTH
                "transport" -> RecentRequest.Outcome.TRANSPORT
                "cancelled" -> RecentRequest.Outcome.CANCELLED
                else -> RecentRequest.Outcome.OTHER
            }
            else -> return RecentRequest.Unavailable
        }
        return RecentRequest.Completed(
            completedAtMillis = completedAtMillis,
            durationMillis = durationMillis,
            outcome = outcome,
            inputTokens = request.nonNegativeLong("input_tokens"),
            outputTokens = request.nonNegativeLong("output_tokens"),
            cachedTokens = request.nonNegativeLong("cached_tokens")
        )
    }

    private fun JSONObject.nonNegativeLong(key: String): Long? = when (val value = opt(key)) {
        is Int -> value.toLong().takeIf { it >= 0L }
        is Long -> value.takeIf { it >= 0L }
        else -> null
    }

    private fun JSONObject.optCleanString(key: String): String {
        if (isNull(key)) return ""
        return optString(key, "").takeUnless { it == "null" } ?: ""
    }
}
