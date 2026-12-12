package org.telegram.max

import org.json.JSONObject

/** Per-socket admission: readiness and fallback share exactly one accept attempt. */
internal class MaxCallIncomingGate {
    private var socket: Any? = null
    private var attempted = false
    private var earlySdp: Pair<String, String>? = null
    fun remember(type: String, sdp: String) {
        if (type in setOf("offer", "answer") && sdp.isNotBlank()) earlySdp = type to sdp
    }
    fun takeDescription(): Pair<String, String>? = earlySdp.also { earlySdp = null }
    fun install(owner: Any) {
        if (socket !== owner) earlySdp = null
        socket = owner
        attempted = false
    }
    fun close(owner: Any) { if (socket === owner) { socket = null; earlySdp = null } }
    fun owns(owner: Any) = socket === owner
    fun admit(owner: Any, ready: Boolean): Boolean {
        if (!ready || !owns(owner) || attempted) return false
        attempted = true
        return true
    }

    companion object {
        fun updatedDevice(peer: JSONObject, previous: Int): Int {
            val raw = if (peer.has("deviceIdx")) peer.opt("deviceIdx")
                else peer.optJSONArray("responderDeviceIdxs")?.opt(0)
            return when (raw) {
                is Int -> raw.takeIf { it >= 0 } ?: previous
                is Long -> raw.takeIf { it in 0..Int.MAX_VALUE.toLong() }?.toInt() ?: previous
                else -> previous
            }
        }
        fun device(peer: JSONObject): Int =
            updatedDevice(peer, 0)
    }
}
