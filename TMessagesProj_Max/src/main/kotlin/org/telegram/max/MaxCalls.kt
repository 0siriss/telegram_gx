package org.telegram.max

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.voip.VoIPService
import org.telegram.messenger.MaxSection
import java.util.UUID

/** Owns one call and all its resources on the main dispatcher. */
internal object MaxCalls : MaxClient.Listener {
    enum class Phase { RINGING, DIALING, CONNECTING, ACTIVE, RECONNECTING, ENDED, FAILED }

    data class RemoteVideoSlot(val mid: String?, val trackId: String)

    data class Snapshot(
        val id: String,
        val peerId: Long,
        val title: String,
        val video: Boolean,
        val phase: Phase,
        val microphone: Boolean = true,
        val camera: Boolean = false,
        val speaker: Boolean = false,
        val screenSharing: Boolean = false,
        val conference: Boolean = false,
        val participants: List<Long> = emptyList(),
        val participantExternalIds: Map<Long, Long> = emptyMap(),
        val videoSlots: List<RemoteVideoSlot> = emptyList(),
        val videoReady: Boolean = false,
        val organizer: Boolean = false,
        val creator: Boolean = false,
        val joinLink: String? = null,
        val problem: String? = null,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val state = MutableStateFlow<Snapshot?>(null)
    val current = state.asStateFlow()
    private val seenIncoming = linkedSetOf<String>()
    private var active: Session? = null

    private class Session(
        val id: String,
        val epoch: Long,
        val incoming: Boolean,
        val caller: Boolean,
    ) {
        var accepted = !incoming
        var config: MaxCallSignaling.Config? = null
        var signaling: MaxCallSignaling? = null
        var media: MaxCallMedia? = null
        var participant: Long? = null
        var peerDeviceIdx = 0
        var mediaReady = false
        val incomingGate = MaxCallIncomingGate()
        var participants = emptyList<Long>()
        var sfu = false
        var sfuSession: Any? = null
        var remoteIce = ArrayDeque<Triple<String?, Int, String>>()
        var job: Job? = null
        var timeout: Job? = null
        var ownerWatch: Job? = null
        val outgoing = Channel<suspend (MaxCallSignaling) -> Unit>(64)
        var initialConnection = false
        var mediaVersion = 0L
        var remoteOfferSsrcs = emptyList<String>()
        var pendingDescription: Pair<String, String>? = null
        val localIce = ArrayDeque<Triple<String?, Int, String>>()
        var sentDescription = false
        val videoTracks = linkedMapOf<Long, String>()
        var layoutSequence = 0
        var layoutRequest: Job? = null
        var endingReason: String? = null
    }

    init {
        MaxClient.addListener(this)
    }

    fun initialize() = Unit

    private val context get() = ApplicationLoader.applicationContext

    private fun permission(name: String): Boolean =
        context.checkSelfPermission(name) == PackageManager.PERMISSION_GRANTED

    private fun available(): Boolean =
        MaxClient.isLoggedIn && active == null && VoIPService.getSharedInstance() == null

    private fun valid(session: Session): Boolean =
        active === session && session.epoch == MaxClient.accountEpoch && MaxClient.isLoggedIn

    private fun update(session: Session, change: (Snapshot) -> Snapshot) {
        val previous = state.value ?: return
        if (previous.id == session.id && valid(session)) state.value = change(previous)
    }

    private fun begin(
        peerId: Long,
        title: String,
        video: Boolean,
        incoming: Boolean,
        caller: Boolean,
        conference: Boolean = false,
        organizer: Boolean = false,
        id: String = UUID.randomUUID().toString(),
    ): Session {
        val session = Session(id, MaxClient.accountEpoch, incoming, caller)
        active = session
        state.value = Snapshot(
            id, peerId, title, video, if (incoming) Phase.RINGING else Phase.DIALING,
            camera = video && caller && permission(Manifest.permission.CAMERA),
            speaker = video || conference, conference = conference, organizer = organizer,
            creator = organizer,
        )
        deadline(session, if (incoming) 45_000 else 60_000)
        if (!incoming && !startForeground(session)) return session
        session.ownerWatch = scope.launch {
            while (active === session) {
                delay(1_000)
                if (!valid(session) || VoIPService.getSharedInstance() != null) {
                    finish(session, "Звонок прерван", "HUNGUP")
                    break
                }
            }
        }
        return session
    }

    private fun deadline(session: Session, millis: Long) {
        session.timeout?.cancel()
        session.timeout = scope.launch {
            delay(millis)
            if (valid(session)) finish(session, "Звонок не подключился", "TIMEOUT")
        }
    }

    override fun onStateChanged() {
        scope.launch {
            active?.let { if (!valid(it)) finish(it, "Сеанс MAX завершён") }
        }
    }

    fun media(id: String): MaxCallMedia? = active?.takeIf { it.id == id }?.media

    fun startPersonal(peerId: Long, title: String, video: Boolean): String? {
        if (peerId <= 0L || !available() || !permission(Manifest.permission.RECORD_AUDIO)) return null
        val session = begin(peerId, title, video, incoming = false, caller = true)
        if (!valid(session)) return session.id
        MaxClient.startPersonalCall(peerId, video) { endpoint, _ -> scope.launch {
            if (!valid(session)) {
                if (endpoint != null && session.endingReason != null &&
                    session.epoch == MaxClient.accountEpoch && MaxClient.isLoggedIn) {
                    runCatching {
                        val config = MaxCallSignaling.Config.fromEndpoint(endpoint.endpoint, endpoint.callsUserId, endpoint.isVideo)
                        MaxCallSignaling.connect(config).use { it.hangup("CANCELED") }
                    }
                }
                return@launch
            }
            startEndpoint(session, endpoint)
        } }
        return session.id
    }

    fun startConference(title: String = "Конференция MAX"): String? {
        if (!available() || !permission(Manifest.permission.RECORD_AUDIO)) return null
        val session = begin(0L, title, video = false, incoming = false, caller = false,
            conference = true, organizer = true)
        if (!valid(session)) return session.id
        MaxClient.createCallConference { conference, _ -> scope.launch {
            if (!valid(session)) return@launch
            val link = conference?.joinLink
            if (link == null) {
                finish(session, "Не удалось создать конференцию")
                return@launch
            }
            update(session) { it.copy(title = conference.callName ?: title, joinLink = link) }
            join(session, link)
        } }
        return session.id
    }

    fun joinConference(link: String, title: String): String? {
        if (!available() || !permission(Manifest.permission.RECORD_AUDIO)) return null
        val session = begin(0L, title, video = false, incoming = false, caller = false, conference = true)
        if (!valid(session)) return session.id
        update(session) { it.copy(joinLink = link) }
        join(session, link)
        return session.id
    }

    private fun join(session: Session, link: String) {
        MaxClient.joinCallByLink(link, false) { endpoint, _ -> scope.launch {
            if (valid(session)) startEndpoint(session, endpoint)
        } }
    }

    private fun startEndpoint(session: Session, endpoint: MaxCallApi.Endpoint?) {
        val config = endpoint?.let {
            runCatching { MaxCallSignaling.Config.fromEndpoint(it.endpoint, it.callsUserId, it.isVideo) }.getOrNull()
        }
        if (config == null) finish(session, "Сервер не вернул параметры звонка")
        else {
            session.config = config
            connect(session)
        }
    }

    override fun onIncomingCall(call: MaxCallApi.IncomingCall) {
        val epoch = MaxClient.accountEpoch
        scope.launch {
            if (epoch != MaxClient.accountEpoch || !MaxClient.isLoggedIn) return@launch
            if (!seenIncoming.add("$epoch:${call.conversationId}")) return@launch
            if (seenIncoming.size > 64) seenIncoming.remove(seenIncoming.first())
            val config = runCatching { MaxCallSignaling.Config.fromVcp(call.vcp, call.conversationId) }
                .getOrNull() ?: return@launch
            if (!available()) {
                runCatching { MaxCallSignaling.connect(config).use { it.hangup("REJECTED") } }
                return@launch
            }
            val session = begin(call.callerId, MaxContacts.get(call.callerId)?.name ?: "Входящий звонок MAX",
                config.isVideo, incoming = true, caller = false)
            session.config = config
            state.value?.let(MaxCallNotifications::start)
            MaxSection.showCallFragment(MaxCallFragment(session.id))
        }
    }

    private fun connect(session: Session) {
        val config = session.config ?: return
        if (!valid(session) || session.job?.isActive == true) return
        session.job = scope.launch {
            for (attempt in 0..2) {
                if (!valid(session)) return@launch
                if (attempt > 0) {
                    update(session) { it.copy(phase = Phase.RECONNECTING) }
                    delay(attempt * 1200L)
                }
                var socket: MaxCallSignaling? = null
                var installed = false
                try {
                    val connected = MaxCallSignaling.connect(config)
                    socket = connected
                    if (!valid(session)) return@launch
                    session.signaling = connected
                    session.incomingGate.install(connected)
                    installed = true
                    coroutineScope {
                        val wake = launch {
                            if (!session.incoming) return@launch
                            delay(1200)
                            if (!valid(session) || session.signaling !== connected || session.initialConnection) return@launch
                            val snapshot = state.value ?: return@launch
                            try {
                                connected.changeMedia(snapshot.microphone, snapshot.camera, snapshot.screenSharing)
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                return@launch
                            }
                            delay(1200)
                            if (!valid(session) || session.signaling !== connected || session.initialConnection) return@launch
                            // Blind accept wakes signaling only. Wait for connection's real
                            // TURN configuration before constructing the media engine.
                            acceptOnce(session, connected, requireMedia = false)
                        }
                        val writer = launch {
                            for (command in session.outgoing) {
                                if (valid(session)) command(connected)
                            }
                        }
                        try {
                            connected.events.collect { event ->
                                if (valid(session)) onEvent(session, connected, event)
                            }
                        } finally {
                            wake.cancel()
                            writer.cancel()
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // Signaling errors can include credentials. Present a local status instead.
                } finally {
                    socket?.let(session.incomingGate::close)
                    if (!installed || session.signaling === socket) {
                        session.signaling = null
                        socket?.close()
                    }
                }
                if (!valid(session)) return@launch
                releaseMedia(session)
                while (session.outgoing.tryReceive().isSuccess) Unit
            }
            if (valid(session)) finish(session, "Соединение со звонком прервано")
        }
    }

    private fun acceptOnce(session: Session, socket: MaxCallSignaling, requireMedia: Boolean = true) {
        if (!valid(session) || session.signaling !== socket || (requireMedia && !session.mediaReady)) return
        val snapshot = state.value ?: return
        if (!session.incomingGate.admit(socket, !requireMedia || session.mediaReady)) return
        send(session) { current ->
            if (current === socket && session.signaling === socket && session.incomingGate.owns(socket)) {
                current.accept(snapshot.microphone, snapshot.camera)
            }
        }
    }

    private suspend fun onEvent(session: Session, socket: MaxCallSignaling, event: JSONObject) {
        when (event.optString("notification")) {
            "connection" -> {
                val config = session.config ?: return
                val connection = MaxCallSignaling.parseConnection(event, config.userId)
                session.participants = connection.participants
                session.participant = connection.peer
                val peers = event.optJSONObject("conversation")?.optJSONArray("participants")
                if (peers != null) for (index in 0 until peers.length()) {
                    val peer = peers.optJSONObject(index) ?: continue
                    if (peer.optLong("id") == session.participant) {
                        session.peerDeviceIdx = MaxCallIncomingGate.device(peer)
                    }
                }
                session.sfu = connection.topology == "SERVER"
                update(session) { it.copy(participants = connection.participants.filterNot { id -> id == config.userId }) }
                val participants = event.optJSONObject("conversation")?.optJSONArray("participants")
                if (participants != null) {
                    for (index in 0 until participants.length()) {
                        val participant = participants.optJSONObject(index) ?: continue
                        if (participant.optLong("id") == config.userId) applyRoles(session, participant.optJSONArray("roles"))
                        else collectParticipant(session, participant.optLong("id"), participant)
                    }
                }
                if (session.initialConnection && session.media != null) return
                session.initialConnection = true
                ensureMedia(session, connection.iceServers.ifEmpty { config.iceServers })
                if (!valid(session)) return
                if (session.mediaReady) acceptOnce(session, socket)
                if (session.sfu) allocateConsumer(session)
                else if (session.caller || state.value?.conference == true) session.media?.createOffer()
                if (!session.caller || session.sfu) update(session) { it.copy(phase = Phase.CONNECTING) }
            }
            "accepted-call" -> if (state.value?.phase == Phase.DIALING) {
                update(session) { it.copy(phase = Phase.CONNECTING) }
            }
            "registered-peer", "participant-added", "participant-joined" -> {
                val participant = event.optJSONObject("participant") ?: event
                val id = participant.optLong("id", event.optLong("participantId"))
                if (id > 0L && id != session.config?.userId) {
                    session.participants = (session.participants + id).distinct()
                    if (session.participant == null) session.participant = id
                    if (session.participant == id) {
                        session.peerDeviceIdx = MaxCallIncomingGate.updatedDevice(participant, session.peerDeviceIdx)
                    }
                    collectParticipant(session, id, participant)
                    update(session) { it.copy(participants = session.participants.filterNot { id -> id == session.config?.userId }) }
                    flushLocal(session)
                }
            }
            "participant-left", "participant-removed" -> {
                val id = event.optJSONObject("participant")?.optLong("id") ?: event.optLong("participantId")
                session.participants = session.participants - id
                session.videoTracks.remove(id)
                update(session) {
                    it.copy(participants = it.participants - id, participantExternalIds = it.participantExternalIds - id)
                }
                publishLayout(session)
            }
            "media-settings-changed" -> {
                val id = event.optString("participantId").removePrefix("u").substringBefore(':').toLongOrNull() ?: return
                if (session.participant == id) {
                    session.peerDeviceIdx = MaxCallIncomingGate.updatedDevice(event, session.peerDeviceIdx)
                }
                collectParticipant(session, id, event)
                publishLayout(session)
            }
            "transmitted-data" -> onTransmitted(session, event)
            "topology-changed" -> if (event.optString("topology") == "SERVER" && !session.sfu) {
                releaseMedia(session)
                session.sfu = true
                ensureMedia(session, session.config?.iceServers.orEmpty())
                allocateConsumer(session)
            }
            "producer-updated" -> if (session.sfu) onProducer(session, event)
            "roles-changed" -> {
                val id = event.optString("participantId").removePrefix("u").substringBefore(':').toLongOrNull()
                if (id == session.config?.userId) applyRoles(session, event.optJSONArray("roles"))
            }
            "hungup", "closed-conversation" -> finish(session)
            "switch-micro", "mute-participant", "force-media-settings-change" -> {
                val target = event.optString("participantId")
                if (target == "u${session.config?.userId}:d0" && event.optBoolean("muteTarget")) {
                    session.media?.setMicrophoneEnabled(false)
                    update(session) { it.copy(microphone = false) }
                    publishMedia(session)
                }
            }
        }
    }

    private fun applyRoles(session: Session, roles: JSONArray?) {
        if (roles == null) return
        val names = (0 until roles.length()).map(roles::optString).toSet()
        val creator = "CREATOR" in names
        update(session) { it.copy(creator = creator, organizer = creator || "ADMIN" in names) }
    }

    private fun onTransmitted(session: Session, event: JSONObject) {
        val data = event.optJSONObject("data") ?: return
        data.optJSONObject("sdp")?.let {
            val sdp = it.optString("sdp").takeIf { value -> value.isNotBlank() } ?: return
            when (it.optString("type")) {
                "offer", "answer" -> {
                    if (session.media == null) session.incomingGate.remember(it.optString("type"), sdp)
                    else if (it.optString("type") == "offer") session.media?.createAnswer(sdp)
                    else session.media?.setRemoteAnswer(sdp)
                }
            }
        }
        data.optJSONObject("candidate")?.let {
            val candidate = it.optString("candidate").takeIf { value -> value.isNotBlank() } ?: return
            val mid = it.optString("sdpMid").takeIf(String::isNotBlank)
            val line = it.optInt("sdpMLineIndex", 0)
            val engine = session.media
            if (engine != null) engine.addRemoteCandidate(mid, line, candidate)
            else if (session.remoteIce.size < 96) session.remoteIce.addLast(Triple(mid, line, candidate))
        }
    }

    private fun ensureMedia(session: Session, ice: List<MaxCallSignaling.IceServer>) {
        if (session.media != null) return
        val snapshot = state.value ?: return
        val version = ++session.mediaVersion
        val listener = object : MaxCallMedia.Listener {
            private fun dispatch(action: () -> Unit) {
                scope.launch { if (valid(session) && version == session.mediaVersion) action() }
            }
            override fun onReady() = dispatch {
                session.mediaReady = true
                session.signaling?.let { acceptOnce(session, it) }
            }
            override fun onLocalDescription(type: String, sdp: String) = dispatch {
                if (session.sfu && type == "answer") sendSfuAnswer(session, sdp)
                else {
                    session.pendingDescription = type to sdp
                    flushLocal(session)
                }
            }
            override fun onLocalCandidate(mid: String?, lineIndex: Int, candidate: String) = dispatch {
                if (session.sfu || session.localIce.size >= 96) return@dispatch
                session.localIce.addLast(Triple(mid, lineIndex, candidate))
                flushLocal(session)
            }
            override fun onIceState(state: String) = dispatch {
                when (state) {
                    "CONNECTED", "COMPLETED" -> {
                        session.timeout?.cancel()
                        update(session) { it.copy(phase = Phase.ACTIVE) }
                        publishMedia(session)
                        publishLayout(session)
                    }
                    "DISCONNECTED" -> {
                        update(session) { it.copy(phase = Phase.RECONNECTING) }
                        deadline(session, 20_000)
                    }
                    "FAILED" -> {
                        update(session) { it.copy(phase = Phase.RECONNECTING) }
                        if (session.sfu) send(session) { it.sendCommand("request-realloc", JSONObject()) }
                        else if (session.caller) {
                            session.media?.restartIce()
                            session.media?.createOffer()
                        }
                        deadline(session, 20_000)
                    }
                }
            }
            override fun onRemoteVideoTrack(mid: String?, trackId: String, track: org.webrtc.VideoTrack) = dispatch {
                update(session) {
                    val slot = RemoteVideoSlot(mid, trackId)
                    val slots = it.videoSlots.filterNot { previous -> previous.mid == mid } + slot
                    it.copy(videoSlots = slots.takeLast(if (it.conference) MaxCallSfuLayout.MAX_SLOTS else 1))
                }
            }
            override fun onRemoteVideoTrackRemoved(mid: String?) = dispatch {
                update(session) { it.copy(videoSlots = it.videoSlots.filterNot { slot -> slot.mid == mid }) }
            }
            override fun onVideoReady() = dispatch { update(session) { it.copy(videoReady = true) } }
            override fun onRenegotiationNeeded() = dispatch {
                if (session.sfu) send(session) { it.sendCommand("request-realloc", JSONObject()) }
                else session.media?.createOffer()
            }
            override fun onFailure(error: String) = dispatch { finish(session, error) }
        }
        val servers = ice.mapNotNull { item ->
            val usable = item.urls.filter {
                it.startsWith("stun:") || it.startsWith("stuns:") || it.startsWith("turn:") || it.startsWith("turns:")
            }
            if (usable.isEmpty()) null else MaxCallMedia.IceServer(usable,
                item.username.orEmpty(), item.credential.orEmpty())
        }
        val media = MaxCallMedia(context, servers, snapshot.video || snapshot.camera || session.sfu, listener,
            cameraInitiallyEnabled = snapshot.camera)
        if (!valid(session)) { media.close(); return }
        session.media = media
        session.incomingGate.takeDescription()?.let { (type, sdp) ->
            if (type == "offer") media.createAnswer(sdp) else media.setRemoteAnswer(sdp)
        }
        media.setMicrophoneEnabled(snapshot.microphone)
        media.setSpeakerEnabled(snapshot.speaker)
        while (session.remoteIce.isNotEmpty()) {
            val (mid, line, candidate) = session.remoteIce.removeFirst()
            media.addRemoteCandidate(mid, line, candidate)
        }
    }

    private fun flushLocal(session: Session) {
        val peer = session.participant ?: return
        val deviceIdx = session.peerDeviceIdx
        session.pendingDescription?.let { (type, sdp) ->
            session.pendingDescription = null
            send(session) { it.transmitSdp(peer, type, sdp, deviceIdx) }
            session.sentDescription = true
        }
        if (!session.sentDescription) return
        while (session.localIce.isNotEmpty()) {
            val (mid, line, candidate) = session.localIce.removeFirst()
            send(session) { it.transmitCandidate(peer, candidate, mid.orEmpty(), line.toLong(), deviceIdx) }
        }
    }

    private fun releaseMedia(session: Session) {
        session.mediaReady = false
        session.incomingGate.takeDescription()
        session.peerDeviceIdx = 0
        session.mediaVersion++
        runCatching { session.media?.close() }
        session.media = null
        session.remoteIce.clear()
        session.localIce.clear()
        session.pendingDescription = null
        session.sentDescription = false
        session.initialConnection = false
        session.sfuSession = null
        session.layoutRequest?.cancel()
        update(session) { it.copy(screenSharing = false, videoSlots = emptyList(), videoReady = false) }
    }

    private fun allocateConsumer(session: Session) {
        session.media?.createSfuDataChannels()
        val capabilities = JSONObject().put("unifiedPlan", true).put("singleSession", true)
            .put("audioMix", true).put("consumerUpdate", true).put("videoTracksCount", MaxCallSfuLayout.MAX_SLOTS)
            .put("maxH264Decoders", MaxCallSfuLayout.MAX_SLOTS).put("producerNotificationDataChannelVersion", 7)
            .put("producerCommandDataChannelVersion", 2)
        send(session) { it.sendCommand("allocate-consumer", JSONObject().put("capabilities", capabilities)) }
    }

    private fun collectTrack(session: Session, participantId: Long, settings: JSONObject?) {
        if (settings == null || participantId <= 0L || participantId == session.config?.userId) return
        when {
            settings.optBoolean("isScreenSharingEnabled") -> session.videoTracks[participantId] = "u$participantId:sSCREEN"
            settings.optBoolean("isVideoEnabled") -> session.videoTracks[participantId] = "u$participantId:sCAMERA"
            else -> session.videoTracks.remove(participantId)
        }
    }

    private fun collectParticipant(session: Session, id: Long, participant: JSONObject) {
        collectTrack(session, id, participant.optJSONObject("mediaSettings"))
        if (id <= 0L || id == session.config?.userId) return
        val externalId = participant.optJSONObject("externalId")?.optString("id")?.toLongOrNull() ?: return
        if (externalId > 0L) update(session) { it.copy(participantExternalIds = it.participantExternalIds + (id to externalId)) }
    }

    private fun publishLayout(session: Session) {
        if (!session.sfu) return
        val media = session.media ?: return
        val tracks = session.videoTracks.values.sortedBy { !it.endsWith(":sSCREEN") }.take(MaxCallSfuLayout.MAX_SLOTS)
        val payload = MaxCallSfuLayout.encode(++session.layoutSequence, tracks)
        session.layoutRequest?.cancel()
        session.layoutRequest = scope.launch {
            for (attempt in 0..5) {
                if (!valid(session) || session.media !== media) break
                val sent = kotlinx.coroutines.CompletableDeferred<Boolean>()
                media.sendSfuLayout(payload) { sent.complete(it) }
                if (withTimeoutOrNull(1_000) { sent.await() } == true) break
                delay(400)
            }
        }
    }

    private fun onProducer(session: Session, event: JSONObject) {
        val nextId = event.opt("sessionId")?.takeUnless { it === JSONObject.NULL }
        if (nextId != null && session.sfuSession != null && session.sfuSession != nextId) {
            releaseMedia(session)
            ensureMedia(session, session.config?.iceServers.orEmpty())
            session.media?.createSfuDataChannels()
        }
        session.sfuSession = nextId ?: session.sfuSession
        val raw = event.opt("description")
        val sdp = when (raw) {
            is JSONObject -> raw.optString("sdp", raw.optString("description"))
            is String -> raw
            else -> ""
        }
        if (sdp.isBlank()) return
        session.remoteOfferSsrcs = Regex("^a=ssrc:(\\d+)", RegexOption.MULTILINE).findAll(sdp)
            .map { it.groupValues[1] }.distinct().toList()
        session.media?.createAnswer(sdp)
    }

    private fun sendSfuAnswer(session: Session, answer: String) {
        val media = session.media ?: return
        val serverSession = session.sfuSession
        val ssrcs = session.remoteOfferSsrcs
        scope.launch {
            withTimeoutOrNull(4_000) {
                while (valid(session) && session.media === media && !media.iceGatheringComplete()) delay(100)
            }
            if (!valid(session) || session.media !== media || serverSession != session.sfuSession) return@launch
            val sdp = media.localDescription() ?: answer
            val participantId = session.config?.userId ?: return@launch
            val labeled = MaxCallSfuLayout.labelOutgoingVideo(sdp, participantId, state.value?.screenSharing == true)
            val payload = JSONObject().put("description", labeled)
            if (ssrcs.isNotEmpty()) payload.put("ssrcs", JSONArray(ssrcs))
            if (serverSession != null) payload.put("sessionId", serverSession)
            send(session) { it.sendCommand("accept-producer", payload) }
        }
    }

    fun participantCommand(id: String, command: String, participantId: Long = 0) {
        val session = active?.takeIf { it.id == id && valid(it) } ?: return
        val snapshot = state.value?.takeIf { it.conference && it.phase == Phase.ACTIVE } ?: return
        val participant = "u$participantId:d0"
        val payload = when (command) {
            "raise-hand", "lower-hand" -> JSONObject().put("participantState",
                JSONObject().put("state", JSONObject().put("hand", if (command == "raise-hand") "1" else "0")))
            "switch-micro" -> JSONObject().put("eId", participant).put("muteTarget", true)
            "pin-participant", "remove-participant" -> JSONObject().put("participantId", participant)
            "enable-waiting-hall", "disable-waiting-hall" -> JSONObject().put("options",
                JSONObject().put("WAITING_HALL", command == "enable-waiting-hall"))
            "grant-admin", "revoke-admin" -> JSONObject().put("participantId", participant)
                .put("roles", JSONArray().put("ADMIN")).put("revoke", command == "revoke-admin")
            else -> return
        }
        val hand = command == "raise-hand" || command == "lower-hand"
        val waitingHall = command.endsWith("waiting-hall")
        val roles = command.endsWith("-admin")
        if (!hand && !snapshot.organizer) return
        if (!hand && !waitingHall && participantId !in snapshot.participants) return
        if (roles && !snapshot.creator) return
        val wireCommand = when {
            hand -> "change-participant-state"
            waitingHall -> "change-options"
            roles -> "grant-roles"
            else -> command
        }
        send(session) { it.sendCommand(wireCommand, payload) }
    }

    fun accept(id: String) {
        val session = active?.takeIf { it.id == id && valid(it) } ?: return
        if (session.accepted || !permission(Manifest.permission.RECORD_AUDIO)) return
        if (VoIPService.getSharedInstance() != null) {
            finish(session, "Завершите звонок Telegram", "REJECTED")
            return
        }
        if (!startForeground(session)) return
        session.accepted = true
        MaxCallNotifications.stop(id)
        update(session) { it.copy(phase = Phase.CONNECTING) }
        deadline(session, 35_000)
        connect(session)
    }

    fun end(id: String) {
        scope.launch {
            val session = active?.takeIf { it.id == id } ?: return@launch
            val reason = when {
                session.incoming && !session.accepted -> "REJECTED"
                session.caller && state.value?.phase == Phase.DIALING -> "CANCELED"
                else -> "HUNGUP"
            }
            finish(session, reason = reason)
        }
    }

    fun toggleMic(id: String) {
        val session = active?.takeIf { it.id == id && it.accepted && valid(it) } ?: return
        val enabled = state.value?.microphone != true
        if (enabled && !permission(Manifest.permission.RECORD_AUDIO)) return
        session.media?.setMicrophoneEnabled(enabled)
        update(session) { it.copy(microphone = enabled) }
        publishMedia(session)
    }

    fun toggleCamera(id: String) {
        val session = active?.takeIf { it.id == id && it.accepted && valid(it) } ?: return
        val enabled = state.value?.camera != true
        if (enabled && !permission(Manifest.permission.CAMERA)) return
        session.media?.setCameraEnabled(enabled)
        update(session) { it.copy(camera = enabled) }
        publishMedia(session)
    }

    fun toggleSpeaker(id: String) {
        val session = active?.takeIf { it.id == id && it.accepted && valid(it) } ?: return
        val enabled = state.value?.speaker != true
        session.media?.setSpeakerEnabled(enabled)
        update(session) { it.copy(speaker = enabled) }
    }

    fun switchCamera(id: String) {
        active?.takeIf { it.id == id && valid(it) }?.media?.switchCamera()
    }

    fun setScreenSharing(id: String, resultData: Intent?) {
        val session = active?.takeIf { it.id == id && valid(it) } ?: return
        val media = session.media ?: return
        val snapshot = state.value?.takeIf { it.phase == Phase.ACTIVE && it.conference } ?: return
        if (resultData == null) {
            media.stopScreenCapture()
            update(session) { it.copy(screenSharing = false) }
            publishMedia(session)
            if (session.sfu) send(session) { it.sendCommand("request-realloc", JSONObject()) }
        } else if (!snapshot.screenSharing) {
            media.startScreenCapture(resultData) {
                scope.launch {
                    if (valid(session) && session.media === media && state.value?.screenSharing == true) {
                        update(session) { it.copy(screenSharing = false) }
                        publishMedia(session)
                        if (session.sfu) send(session) { it.sendCommand("request-realloc", JSONObject()) }
                    }
                }
            }
            update(session) { it.copy(screenSharing = true) }
            publishMedia(session)
            if (session.sfu) send(session) { it.sendCommand("request-realloc", JSONObject()) }
        }
    }

    private fun publishMedia(session: Session) {
        val snapshot = state.value ?: return
        if (session.signaling == null) return
        send(session) { it.changeMedia(snapshot.microphone, snapshot.camera, snapshot.screenSharing) }
    }

    private fun startForeground(session: Session): Boolean = try {
        MaxCallForegroundService.start(context, session.id)
        true
    } catch (_: RuntimeException) {
        finish(session, "Android не разрешил запустить звонок", "REJECTED")
        false
    }

    private fun send(session: Session, command: suspend (MaxCallSignaling) -> Unit) {
        if (valid(session) && session.outgoing.trySend(command).isFailure) {
            finish(session, "Не удалось передать данные звонка")
        }
    }

    private fun finish(session: Session, error: String? = null, reason: String? = null) {
        if (active !== session) return
        session.endingReason = reason
        val canSignal = session.epoch == MaxClient.accountEpoch && MaxClient.isLoggedIn
        // Transfer ownership before cancellation: the connection job must not close
        // this socket before the terminal command has been sent.
        val socket = session.signaling
        socket?.let(session.incomingGate::close)
        val config = session.config
        session.signaling = null
        active = null
        session.timeout?.cancel()
        session.ownerWatch?.cancel()
        session.layoutRequest?.cancel()
        session.job?.cancel()
        session.outgoing.close()
        runCatching { session.media?.close() }
        session.media = null
        MaxCallNotifications.stop(session.id)
        runCatching { MaxCallForegroundService.stop(context, session.id) }
        scope.launch {
            try {
                if (reason != null && canSignal && session.epoch == MaxClient.accountEpoch) {
                    if (socket != null) socket.hangup(reason)
                    else if (config != null) MaxCallSignaling.connect(config).use { it.hangup(reason) }
                }
            } catch (_: Exception) {
                // The socket might have already closed. Local media is already released.
            } finally {
                socket?.close()
            }
        }
        state.value?.takeIf { it.id == session.id }?.let {
            state.value = it.copy(phase = if (error == null) Phase.ENDED else Phase.FAILED, problem = error)
        }
    }
}
