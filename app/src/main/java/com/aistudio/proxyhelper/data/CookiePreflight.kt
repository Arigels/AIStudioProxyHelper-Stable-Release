package com.aistudio.proxyhelper.data

import org.json.JSONArray

object CookiePreflight {
    private val PASS_KEYS = setOf(
        "SID", "HSID", "SSID", "APISID", "SAPISID",
        "__Secure-1PSID", "__Secure-3PSID"
    )

    fun inspect(raw: String): Boolean {
        val cookies = runCatching { JSONArray(raw) }.getOrNull() ?: return false
        for (index in 0 until cookies.length()) {
            val cookie = cookies.optJSONObject(index) ?: continue
            val name = cookie.optString("name")
            val value = cookie.opt("value") as? String
            val domain = cookie.optString("domain").trimStart('.').lowercase()
            if (name in PASS_KEYS && !value.isNullOrBlank() &&
                (domain == "google.com" || domain.endsWith(".google.com"))
            ) return true
        }
        return false
    }
}
