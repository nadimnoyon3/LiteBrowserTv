package com.lite.browser

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal object RequestPrivacy {
    fun sameOrigin(source: String, target: String): Boolean {
        val a = source.toHttpUrlOrNull() ?: return false
        val b = target.toHttpUrlOrNull() ?: return false
        return a.scheme == b.scheme && a.host == b.host && a.port == b.port
    }

    fun headers(source: String, target: String, input: Map<String, String>): Map<String, String> {
        val same = sameOrigin(source, target)
        val result = mutableMapOf<String, String>()
        for ((key, value) in input) when (key.lowercase()) {
            "authorization", "cookie", "proxy-authorization" -> if (same) result[key] = value
            "referer" -> {
                val ref = value.toHttpUrlOrNull() ?: continue
                if (ref.isHttps && !target.startsWith("https://", true)) continue
                val safe = ref.newBuilder().username("").password("").fragment(null)
                if (!sameOrigin(value, target)) safe.encodedPath("/").query(null)
                result[key] = safe.build().toString()
            }
            else -> result[key] = value
        }
        return result
    }
}
