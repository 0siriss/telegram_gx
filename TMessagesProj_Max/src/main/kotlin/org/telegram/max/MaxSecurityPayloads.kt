package org.telegram.max

import org.json.JSONArray
import org.json.JSONObject

/** Форматы Komet two_factor_module.dart. Не сохранять/логировать результат. */
internal object MaxSecurityPayloads {
    fun commit(track: String, password: String?, hint: String?, changing: Boolean,
               withEmail: Boolean, remove: Boolean, emailOnly: Boolean): JSONObject {
        require(track.isNotBlank())
        require(!(remove && emailOnly))
        val payload = JSONObject().put("trackId", track)
        val capabilities = JSONArray()
        when {
            remove -> { capabilities.put(5); payload.put("remove2fa", true) }
            emailOnly -> capabilities.put(4)
            else -> {
                require(!password.isNullOrEmpty())
                capabilities.put(if (changing) 1 else 0)
                payload.put("password", password)
                if (hint != null) { capabilities.put(3); payload.put("hint", hint) }
                if (withEmail) capabilities.put(4)
            }
        }
        return payload.put("expectedCapabilities", capabilities)
    }
}
