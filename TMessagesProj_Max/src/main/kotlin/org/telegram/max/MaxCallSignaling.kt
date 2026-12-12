package org.telegram.max

import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import ru.kolibri.Call
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONArray
import org.json.JSONObject

private const val CALL_USER_AGENT = "okhttp/4.12.0"
private const val CALL_DEFAULT_CAPABILITIES = "3c02f"
private const val CALL_DEFAULT_DEVICE = "Android/Unknown"
private const val CALL_APP_VERSION = "sdk-0.2.1.3"
private const val CALL_MAX_QUERY_LENGTH = 16_384

private fun String.isSafeCallEndpoint(): Boolean {
    if (isBlank() || length > CALL_MAX_QUERY_LENGTH * 2 || any { it.isISOControl() }) return false
    val uri = Uri.parse(this)
    return uri.scheme == "wss" && !uri.host.isNullOrBlank() &&
        uri.userInfo == null && uri.fragment == null &&
        (uri.encodedQuery?.length ?: 0) <= CALL_MAX_QUERY_LENGTH
}

/** Call signaling adapter over the app's native Kolibri ws2 transport. */
class MaxCallSignaling private constructor(
    val config: Config,
    private val call: Call,
    private val scope: CoroutineScope,
) : AutoCloseable {
    data class IceServer(
        val urls: List<String>,
        val username: String? = null,
        val credential: String? = null,
    )

    data class Config(
        val url: String,
        val userId: Long,
        val isVideo: Boolean,
        val iceServers: List<IceServer>,
    ) {
        init {
            require(userId > 0L)
            require(url.isSafeCallEndpoint())
        }

        companion object {
            fun fromVcp(
                vcp: String,
                conversationId: String,
                device: String = CALL_DEFAULT_DEVICE,
                osVersion: String = android.os.Build.VERSION.RELEASE ?: "34",
            ): Config {
                requireClientInfo(device, osVersion)
                val decoded = decodeVcp(vcp, conversationId)
                    ?: throw IllegalArgumentException("Параметры звонка некорректны")
                val ice = parseIceServers(decoded.optJSONArray("ice_servers"))
                return Config(
                    endpointFromVcp(decoded, conversationId, device, osVersion),
                    decoded.optLong("user_id"),
                    decoded.optBoolean("is_video"),
                    ice,
                )
            }

            fun fromEndpoint(
                endpoint: String,
                userId: Long,
                isVideo: Boolean = false,
                iceServers: List<IceServer> = emptyList(),
                device: String = CALL_DEFAULT_DEVICE,
                osVersion: String = android.os.Build.VERSION.RELEASE ?: "34",
            ): Config {
                requireClientInfo(device, osVersion)
                require(endpoint.isSafeCallEndpoint()) { "Некорректный адрес сигнального канала" }
                return Config(endpointFromServerEndpoint(endpoint, device, osVersion), userId, isVideo, iceServers)
            }

            private fun decodeVcp(vcp: String, conversationId: String): JSONObject? =
                Call.decodeVcp(vcp, conversationId)?.let(::JSONObject)

            private fun endpointFromVcp(
                params: JSONObject,
                conversationId: String,
                device: String,
                osVersion: String,
            ): String {
                val base = params.optString("ws_endpoint")
                val token = params.optString("token")
                val userId = params.optLong("user_id")
                require(base.isSafeCallEndpoint() && token.isNotBlank() && conversationId.isNotBlank()) {
                    "Параметры звонка неполные"
                }
                return Uri.parse(base).buildUpon().clearQuery()
                    .appendQueryParameter("userId", userId.toString())
                    .appendQueryParameter("entityType", "USER")
                    .appendQueryParameter("conversationId", conversationId)
                    .appendQueryParameter("token", token)
                    .appendQueryParameter("version", "5")
                    .appendQueryParameter("capabilities", CALL_DEFAULT_CAPABILITIES)
                    .appendQueryParameter("device", device)
                    .appendQueryParameter("platform", "ANDROID")
                    .appendQueryParameter("clientType", "ONE_ME")
                    .appendQueryParameter("appVersion", CALL_APP_VERSION)
                    .appendQueryParameter("osVersion", osVersion)
                    .build()
                    .toString()
            }

            private fun endpointFromServerEndpoint(endpoint: String, device: String, osVersion: String): String {
                val uri = Uri.parse(endpoint)
                require(endpoint.isSafeCallEndpoint())
                val builder = uri.buildUpon().clearQuery()
                uri.queryParameterNames.forEach { key ->
                    if (key !in CLIENT_QUERY_KEYS) {
                        uri.getQueryParameters(key).forEach { builder.appendQueryParameter(key, it) }
                    }
                }
                return builder
                    .appendQueryParameter("version", "5")
                    .appendQueryParameter("capabilities", CALL_DEFAULT_CAPABILITIES)
                    .appendQueryParameter("device", device)
                    .appendQueryParameter("platform", "ANDROID")
                    .appendQueryParameter("clientType", "ONE_ME")
                    .appendQueryParameter("appVersion", CALL_APP_VERSION)
                    .appendQueryParameter("osVersion", osVersion)
                    .appendQueryParameter("tgt", "start")
                    .build()
                    .toString()
            }

            internal fun parseIceServers(raw: JSONArray?): List<IceServer> {
                if (raw == null) return emptyList()
                return (0 until raw.length()).mapNotNull { index ->
                    val item = raw.optJSONObject(index) ?: return@mapNotNull null
                    val urls = item.optJSONArray("urls")?.let { values ->
                        (0 until values.length()).mapNotNull { values.optString(it).takeIf(String::isNotBlank) }
                    } ?: item.optString("urls").takeIf(String::isNotBlank)?.let(::listOf)
                    if (urls.isNullOrEmpty()) null else IceServer(
                        urls,
                        item.optString("username").takeIf(String::isNotBlank),
                        item.optString("credential").takeIf(String::isNotBlank),
                    )
                }
            }

            private fun requireClientInfo(device: String, osVersion: String) {
                require(device.isNotBlank() && device.length <= 128 && device.none { it.isISOControl() })
                require(osVersion.isNotBlank() && osVersion.length <= 64 && osVersion.none { it.isISOControl() })
            }
        }
    }

    data class ConnectionInfo(
        val topology: String?,
        val participants: List<Long>,
        val peer: Long?,
        val iceServers: List<IceServer>,
    )

    sealed interface RemoteData {
        data class Sdp(val type: String, val sdp: String) : RemoteData
        data class Candidate(
            val candidate: String,
            val sdpMid: String?,
            val sdpMlineIndex: Int?,
        ) : RemoteData
    }

    class CommandException(val command: String, cause: Throwable) : Exception(
        "Не удалось выполнить команду звонка «$command»",
        cause,
    )

    private val closed = AtomicBoolean(false)
    private val commandLock = Mutex()
    private val eventChannel = Channel<JSONObject>(capacity = 64)
    val events = eventChannel.receiveAsFlow()
    private val notificationJob: Job = scope.launch {
        try {
            call.notifications().collect { raw ->
                val event = try {
                    JSONObject(raw)
                } catch (_: Exception) {
                    return@collect
                }
                eventChannel.send(event)
            }
        } catch (_: CancellationException) {
            throw CancellationException("Сигнальный канал закрыт")
        } catch (_: Exception) {
            // Socket state is read from the native call below.
        } finally {
            eventChannel.close()
        }
    }

    suspend fun sendCommand(command: String, extra: JSONObject = JSONObject()): JSONObject {
        require(command.isNotBlank())
        return command(command) { call.sendCommand(command, extra.toString()) }
    }

    suspend fun transmitSdp(participantId: Long, type: String, sdp: String, deviceIdx: Int = 0): JSONObject {
        require(participantId > 0 && type in setOf("offer", "answer") && sdp.isNotBlank())
        return sendCommand(
            "transmit-data",
            JSONObject()
                .put("participantId", participantId)
                .put("participantType", "USER")
                .put("deviceIdx", deviceIdx)
                .put("data", JSONObject().put("sdp", JSONObject().put("type", type).put("sdp", sdp)))
                .put("capabilities", DEFAULT_CAPABILITIES),
        )
    }

    suspend fun transmitCandidate(
        participantId: Long,
        candidate: String,
        sdpMid: String,
        sdpMlineIndex: Long,
        deviceIdx: Int = 0,
    ): JSONObject {
        require(participantId > 0 && candidate.isNotBlank() && sdpMlineIndex >= 0)
        return sendCommand(
            "transmit-data",
            JSONObject()
                .put("participantId", participantId)
                .put("participantType", "USER")
                .put("deviceIdx", deviceIdx)
                .put(
                    "data",
                    JSONObject().put(
                        "candidate",
                        JSONObject()
                            .put("candidate", candidate)
                            .put("sdpMid", sdpMid)
                            .put("sdpMLineIndex", sdpMlineIndex),
                    ),
                ),
        )
    }

    suspend fun accept(
        isAudioEnabled: Boolean = true,
        isVideoEnabled: Boolean = config.isVideo,
        isScreenSharingEnabled: Boolean = false,
    ): JSONObject = sendCommand(
        "accept-call",
        JSONObject().put(
            "mediaSettings",
            JSONObject()
                .put("isAudioEnabled", isAudioEnabled)
                .put("isVideoEnabled", isVideoEnabled)
                .put("isScreenSharingEnabled", isScreenSharingEnabled)
                .put("isAnimojiEnabled", false),
        ),
    )

    suspend fun hangup(reason: String = "HUNGUP"): JSONObject {
        require(reason in HANGUP_REASONS)
        return command("hangup") { call.hangup(reason) }
    }

    suspend fun changeMedia(
        audio: Boolean,
        video: Boolean,
        screen: Boolean = false,
    ): JSONObject = command("change-media-settings") { call.changeMedia(audio, video, screen) }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        notificationJob.cancel()
        scope.cancel()
        // A cancelled poll can still be inside JNI. Keep the Tokio runtime alive until
        // the reader and any command have returned, including cancellation in flight.
        closeScope.launch {
            notificationJob.cancelAndJoin()
            commandLock.withLock { call.close() }
        }
    }

    private suspend fun command(name: String, operation: suspend () -> String): JSONObject = commandLock.withLock {
        check(!closed.get() && call.isConnected) { "Сигнальный канал закрыт" }
        try {
            JSONObject(operation())
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            throw CommandException(name, error)
        }
    }

    companion object {
        private val closeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val CLIENT_QUERY_KEYS = setOf(
            "version", "capabilities", "device", "platform", "clientType", "appVersion", "osVersion", "tgt",
        )
        const val DEFAULT_CAPABILITIES = CALL_DEFAULT_CAPABILITIES
        private val HANGUP_REASONS = setOf("HUNGUP", "REJECTED", "CANCELED", "BUSY", "TIMEOUT")

        suspend fun connect(config: Config): MaxCallSignaling {
            var opened: Call? = null
            try {
                withContext(Dispatchers.IO) { opened = Call.connectBlocking(config.url, CALL_USER_AGENT) }
            } catch (cancelled: CancellationException) {
                opened?.close()
                throw cancelled
            } catch (_: Exception) {
                opened?.close()
                throw IllegalStateException("Не удалось подключиться к каналу звонка")
            }
            val call = checkNotNull(opened)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            return try {
                MaxCallSignaling(config, call, scope)
            } catch (error: Exception) {
                scope.cancel()
                call.close()
                throw error
            }
        }

        fun parseConnection(notification: JSONObject, myUserId: Long? = null): ConnectionInfo {
            val parsed = JSONObject(Call.parseConnection(notification.toString(), myUserId))
            val participants = parsed.optJSONArray("participants")
            val ice = Config.parseIceServers(parsed.optJSONArray("ice_servers"))
            return ConnectionInfo(
                parsed.optString("topology").takeIf(String::isNotBlank),
                if (participants == null) emptyList() else (0 until participants.length())
                    .mapNotNull { participants.optLong(it, 0L).takeIf { id -> id > 0L } },
                parsed.optLong("peer", 0L).takeIf { it > 0L },
                ice,
            )
        }

        fun parseTransmittedData(notification: JSONObject): RemoteData? {
            val parsed = Call.parseTransmittedData(notification.toString())?.let(::JSONObject) ?: return null
            return when (parsed.optString("kind")) {
                "sdp" -> {
                    val type = parsed.optString("type")
                    val sdp = parsed.optString("sdp")
                    if (type !in setOf("offer", "answer") || sdp.isBlank()) null else RemoteData.Sdp(type, sdp)
                }
                "candidate" -> {
                    val candidate = parsed.optString("candidate")
                    if (candidate.isBlank()) null else RemoteData.Candidate(
                        candidate,
                        parsed.optString("sdp_mid").takeIf(String::isNotBlank),
                        parsed.optLong("sdp_mline_index", -1L).takeIf { it in 0..Int.MAX_VALUE }?.toInt(),
                    )
                }
                else -> null
            }
        }

    }
}
