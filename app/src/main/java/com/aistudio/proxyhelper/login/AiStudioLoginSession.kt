package com.aistudio.proxyhelper.login

import android.content.Context
import android.net.Uri
import java.io.File
import java.nio.file.Files
import java.util.Comparator
import java.util.UUID

/**
 * 全屏 AI Studio 登录会话配置与单次会话目录隔离。
 * 每次打开登录页创建独立临时 profile，关闭或下次启动时彻底清理，不保留登录态。
 */
object AiStudioLoginSession {

    const val HOME_URL = "https://aistudio.google.com/prompts/new_chat"
    const val EXTENSION_ID = "aistudio-login@proxyhelper.local"
    const val EXTENSION_LOCATION = "resource://android/assets/aistudio-login/"
    const val BRIDGE_APP = "aistudio_login_bridge"

    enum class LoginStep(val label: String) {
        GOOGLE_LOGIN("登录 Google"),
        ENTER_PLAYGROUND("进入 Playground"),
        IMPORT_ACCOUNT("导入账号")
    }

    /** 仅放行 Google 官方登录与 AI Studio 必需的最小可信 HTTPS 主机，不使用通配域名。 */
    private val ALLOWED_HOSTS = setOf(
        "aistudio.google.com",
        "accounts.google.com",
        "accounts.youtube.com",
        "myaccount.google.com",
        "gds.google.com",
        "consent.google.com",
        "policies.google.com",
        "support.google.com",
        "ogs.google.com",
        "makersuite.google.com",
        "www.google.com",
        "accounts.gstatic.com",
        "ssl.gstatic.com"
    )

    fun allowsNavigation(rawUrl: String): Boolean = runCatching {
        val uri = Uri.parse(rawUrl)
        val scheme = uri.scheme?.lowercase().orEmpty()
        val host = uri.host?.lowercase().orEmpty()
        val port = uri.port
        scheme == "https" &&
            (port == -1 || port == 443) &&
            uri.userInfo == null &&
            host in ALLOWED_HOSTS
    }.getOrDefault(false)

    fun isPlaygroundEligible(
        pageUrl: String,
        loaded: Boolean,
        secure: Boolean,
        secureHost: String
    ): Boolean {
        if (!loaded || !secure || secureHost != "aistudio.google.com") return false
        val uri = runCatching { Uri.parse(pageUrl) }.getOrNull() ?: return false
        val authUser = uri.getQueryParameter("authuser")
        return uri.scheme?.lowercase() == "https" &&
            uri.host?.lowercase() == "aistudio.google.com" &&
            uri.path.orEmpty().startsWith("/prompts/") &&
            (authUser == null || authUser == "0")
    }

    fun resolveStep(pageUrl: String, ready: Boolean): LoginStep {
        if (ready) return LoginStep.IMPORT_ACCOUNT
        val host = runCatching { Uri.parse(pageUrl).host?.lowercase().orEmpty() }.getOrDefault("")
        return if (host == "aistudio.google.com") {
            LoginStep.ENTER_PLAYGROUND
        } else {
            LoginStep.GOOGLE_LOGIN
        }
    }

    fun isGoogleRejectedUrl(pageUrl: String): Boolean {
        val uri = runCatching { Uri.parse(pageUrl) }.getOrNull() ?: return false
        val host = uri.host?.lowercase().orEmpty()
        if (host != "accounts.google.com") return false
        val path = uri.path.orEmpty()
        val error = uri.getQueryParameter("error").orEmpty()
        return path.contains("rejected", ignoreCase = true) ||
            error.equals("disallowed_useragent", ignoreCase = true)
    }

    private fun sessionsRoot(context: Context): File =
        File(context.noBackupFilesDir, "aistudio-login-sessions").apply { mkdirs() }

    fun createEphemeralProfileDir(context: Context): File {
        cleanupStaleProfiles(context)
        val root = sessionsRoot(context).canonicalFile
        val dir = File(root, UUID.randomUUID().toString()).canonicalFile
        require(dir.parentFile == root)
        val profile = File(dir, "profile")
        check(profile.isDirectory || profile.mkdirs()) { "Unable to create isolated profile directory" }
        return dir
    }

    fun deleteSessionDir(sessionDir: File?) {
        if (sessionDir == null || !sessionDir.exists()) return
        runCatching {
            val path = sessionDir.toPath()
            if (Files.isSymbolicLink(path)) {
                Files.deleteIfExists(path)
                return
            }
            Files.walk(path).use { stream ->
                stream.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
            }
        }
    }

    fun cleanupStaleProfiles(context: Context) {
        val root = File(context.noBackupFilesDir, "aistudio-login-sessions")
        if (!root.isDirectory) return
        root.listFiles()?.forEach { child ->
            deleteSessionDir(child)
        }
    }
}
