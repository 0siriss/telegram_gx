package org.telegram.max

import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder
import java.util.Locale

internal class MaxWebAppLaunch(val url: String, val epoch: Long, val queryId: String?, val origin: String)

internal object MaxWebAppProtocol {
    const val OPEN_APP = 160

    /** Button URL is only metadata; only the launch RPC may supply the WebView URL. */
    fun startParam(button: MaxBotKeyboard.Button, chatId: Long): String? {
        require(button.type == "OPEN_APP" && (button.contactId ?: 0L) > 0L)
        val query = button.webApp?.let { URI.create(it).rawQuery }
        val fields = query.orEmpty().split('&').filter { it.isNotEmpty() }.map { item ->
            URLDecoder.decode(item.substringBefore('='), "UTF-8") to
                URLDecoder.decode(item.substringAfter('=', ""), "UTF-8")
        }
        require(fields.filter { it.first == "chat_id" }.all { it.second.toLongOrNull() == chatId })
        return (button.payload ?: fields.firstOrNull { it.first == "startapp" }?.second
            ?: fields.firstOrNull { it.first == "startApp" }?.second)?.takeIf { it.isNotBlank() }
    }

    fun payload(chatId: Long, botId: Long, startParam: String?): JSONObject {
        require(botId > 0L)
        return JSONObject().put("botId", botId).put("chatId", chatId).apply {
            if (!startParam.isNullOrBlank()) put("startParam", startParam)
        }
    }

    fun httpsOrigin(url: String): String? {
        if (url.any { it.isWhitespace() || it.isISOControl() || it == '\\' }) return null
        val uri = try { URI(url) } catch (_: Exception) { return null }
        val host = uri.host?.lowercase(Locale.ROOT) ?: return null
        if (!uri.scheme.equals("https", true) || uri.rawUserInfo != null || uri.port !in -1..65535 || uri.port == 0) return null
        val authority = host + if (uri.port > 0) ":${uri.port}" else ""
        if (!uri.rawAuthority.equals(authority, true)) return null
        return "https://" + host + if (uri.port > 0 && uri.port != 443) ":${uri.port}" else ""
    }

    fun parseLaunch(answer: JSONObject, epoch: Long): MaxWebAppLaunch {
        val url = answer.opt("url") as? String ?: throw IllegalStateException("MAX не вернул адрес приложения")
        val origin = httpsOrigin(url) ?: throw IllegalStateException("MAX вернул неподдерживаемый адрес приложения")
        val queryId = when (val value = answer.opt("query_id")) {
            is String, is Number -> value.toString().takeIf { it.isNotBlank() }
            else -> null
        }
        return MaxWebAppLaunch(url, epoch, queryId, origin)
    }
}
