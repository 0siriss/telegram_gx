package org.telegram.max

import java.net.URI

internal object MaxWebQrLink {
    fun parse(input: String): String? {
        val value = input.trim()
        if (value.length !in 1..4096 || value.any(Char::isISOControl)) return null
        val uri = runCatching { URI(value) }.getOrNull() ?: return null
        if (!uri.scheme.equals("https", ignoreCase = true) || uri.userInfo != null ||
            uri.port !in listOf(-1, 443) || uri.fragment != null ||
            uri.host?.lowercase() !in setOf("max.ru", "www.max.ru")) return null
        val path = uri.path.orEmpty().trimEnd('/')
        if (path != "/:auth" && !path.startsWith("/:auth/")) return null
        if (path == "/:auth" && uri.rawQuery.isNullOrBlank()) return null
        return value
    }
}
