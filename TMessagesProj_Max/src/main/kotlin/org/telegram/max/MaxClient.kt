package org.telegram.max

import android.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import org.telegram.messenger.MaxSection
import ru.kolibri.Auth
import ru.kolibri.Config
import ru.kolibri.Kolibri
import ru.kolibri.Session
import ru.kolibri.SessionState
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.IdentityHashMap
import java.util.concurrent.Executors

/**
 * Сессия MAX поверх ядра kolibri. Живёт отдельно от MTProto: свой сокет, свой токен,
 * своё состояние. Публичные методы не suspend — результат приходит в колбэк на потоке
 * ввода-вывода, UI сам перекладывает его в главный поток.
 *
 * Соединение устроено как у Komet (lib/backend/api.dart): автопереподключение ядра
 * выключено, на каждое соединение — новая сессия, сразу после рукопожатия вход по
 * токену, раз в несколько секунд проверка живости. С автопереподключением ядра сессия
 * после обрыва поднималась без входа, и сервер на любой запрос отвечал «Недопустимое
 * состояние сессии».
 */
object MaxClient {

    data class TextOutboxView(val records: List<MaxOutboxRecord>, val recoveryRequired: Boolean)

    /**
     * Параметры клиента сверены с Komet, который у пользователя работает. Пара «версия +
     * хеши отпечатка» должна быть согласованной: хеши dex и so меняются от версии к версии.
     * Когда сервер отвечает «Приложение устарело», брать свежую пару из Komet
     * (lib/core/storage/spoofing_service.dart и lib/core/protocol/chat_cache_fingerprint.dart),
     * а не поднимать версию отдельно — с чужими хешами код молча не приходит.
     */
    private val HOSTS = listOf("api2.oneme.ru", "api.oneme.ru")
    private const val APP_VERSION = "26.23.2"
    private const val BUILD_NUMBER = 6779L
    private val SIGNATURE_DIGEST = hex("1684414033eb263e2c615f8b7df5ed8793850a07656304997fbf07e9e21e1e93")
    private val DEX_DIGEST = hex("38cff46f392dc1734c308be011c2f0d8da152a390b41063dbb2c913e3032f4b3")
    private val SO_DIGEST = hex("634ecc42b246784d975f180b4fecf903df235cdf0476da47163a85630eb1a6a8")

    /** Случайный на каждый запуск процесса, как у официального клиента. */
    private val CLIENT_SESSION_ID = java.security.SecureRandom().nextInt(0x7FFFFFFF).toLong() + 1

    private fun hex(value: String): ByteArray =
        ByteArray(value.length / 2) { value.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    // Опкоды, сверены с Komet (lib/core/protocol/opcode_map.dart).
    private const val OP_CONTACTS_GET = 8
    private const val OP_AUTH_REQUEST = 17
    private const val OP_AUTH = 18
    private const val OP_LOGIN = 19
    private const val OP_AUTH_CONFIRM = 23
    private const val OP_CONTACT_INFO = 32
    private const val OP_CONTACT_PHOTOS = 39
    private const val OP_CHAT_MEDIA = 51
    private const val OP_CONTACT_PRESENCE = 35
    private const val OP_CONTACT_INFO_BY_PHONE = 46
    private const val OP_CHAT_INFO = 48
    private const val OP_CHATS_LIST = 53
    private const val OP_CHAT_SEARCH = 68
    private const val OP_AUTH_QR_APPROVE = 290
    private const val OP_PING = 1
    private const val OP_CHAT_SEARCH_COMMON_PARTICIPANTS = 198
    private const val OP_REMOVE_CONTACT_PHOTO = 43
    private const val OP_CHAT_HISTORY = 49
    private const val OP_CHAT_MARK = 50
    private const val OP_CHAT_MEMBERS = 59
    private const val OP_PUBLIC_SEARCH = 60
    private const val OP_MSG_SEND = 64
    private const val OP_MSG_TYPING = 65
    private const val OP_MSG_DELETE = 66
    private const val OP_MSG_EDIT = 67
    private const val OP_PHOTO_UPLOAD = 80
    private const val OP_VIDEO_UPLOAD = 82
    private const val OP_VIDEO_PLAY = 83
    private const val OP_FILE_UPLOAD = 87
    private const val OP_FILE_DOWNLOAD = 88
    private const val OP_AUTH_CHECK_PASSWORD = 115
    private const val OP_CHAT_UPDATE = 55
    private const val OP_PROFILE = 16
    private const val OP_CONFIG = 22
    private const val OP_CONTACT_UPDATE = 34
    private const val OP_CONTACT_LIST = 36
    private const val OP_CONTACT_ADD_BY_PHONE = 41
    private const val OP_CHAT_DELETE = 52
    private const val OP_CHAT_CLEAR = 54
    private const val OP_CHAT_JOIN = 57
    private const val OP_LINK_INFO = 89
    private const val OP_SESSIONS_INFO = 96
    private const val OP_SESSIONS_CLOSE = 97
    private const val OP_CHAT_LEAVE = 58
    private const val OP_MSG_SEARCH = 73
    private const val OP_CHAT_MEMBERS_UPDATE = 77
    private const val OP_CHAT_SUBSCRIBE = 75
    private const val OP_MSG_REACTION = 178
private const val OP_AUDIO_TRANSCRIPTION = 202
    private const val OP_STORIES_LIST = 208
    private const val OP_FOLDERS_GET = 272
    private const val OP_FOLDERS_GET_BY_ID = 273
    private const val OP_FOLDERS_UPDATE = 274
    private const val OP_FOLDERS_REORDER = 275
    private const val OP_FOLDERS_DELETE = 276
    private const val OP_SEND_VOTE = 304
    private const val OP_POLL_UPDATES = 306
    private const val OP_STORIES_GET_BY_OWNER = 210
    private const val OP_STORIES_MARK = 214
    private const val OP_STORIES_SEND = 215
    private const val OP_MSG_CANCEL_REACTION = 179
    private val reactionRequests = java.util.concurrent.ConcurrentHashMap<Pair<Long, Long>, Long>()
    private val reactionSequence = java.util.concurrent.atomic.AtomicLong()

    private const val PUSH_MESSAGE = 128
    private const val PUSH_TYPING = 129
    private const val PUSH_MARK = 130
    private const val PUSH_PRESENCE = 132
    private const val PUSH_MSG_DELETE = 142
    private const val PUSH_REACTIONS = 155
private const val PUSH_TRANSCRIPTION_RESULT = 293
    private const val PUSH_STORIES = 216

    @Volatile
    private var session: Session? = null

    /** Выполнен ли вход в текущей сессии. После переподключения — снова false. */
    @Volatile
    private var authorized = false

    /** Invalidates screen work even when the next login uses the same MAX account. */
    @Volatile
    var accountEpoch: Long = 0L
        private set

    private var callsSeed: Long = 0
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var pushJob: Job? = null
    private var livenessJob: Job? = null
    private val connectLock = Any()
    /** Short admission boundary: never hold across disk, JNI, or UI callbacks. */
    private val authAdmissionLock = Any()
    @Volatile private var authRetirementPending = false
    @Volatile private var authRuntimeInitialized = false
    @Volatile private var retiringNamespace: String? = null
    @Volatile private var retirementWorkerQueued = false
    private val retirementCallbacks = ArrayList<(Throwable?) -> Unit>()
    private var nextPhysicalGeneration = 1L
    @Volatile private var physicalGeneration = 0L
    @Volatile private var currentPendingAuth: PendingAuth? = null
    private data class TextQueueProof(val session: Session, val physicalGeneration: Long, val epoch: Long, val ticket: Long)
    @Volatile private var textQueueProof: TextQueueProof? = null
    private val textOutboxWorker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "max-text-outbox").apply { isDaemon = true }
    }
    private data class TextOutboxIdentity(val namespace: String, val accountId: Long, val epoch: Long)
    private val textOutboxLock = Any()
    @Volatile private var textOutboxIdentity: TextOutboxIdentity? = null
    @Volatile private var textOutboxRuntimeDirectory: File? = null
    @Volatile private var textOutboxRuntime: MaxOutboxRuntime? = null
    private val sessionPins = IdentityHashMap<Session, Int>()

    @Volatile
    var chats: List<MaxChat> = emptyList()
        private set

    /** Адресная книга MAX (опкод 8), по имени. */
    @Volatile
    var contacts: List<MaxContact> = emptyList()
        private set

    /** Открытый сейчас чат: входящие в него не увеличивают счётчик и не дают уведомлений. */
    @Volatile
    var openChatId: Long? = null

    /** Группы, из которых вышли в этом запуске: их открытая переписка закрывается сама. */
    val leftChats: MutableSet<Long> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** Кто и когда печатал: chatId -> (userId, время в мс). */
    private val typing = java.util.concurrent.ConcurrentHashMap<Long, Pair<Long, Long>>()

    /**
     * Последние ответы сервера как есть. Нужны на экране входа: когда код не приходит,
     * понять причину можно только по тому, что реально ответил сервер, а лог приложения
     * с телефона не достать.
     */
    @Volatile
    var diagnostics: String = ""
        private set

    /** Как нас видит сам сервер MAX: страна и признак VPN из рукопожатия. */
    @Volatile
    var serverLocation: String? = null
        private set

    @Volatile
    var serverSeesVpn: Boolean? = null
        private set

    private fun note(line: String) {
        diagnostics = if (diagnostics.isEmpty()) line else diagnostics + "\n" + line
        MaxLog.i(line)
    }

    // ---- слушатели ----

    private val listeners = mutableListOf<Listener>()

    interface Listener {
        fun onChatsChanged() {}
        fun onContactsChanged() {}
        /** Новое или изменённое сообщение (у изменённого тот же id). */
        fun onNewMessage(chatId: Long, message: MaxMessage) {}
        fun onMessagesDeleted(chatId: Long, ids: List<Long>) {}
        fun onTyping(chatId: Long, userId: Long) {}
        fun onPresenceChanged(userId: Long) {}
        fun onReadMarkChanged(chatId: Long) {}
        fun onReactionsChanged(chatId: Long, messageId: Long, reactions: MaxReactions?) {}
        fun onStoriesChanged() {}
        fun onIncomingCall(call: MaxCallApi.IncomingCall) {}
        fun onPollChanged(chatId: Long, messageId: Long) {}
        /** Comment-thread updates are separate from the channel's ordinary message stream. */
        fun onCommentReceived(chatId: Long, postId: Long, message: MaxMessage) {}
        fun onCommentsInfoChanged(chatId: Long, counts: Map<Long, Int>) {}
        fun onTextOutboxChanged(chatId: Long) {}
        fun onStateChanged() {}
        /** Успешный вход новой сессии, включая переподключение. */
        fun onSessionReady() {}
    }

    fun addListener(listener: Listener) {
        synchronized(listeners) { if (!listeners.contains(listener)) listeners.add(listener) }
    }

    fun removeListener(listener: Listener) {
        synchronized(listeners) { listeners.remove(listener) }
    }

    /** Список чатов изменился: экраны раздела и счётчик вкладки на главном экране. */
    private fun chatsChanged() {
        forEachListener { it.onChatsChanged() }
        MaxSection.notifyUnreadChanged()
    }

    private fun forEachListener(body: (Listener) -> Unit) {
        val copy = synchronized(listeners) { listeners.toList() }
        copy.forEach {
            try {
                body(it)
            } catch (e: Throwable) {
                MaxLog.e("listener failed", e)
            }
        }
    }

    val state: SessionState
        get() = session?.state ?: SessionState.DISCONNECTED

    val isLoggedIn: Boolean
        get() = MaxStore.token != null

    /** Загружена ли нативная библиотека ядра. Без неё раздел недоступен. */
    val isAvailable: Boolean
        get() = MaxNative.available

    /** Фоновая задача клиента; ошибки ловятся внутри [body]. */
    private fun io(body: () -> Unit) {
        scope.launch {
            try {
                body()
            } catch (e: Throwable) {
                MaxLog.e("фоновая задача упала", e)
            }
        }
    }

    // ---- соединение ----

    private fun healthy(s: Session?): Boolean = s != null && s.state == SessionState.ONLINE

    /**
     * Готовая к работе сессия: соединение есть, рукопожатие сделано, вход выполнен (если
     * есть токен). Под блокировкой: два экрана могут позвать запрос одновременно.
     */
    private fun ensureOnline() {
        ensureAuthRuntime()
        requireOrdinaryAuthAvailable()
        synchronized(connectLock) {
            configureCore()
            if (!healthy(session)) openFresh()
            val token = MaxStore.token
            if (!authorized && token != null) {
                val live = session ?: throw IllegalStateException("нет соединения с MAX")
                val generation = physicalGeneration
                val ticket = MaxAuthRuntime.serialized { owner -> owner.beginSession(generation) }
                loginRaw(token, live, generation, ticket, interactive = true)
            }
        }
        startLiveness()
    }

    /** Новая сессия с нуля: старую закрываем, хосты пробуем по очереди. */
    private fun openFresh() {
        dropSessionLocked()
        val epoch = accountEpoch
        var last: Throwable? = null
        for (host in HOSTS) {
            val candidate = openSession(host)
            try {
                note("хост: $host")
                handshake(candidate)
                val accepted = synchronized(authAdmissionLock) {
                    if (authRetirementPending || accountEpoch != epoch) false else {
                        session = candidate
                        physicalGeneration = nextPhysicalGeneration++
                        authorized = false
                        currentPendingAuth = null
                        textQueueProof = null
                        true
                    }
                }
                if (!accepted) throw staleAuthAttempt()
                startPushLoop(candidate, epoch, physicalGeneration)
                return
            } catch (e: Throwable) {
                last = e
                MaxLog.e("хост $host не ответил", e)
                retire(candidate)
            }
        }
        throw last ?: IllegalStateException("не удалось подключиться")
    }

    private fun dropSessionLocked() {
        securityTracks.clear()
        val previous = synchronized(authAdmissionLock) {
            authorized = false
            currentPendingAuth = null
            textQueueProof = null
            val old = session
            session = null
            old
        }
        pushJob?.cancel()
        pushJob = null
        previous?.let { retire(it) }
    }

    /** Отключённые, но ещё не освобождённые сессии: держим ссылку, пока их не закроем. */
    private val retired = java.util.Collections.synchronizedSet(HashSet<Session>())

    /**
     * Сессию сначала только отключаем, а освобождаем через 30 секунд. Освобождение
     * удаляет нативный объект, и если в этот момент другой поток ещё внутри него (цикл
     * пушей ждёт следующий пуш до секунды, запрос ждёт ответа), Rust обращается к
     * удалённой памяти и падает весь процесс — так «Обновить» и ронял приложение.
     * Ссылку держим в [retired], иначе её раньше времени освободит сборщик мусора.
     */
    private fun retire(s: Session) {
        try {
            s.disconnect()
        } catch (ignored: Throwable) {
        }
        retired.add(s)
        scope.launch {
            delay(30_000L)
            while (isSessionPinned(s)) delay(100L)
            retired.remove(s)
            try {
                s.close()
            } catch (ignored: Throwable) {
            }
        }
    }

    private fun isSessionPinned(value: Session): Boolean = synchronized(authAdmissionLock) { (sessionPins[value] ?: 0) > 0 }

    private fun pinSessionLocked(value: Session) {
        sessionPins[value] = (sessionPins[value] ?: 0) + 1
    }

    private fun unpinSession(value: Session) = synchronized(authAdmissionLock) {
        val count = sessionPins[value] ?: return@synchronized
        if (count <= 1) sessionPins.remove(value) else sessionPins[value] = count - 1
    }

    private fun dropSession() {
        synchronized(connectLock) { dropSessionLocked() }
    }

    private fun openSession(host: String): Session = Session.open(
        Config(
            host = host,
            appVersion = APP_VERSION,
            buildNumber = BUILD_NUMBER,
            deviceId = MaxStore.deviceId,
            instanceId = MaxStore.instanceId,
            clientSessionId = CLIENT_SESSION_ID,
            deviceName = (android.os.Build.MANUFACTURER ?: "") + " " + (android.os.Build.MODEL ?: ""),
            osVersion = "Android " + android.os.Build.VERSION.RELEASE,
            timezone = java.util.TimeZone.getDefault().id,
            arch = android.os.Build.SUPPORTED_ABIS.firstOrNull() ?: "arm64-v8a",
            pingIntervalSeconds = 10,
            // Как у Komet: переподключаемся сами, чтобы после рукопожатия сразу войти.
            autoReconnect = false,
        )
    )

    /**
     * Рукопожатие. `callsSeed` из ответа обязателен: без него не посчитать отпечаток
     * клиента, а запрос кода без отпечатка сервер принимает молча и кода не присылает.
     */
    private fun handshake(live: Session) {
        val answer = live.blocking.connect()
        if (MaxLog.isDebuggable) note("рукопожатие: $answer")
        val handshake = JSONObject(answer)
        serverLocation = handshake.optString("location", "").ifEmpty { null }
        serverSeesVpn = if (handshake.has("isVpn")) handshake.optBoolean("isVpn") else null
        callsSeed = handshake.optLong("callsSeed", 0L)
        if (callsSeed == 0L) {
            throw IllegalStateException("сервер не прислал callsSeed, вход невозможен")
        }
        forEachListener { it.onStateChanged() }
    }

    /**
     * Проверка живости, как у Komet: соединение рвётся молча (фон, смена сети), и без
     * неё экран показывал бы старые данные, пока первый же запрос не упадёт.
     */
    private fun startLiveness() {
        if (livenessJob?.isActive == true) return
        livenessJob = scope.launch {
            var backoff = 2_000L
            while (isActive) {
                delay(3_000L)
                if (MaxStore.token == null || healthy(session)) {
                    backoff = 2_000L
                    continue
                }
                try {
                    ensureOnline()
                    backoff = 2_000L
                } catch (e: Throwable) {
                    MaxLog.e("переподключение не удалось", e)
                    delay(backoff)
                    backoff = (backoff * 2).coerceAtMost(30_000L)
                }
            }
        }
    }

    private var coreConfigured = false

    /**
     * Настройки ядра, общие на весь процесс. Ставятся один раз до первого соединения.
     *
     * `api2.oneme.ru` отдаёт сертификат Минцифры, которого нет в системном хранилище
     * Android: без этого флага TLS падает с UnknownIssuer и до рукопожатия дело не
     * доходит. Ядро держит этот корень внутри себя и добавляет его только к своим
     * исходящим соединениям, системное хранилище не трогается.
     *
     * Кеш адресов на диске нужен, чтобы соединение поднималось и когда DNS в сети
     * подменён или не отвечает.
     */
    private fun configureCore() {
        if (coreConfigured) return
        try {
            Kolibri.setTrustMincifryCa(true)
            val dir = org.telegram.messenger.ApplicationLoader.applicationContext.filesDir
            Kolibri.setDnsCachePath(File(dir, "kolibri_dns").path)
            coreConfigured = true
        } catch (e: Throwable) {
            MaxLog.e("не удалось настроить ядро", e)
        }
    }

    private fun rawRequest(opcode: Int, payload: JSONObject): String {
        if (opcode == OP_AUTH_REQUEST || opcode == OP_AUTH || opcode == OP_AUTH_CHECK_PASSWORD || opcode == OP_AUTH_CONFIRM) requireAuthAdmission()
        else requireOrdinaryAuthAvailable()
        val live = session ?: throw IllegalStateException("нет соединения с MAX")
        return live.blocking.requestJson(opcode, payload.toString())
    }

    /**
     * Запрос с готовой сессией. Если сессия оказалась мёртвой или сервер ответил, что
     * она не в том состоянии, — переподключаемся, входим заново и повторяем один раз.
     */
    private fun request(opcode: Int, payload: JSONObject): String {
        if (opcode == OP_AUTH_REQUEST || opcode == OP_AUTH || opcode == OP_AUTH_CHECK_PASSWORD || opcode == OP_AUTH_CONFIRM) requireAuthAdmission()
        else requireOrdinaryAuthAvailable()
        ensureOnline()
        return try {
            rawRequest(opcode, payload)
        } catch (e: Throwable) {
            if (!isSessionProblem(e)) throw e
            MaxLog.e("сессия потеряна, переподключаемся", e)
            dropSession()
            ensureOnline()
            rawRequest(opcode, payload)
        }
    }

    private fun requireAuthAdmission() {
        synchronized(authAdmissionLock) {
            check(!authRetirementPending) { "Выполняется выход из MAX" }
        }
        val phase = MaxAuthRuntime.cachedView()?.phase
        check(phase != MaxAuthOwnershipPhase.BLOCKED && phase != MaxAuthOwnershipPhase.RETIREMENT_REQUIRED) {
            "Данные входа MAX требуют восстановления"
        }
    }

    private fun blockedAuthView() = MaxAuthOwnershipView(
        MaxAuthOwnershipPhase.BLOCKED, null, null, accountEpoch, false, false
    )

    private fun ensureAuthRuntime() {
        if (authRuntimeInitialized) return
        val capturedEpoch = accountEpoch
        MaxAuthRuntime.serialized { owner ->
            val prepared = MaxAuthRuntime.preparePublication(owner)
            synchronized(authAdmissionLock) {
                if (!authRuntimeInitialized && !authRetirementPending && accountEpoch == capturedEpoch) {
                    MaxAuthRuntime.publish(prepared)
                    authRuntimeInitialized = true
                }
            }
        }
    }

    private fun requireSignedOutForExplicitAuth() {
        ensureAuthRuntime()
        val phase = MaxAuthRuntime.serialized { it.view().phase }
        check(phase == MaxAuthOwnershipPhase.SIGNED_OUT) {
            "Сначала завершите выход из текущего аккаунта MAX"
        }
    }

    private fun requireOrdinaryAuthAvailable() {
        requireAuthAdmission()
        val phase = MaxAuthRuntime.cachedView()?.phase
        check(phase != MaxAuthOwnershipPhase.BLOCKED && phase != MaxAuthOwnershipPhase.RETIREMENT_REQUIRED) {
            "Данные входа MAX требуют восстановления"
        }
    }

    private fun captureAuthAttempt(): PendingAuth {
        val live = session ?: throw staleAuthAttempt()
        val generation = physicalGeneration
        val epoch = accountEpoch
        return MaxAuthRuntime.serialized { owner ->
            synchronized(authAdmissionLock) {
                if (session !== live || physicalGeneration != generation || generation <= 0 ||
                    accountEpoch != epoch || authRetirementPending || owner.current() != MaxAuthSnapshot.SignedOut
                ) throw staleAuthAttempt()
                val ticket = owner.beginAuthentication(generation)
                PendingAuth(AuthAttempt(live, generation, epoch, ticket)).also { currentPendingAuth = it }
            }
        }
    }

    private data class AuthAttempt(val session: Session, val physicalGeneration: Long, val epoch: Long, val ticket: Long)
    private data class AuthReply(val pending: PendingAuth, val raw: String)
    private data class LoginCommit(val accepted: Boolean, val stale: Boolean, val publication: MaxAuthRuntime.Publication?)
    private data class PendingAuth(
        val attempt: AuthAttempt,
        val tempToken: String? = null,
        val trackId: String? = null,
        val registerToken: String? = null,
    )

    private fun supersedeAuthAttempt(pending: PendingAuth): PendingAuth {
        val attempt = pending.attempt
        return MaxAuthRuntime.serialized { owner ->
            synchronized(authAdmissionLock) {
                checkPendingAuthLocked(pending)
                if (!owner.accepts(attempt.ticket, attempt.physicalGeneration)) throw staleAuthAttempt()
                val ticket = owner.beginSession(attempt.physicalGeneration)
                pending.copy(attempt = attempt.copy(ticket = ticket)).also { currentPendingAuth = it }
            }
        }
    }

    private fun checkPendingAuthLocked(pending: PendingAuth) {
        val attempt = pending.attempt
        if (currentPendingAuth !== pending || session !== attempt.session ||
            physicalGeneration != attempt.physicalGeneration || accountEpoch != attempt.epoch ||
            authRetirementPending
        ) throw staleAuthAttempt()
    }

    private fun checkCurrentAuthAttempt(pending: PendingAuth) {
        MaxAuthRuntime.serialized { owner ->
            synchronized(authAdmissionLock) {
                checkPendingAuthLocked(pending)
                val attempt = pending.attempt
                if (!owner.accepts(attempt.ticket, attempt.physicalGeneration)) throw staleAuthAttempt()
            }
        }
    }

    private fun capturedAuthRequest(pending: PendingAuth, opcode: Int, payload: JSONObject): AuthReply {
        requireAuthAdmission()
        val rpc = supersedeAuthAttempt(pending)
        val attempt = rpc.attempt
        checkCurrentAuthAttempt(rpc)
        val raw = attempt.session.blocking.requestJson(opcode, payload.toString())
        checkCurrentAuthAttempt(rpc)
        val updated = if (opcode == OP_AUTH_REQUEST) {
            val token = JSONObject(raw).optString("token", "").ifEmpty { null }
            updatePendingAuth(rpc) { it.copy(tempToken = token) }
        } else {
            rpc
        }
        return AuthReply(updated, raw)
    }

    private fun isCurrentAuthAttempt(pending: PendingAuth): Boolean = try { checkCurrentAuthAttempt(pending); true } catch (_: Throwable) { false }

    private fun staleAuthAttempt() = IllegalStateException("Сессия входа устарела")

    private fun updatePendingAuth(expected: PendingAuth, transform: (PendingAuth) -> PendingAuth): PendingAuth = synchronized(authAdmissionLock) {
        checkPendingAuthLocked(expected)
        transform(expected).also { currentPendingAuth = it }
    }

    private fun clearPendingAuth(expected: PendingAuth) = synchronized(authAdmissionLock) {
        if (currentPendingAuth === expected) currentPendingAuth = null
    }

    private fun isSessionProblem(e: Throwable): Boolean {
        if (!healthy(session)) return true
        val text = (e.message ?: "").lowercase()
        return text.contains("состояние сессии") || text.contains("session state") ||
            text.contains("not connected") || text.contains("disconnected") || text.contains("closed")
    }

    /**
     * Сбрасывает соединение и входит заново: так «Обновить» получает свежий список чатов.
     * Повторный вход в той же сессии сервер не принимает.
     */
    fun reloadChats(onDone: (Throwable?) -> Unit) {
        io {
            try {
                dropSession()
                ensureOnline()
                onDone(null)
            } catch (e: Throwable) {
                MaxLog.e("reloadChats failed", e)
                onDone(e)
            }
        }
    }

    @Volatile
    private var restored = false

    /**
     * Чаты и люди из кеша — чтобы список появился сразу, ещё до соединения. Вызывается
     * один раз за процесс; свежий вход потом заменит всё серверными данными.
     */
    fun restoreFromCache() {
        ensureAuthRuntime()
        val namespace = MaxAuthRuntime.namespace ?: return
        val epoch = accountEpoch
        val shouldRestore = synchronized(authAdmissionLock) { !authRetirementPending && !restored && MaxStore.token != null }
        if (!shouldRestore) return
        val cache = MaxCache.capture(namespace) ?: return
        try {
            val people = MaxContact.parseList(cache.loadPeople())
            val book = MaxContact.parseList(cache.loadBook())
            val cachedChats = MaxChat.parseList(cache.loadChats())
            val storyPreviews = cache.loadStoryPreviews()
            val peerStories = cache.loadPeerStories()
            val storyProgress = cache.loadStoryProgress()
            val applied = synchronized(authAdmissionLock) {
                if (authRetirementPending || accountEpoch != epoch || MaxAuthRuntime.namespace != namespace) {
                    false
                } else {
                    restored = true
                    MaxContacts.putAll(people)
                    MaxContacts.putAll(book)
                    if (contacts.isEmpty()) contacts = book.filter { it.id != MaxStore.accountId }.sortedBy { it.name.lowercase() }
                    if (chats.isEmpty()) chats = cachedChats
                    MaxStoriesStore.restore(storyPreviews, peerStories, storyProgress, System.currentTimeMillis())
                    true
                }
            }
            if (applied && chats.isNotEmpty()) {
                chatsChanged()
                forEachListener { it.onContactsChanged() }
            }
            if (applied && MaxStoriesStore.previews.isNotEmpty()) storiesChanged()
        } catch (e: Throwable) {
            MaxLog.e("кеш MAX не восстановлен", e)
        }
    }

    /** Первая страница истории из кеша: экран показывает её, пока грузится свежая. */
    fun cachedHistory(chatId: Long): List<MaxMessage> = try {
        ensureAuthRuntime()
        MaxMessage.parseList(MaxCache.capture(MaxAuthRuntime.namespace)?.loadHistory(chatId))
    } catch (e: Throwable) {
        emptyList()
    }

    /**
     * Подключение и вход по сохранённому токену. Экраны зовут при открытии: если всё
     * уже готово, ничего не делает.
     */
    fun start(onDone: (Throwable?) -> Unit) {
        io {
            try {
                ensureAuthRuntime()
                ensureOnline()
                onDone(null)
            } catch (e: Throwable) {
                MaxLog.e("start failed", e)
                onDone(e)
            }
        }
    }

    /** Запрос кода подтверждения на номер. Возвращает временный токен. */
    fun requestCode(phone: String, onResult: (String?, Throwable?) -> Unit) {
        scope.launch {
            try {
                ensureAuthRuntime()
                requireSignedOutForExplicitAuth()
                ensureOnline()
                val pending = captureAuthAttempt()
                // Отпечаток обязателен: без него сервер отвечает успехом, но кода не шлёт.
                val mode = fingerprint()
                    ?: throw IllegalStateException("не удалось подтвердить клиент")
                val payload = JSONObject()
                    .put("phone", normalizePhone(phone))
                    .put("type", "START_AUTH")
                    .put("language", "ru")
                    .put("mode", mode)
                val reply = capturedAuthRequest(pending, OP_AUTH_REQUEST, payload)
                val attempt = reply.pending.attempt
                val raw = reply.raw
                if (MaxLog.isDebuggable) note("запрос кода: $raw")
                val answer = JSONObject(raw)
                val token = answer.optString("token", "")
                if (token.isEmpty()) {
                    onResult(null, IllegalStateException("сервер не вернул токен"))
                } else {
                    if (!isCurrentAuthAttempt(reply.pending)) throw staleAuthAttempt()
                    onResult(token, null)
                }
            } catch (e: Throwable) {
                MaxLog.e("requestCode failed", e)
                onResult(null, e)
            }
        }
    }

    /**
     * Проверка кода. При успехе сохраняет постоянный токен и выполняет вход.
     * REGISTER переводит форму на завершение регистрации нового аккаунта.
     */
    fun verifyCode(code: String, tempToken: String, onResult: (Throwable?) -> Unit) {
        val submitted = currentPendingAuth
        scope.launch {
            try {
                requireSignedOutForExplicitAuth()
                var pending = submitted ?: throw staleAuthAttempt()
                check(pending.tempToken == tempToken) { "Токен проверки кода не соответствует запросу" }
                val payload = JSONObject()
                    .put("token", tempToken)
                    .put("verifyCode", code)
                    .put("authTokenType", "CHECK_CODE")
                val reply = capturedAuthRequest(pending, OP_AUTH, payload)
                pending = reply.pending
                val answer = JSONObject(reply.raw)
                if (!isCurrentAuthAttempt(pending)) throw staleAuthAttempt()
                // Только имена полей: в ответе может быть постоянный токен, а панель
                // диагностики видна на экране и попадает на скриншоты.
                note("проверка кода, поля: " + answer.keys().asSequence().joinToString(", "))
                // Порядок как у Komet: сначала облачный пароль, потом регистрация, потом вход.
                if (!isCurrentAuthAttempt(pending)) throw staleAuthAttempt()
                val challenge = answer.optJSONObject("passwordChallenge")
                if (challenge != null) {
                    val trackId = challenge.optString("trackId", "")
                    if (trackId.isEmpty()) {
                        onResult(IllegalStateException("сервер просит пароль, но не прислал trackId"))
                        return@launch
                    }
                    pending = updatePendingAuth(pending) { it.copy(trackId = trackId, registerToken = null) }
                    if (!isCurrentAuthAttempt(pending)) throw staleAuthAttempt()
                    onResult(PasswordRequired(challenge.optString("hint", "").ifEmpty { null }))
                    return@launch
                }
                val attrs = answer.optJSONObject("tokenAttrs")
                val loginToken = attrs?.optJSONObject("LOGIN")?.optString("token", "")
                if (loginToken.isNullOrEmpty()) {
                    // Номера ещё нет в MAX: сервер вместо входа отдаёт токен регистрации,
                    // её надо завершить, прислав имя (см. completeRegistration).
                    val registerToken = attrs?.optJSONObject("REGISTER")?.optString("token", "")
                    if (!registerToken.isNullOrEmpty()) {
                        pending = updatePendingAuth(pending) { it.copy(registerToken = registerToken, trackId = null) }
                        if (!isCurrentAuthAttempt(pending)) throw staleAuthAttempt()
                        onResult(RegistrationRequired())
                    } else {
                        onResult(IllegalStateException("сервер не вернул токен входа"))
                    }
                    return@launch
                }
                if (!completePendingLogin(pending, loginToken)) throw staleAuthAttempt()
                onResult(null)
            } catch (e: Throwable) {
                MaxLog.e("verifyCode failed", e)
                onResult(e)
            }
        }
    }

    fun checkPassword(password: String, onResult: (Throwable?) -> Unit) {
        val submitted = currentPendingAuth
        scope.launch {
            try {
                requireSignedOutForExplicitAuth()
                val pending = submitted ?: throw staleAuthAttempt()
                val trackId = pending.trackId ?: throw staleAuthAttempt()
                val payload = JSONObject().put("trackId", trackId).put("password", password)
                val reply = capturedAuthRequest(pending, OP_AUTH_CHECK_PASSWORD, payload)
                val answer = JSONObject(reply.raw)
                if (answer.has("error") && !answer.isNull("error")) {
                    if (!isCurrentAuthAttempt(reply.pending)) throw staleAuthAttempt()
                    onResult(WrongPassword())
                    return@launch
                }
                val loginToken = answer.optJSONObject("tokenAttrs")
                    ?.optJSONObject("LOGIN")?.optString("token", "")
                if (loginToken.isNullOrEmpty()) {
                    updatePendingAuth(reply.pending) { it.copy(trackId = null) }
                    throw IllegalStateException("Сервер не вернул токен входа")
                }
                if (!completePendingLogin(reply.pending, loginToken)) throw staleAuthAttempt()
                onResult(null)
            } catch (e: Throwable) {
                MaxLog.e("checkPassword failed", e)
                onResult(e)
            }
        }
    }

    private fun completePendingLogin(pending: PendingAuth, token: String): Boolean {
        val attempt = pending.attempt
        synchronized(connectLock) {
            checkCurrentAuthAttempt(pending)
            loginRaw(token, attempt.session, attempt.physicalGeneration, attempt.ticket, true,
                explicit = true, capturedEpoch = attempt.epoch)
        }
        clearPendingAuth(pending)
        return isCurrentLogin(attempt.session, attempt.physicalGeneration, attempt.epoch)
    }

    private fun extractAccountId(answer: JSONObject): Long? {
        val profile = answer.optJSONObject("profile") ?: return null
        val contactId = profile.optJSONObject("contact")?.optLong("id", 0L) ?: 0L
        if (contactId != 0L) return contactId
        val profileId = profile.optLong("id", 0L)
        return if (profileId != 0L) profileId else null
    }

    val needsRegistration: Boolean
        get() = !authRetirementPending && currentPendingAuth?.registerToken != null

    /**
     * Завершение регистрации нового номера: сервер ждёт имя, фамилия необязательна.
     * После успеха сразу выполняется вход.
     */
    fun completeRegistration(firstName: String, lastName: String, onResult: (Throwable?) -> Unit) {
        val submitted = currentPendingAuth
        scope.launch {
            try {
                requireSignedOutForExplicitAuth()
                val pending = submitted ?: throw staleAuthAttempt()
                val token = pending.registerToken ?: throw staleAuthAttempt()
                val payload = JSONObject()
                    .put("token", token)
                    .put("tokenType", "REGISTER")
                    .put("firstName", firstName)
                if (lastName.isNotEmpty()) payload.put("lastName", lastName)
                val reply = capturedAuthRequest(pending, OP_AUTH_CONFIRM, payload)
                val answer = JSONObject(reply.raw)
                val profile = answer.optJSONObject("profile")
                    ?: throw IllegalStateException("сервер не вернул профиль")
                val accountId = profile.optJSONObject("contact")?.optLong("id", 0L) ?: 0L
                if (accountId == 0L) throw IllegalStateException("сервер не вернул номер аккаунта")
                if (!completePendingLogin(reply.pending, token)) throw staleAuthAttempt()
                onResult(null)
            } catch (e: Throwable) {
                MaxLog.e("completeRegistration failed", e)
                onResult(e)
            }
        }
    }

    /** Completion is explicit so callers never present a failed local retirement as success. */
    fun readAuthState(onResult: (MaxAuthOwnershipView) -> Unit) {
        MaxAuthRuntime.submit(onFailure = { io { onResult(blockedAuthView()) } }) { owner ->
            val publication = MaxAuthRuntime.preparePublication(owner)
            val capturedEpoch = accountEpoch
            var resultView: MaxAuthOwnershipView
            synchronized(authAdmissionLock) {
                if (!authRetirementPending && accountEpoch == capturedEpoch) {
                    MaxAuthRuntime.publish(publication)
                    resultView = publication.view ?: blockedAuthView()
                } else {
                    resultView = MaxAuthRuntime.cachedView() ?: blockedAuthView()
                }
            }
            io { onResult(resultView) }
        }
    }

    fun finishAuthRetirement(onResult: (Throwable?) -> Unit) {
        var retiredOutbox: MaxOutboxRuntime? = null
        synchronized(authAdmissionLock) {
            if (!authRetirementPending) {
                retiringNamespace = MaxAuthRuntime.namespace
                authRetirementPending = true
                accountEpoch++
                authorized = false
                currentPendingAuth = null
                subscribedChat = null
                textQueueProof = null
                retiredOutbox = textOutboxRuntime
                textOutboxRuntime = null
                textOutboxIdentity = null
                textOutboxRuntimeDirectory = null
                MaxAuthRuntime.closePublishedAdmission()
            }
            retirementCallbacks.add(onResult)
            if (!retirementWorkerQueued) {
                retirementWorkerQueued = true
                MaxAuthRuntime.submit(onFailure = { error ->
                    synchronized(authAdmissionLock) {
                        retirementWorkerQueued = false
                        finishRetirementCallbacksLocked(error)
                    }
                }) { owner ->
                    val saved = owner.completeRetirement()
                    synchronized(authAdmissionLock) {
                        if (saved) {
                            MaxAuthRuntime.publish(MaxAuthRuntime.Publication(
                                MaxAuthSnapshot.SignedOut,
                                MaxAuthOwnershipView(MaxAuthOwnershipPhase.RETIREMENT_REQUIRED, null, null, accountEpoch, false, false)
                            ))
                        }
                    }
                    if (!saved) {
                        synchronized(authAdmissionLock) {
                            retirementWorkerQueued = false
                            finishRetirementCallbacksLocked(IllegalStateException("Не удалось сохранить выход"))
                        }
                    } else {
                        io {
                            try {
                                clearLoggedOutState(retiringNamespace)
                                synchronized(authAdmissionLock) {
                                    MaxAuthRuntime.publish(MaxAuthRuntime.Publication(MaxAuthSnapshot.SignedOut,
                                        MaxAuthOwnershipView(MaxAuthOwnershipPhase.SIGNED_OUT, null, null, accountEpoch, false, false)))
                                    authRetirementPending = false
                                    retirementWorkerQueued = false
                                    retiringNamespace = null
                                    finishRetirementCallbacksLocked(null)
                                }
                            } catch (e: Throwable) {
                                MaxLog.e("logout cleanup failed", e)
                                synchronized(authAdmissionLock) {
                                    retirementWorkerQueued = false
                                    finishRetirementCallbacksLocked(IllegalStateException("Не удалось завершить очистку выхода"))
                                }
                            }
                        }
                    }
                }
            }
        }
        retiredOutbox?.close()
    }

    private fun detachRetirementCallbacksLocked(): List<(Throwable?) -> Unit> =
        retirementCallbacks.toList().also { retirementCallbacks.clear() }

    private fun finishRetirementCallbacksLocked(error: Throwable?) {
        val callbacks = detachRetirementCallbacksLocked()
        io { callbacks.forEach { callback -> try { callback(error) } catch (e: Throwable) { MaxLog.e("logout callback failed", e) } } }
    }

    fun logout(onResult: (Throwable?) -> Unit) {
        finishAuthRetirement(onResult)
    }

    fun logout() {
        finishAuthRetirement { }
    }

    private fun clearLoggedOutState(namespace: String?) {
        if (!namespace.isNullOrBlank()) MaxCache.retire(namespace)
        MaxImages.clearDisk(namespace)
        synchronized(authAdmissionLock) {
            accountEpoch++
            authorized = false
            currentPendingAuth = null
            subscribedChat = null
            textQueueProof = null
            privacyConfig = null
            securityTracks.clear()
            restored = false
            MaxContacts.clear()
            MaxPresence.clear()
            MaxStoriesStore.clear()
            folders = emptyList()
            chats = emptyList()
            contacts = emptyList()
        }
        livenessJob?.cancel()
        livenessJob = null
        dropSession()
        chatsChanged()
    }

    /**
     * Вход по токену в текущей сессии. В ответе сразу чаты, профиль, люди из этих чатов
     * и их присутствие. Адресную книгу и недостающие имена дозапрашиваем следом.
     * Звать под [connectLock].
     */
    private fun loginRaw(token: String, live: Session, generation: Long, ticket: Long, interactive: Boolean, explicit: Boolean = false, capturedEpoch: Long = accountEpoch) {
        val epoch = capturedEpoch
        check(!authRetirementPending && accountEpoch == epoch && session === live && physicalGeneration == generation) { "Сессия входа устарела" }
        val payload = JSONObject()
            .put("token", token)
            .put("interactive", interactive)
            .put("presenceSync", -1)
            .put("chatsSync", -1)
            // Как у Komet: бинарное поле 0x0b 0x32, ядро понимает {"$bin": base64}.
            .put("exp", JSONObject().put("chatsCountGroups", JSONObject().put("\$bin", "CzI=")))
        fingerprint()?.let { payload.put("chatCacheFingerprint", it) }
        MaxAuthRuntime.serialized { owner ->
            synchronized(authAdmissionLock) {
                if (authRetirementPending || accountEpoch != epoch || session !== live ||
                    physicalGeneration != generation || !owner.accepts(ticket, generation)
                ) throw staleAuthAttempt()
            }
        }
        val answer = JSONObject(live.blocking.requestJson(OP_LOGIN, payload.toString()))
        check(session === live && physicalGeneration == generation && accountEpoch == epoch) { "Сессия входа устарела" }
        val serverAccountId = extractAccountId(answer) ?: throw IllegalStateException("сервер не подтвердил ID аккаунта")
        val rotatedToken = answer.optString("token", "").ifEmpty { token }
        val prepared = MaxAuthRuntime.serialized { owner ->
            if (accountEpoch != epoch || session !== live || physicalGeneration != generation || authRetirementPending ||
                !owner.accepts(ticket, generation)
            ) return@serialized LoginCommit(false, true, null)
            val ok = when {
                explicit -> owner.confirmLogin(ticket, generation, serverAccountId, rotatedToken)
                owner.current() is MaxAuthSnapshot.MigratedToken -> owner.confirmMigration(ticket, generation, serverAccountId, rotatedToken)
                else -> owner.confirmReconnect(ticket, generation, serverAccountId, rotatedToken)
            }
            val publication = MaxAuthRuntime.preparePublication(owner)
            var stale = false
            synchronized(authAdmissionLock) {
                if (authRetirementPending || accountEpoch != epoch || session !== live || physicalGeneration != generation) {
                    stale = true
                } else if (ok) {
                    MaxAuthRuntime.publish(publication)
                    authorized = true
                    textQueueProof = TextQueueProof(live, generation, epoch, ticket)
                } else if (publication.view?.phase == MaxAuthOwnershipPhase.BLOCKED) {
                    MaxAuthRuntime.publish(publication)
                    authorized = false
                    textQueueProof = null
                }
            }
            LoginCommit(ok, stale, publication)
        }
        if (prepared.stale) throw staleAuthAttempt()
        if (!prepared.accepted) {
            throw IllegalStateException("Не удалось подтвердить вход MAX или сессия устарела")
        }
        val parsedPrivacyConfig = answer.optJSONObject("config")?.optJSONObject("user")?.let { JSONObject(it.toString()) }
        val parsedProfile = answer.optJSONObject("profile")?.let { profile ->
            MaxContact.parse(profile.optJSONObject("contact") ?: profile)
        }
        val parsedContacts = MaxContact.parseList(answer.optJSONArray("contacts"))
        val parsedPresence = ArrayList<Pair<Long, JSONObject>>()
        answer.optJSONObject("presence")?.let { presence ->
            presence.keys().forEach { key ->
                val id = key.toLongOrNull() ?: return@forEach
                val value = presence.optJSONObject(key) ?: return@forEach
                parsedPresence.add(id to JSONObject(value.toString()))
            }
        }
        val parsedChats = MaxChat.parseList(answer.optJSONArray("chats"))
        val parsedMutes = HashMap<Long, Long>()
        answer.optJSONObject("config")?.optJSONObject("chats")?.let { cfg ->
            cfg.keys().forEach { k ->
                val id = k.toLongOrNull() ?: return@forEach
                parsedMutes[id] = cfg.optJSONObject(k)?.optLong("dontDisturbUntil", 0L) ?: 0L
            }
        }
        val applied = synchronized(authAdmissionLock) {
            if (authRetirementPending || !authorized || session !== live || physicalGeneration != generation || accountEpoch != epoch) {
                false
            } else {
                privacyConfig = parsedPrivacyConfig
                parsedProfile?.let(MaxContacts::put)
                MaxContacts.putAll(parsedContacts)
                parsedPresence.forEach { (id, value) -> MaxPresence.put(id, value) }
                mutes.putAll(parsedMutes)
                chats = parsedChats
                true
            }
        }
        if (!applied) return
        val cache = MaxCache.capture(prepared.publication?.snapshot.let { (it as? MaxAuthSnapshot.Active)?.namespace })
        cache?.saveChats(answer.optJSONArray("chats"))
        cache?.savePeople(answer.optJSONArray("contacts"))
        val chatMarker = answer.optLong("chatMarker")
        if (chatMarker > 0L) io {
            val saved = linkedMapOf<Long, JSONObject>()
            fun retain(rows: JSONArray) {
                for (index in 0 until rows.length()) {
                    val row = rows.optJSONObject(index) ?: continue
                    if (row.has("id")) saved.putIfAbsent(row.optLong("id"), row)
                }
            }
            answer.optJSONArray("chats")?.let(::retain)
            var marker = chatMarker
            val seenMarkers = hashSetOf<Long>()
            while (marker > 0L && seenMarkers.size < 200 && seenMarkers.add(marker) &&
                isCurrentLogin(live, generation, epoch)) {
                val payload = JSONObject().put("marker", marker).put("count", 50)
                val page = try { JSONObject(requestOnce(OP_CHATS_LIST, payload, epoch, live)) }
                    catch (_: Exception) { break }
                val rows = page.optJSONArray("chats") ?: break
                if (rows.length() == 0) break
                val parsed = MaxChat.parseList(rows)
                val accepted = synchronized(authAdmissionLock) {
                    if (!isCurrentLogin(live, generation, epoch)) false
                    else {
                        chats = (chats + parsed).distinctBy { it.id }.sortedByDescending { it.sortTime }
                        true
                    }
                }
                if (!accepted) break
                retain(rows)
                chatsChanged()
                resolveMissing(parsed.map { it.peerId }.filter { it != 0L }, live, generation, epoch)
                if (rows.length() < 50) break
                marker = page.optLong("marker")
            }
            if (isCurrentLogin(live, generation, epoch) && saved.isNotEmpty()) cache?.saveChats(JSONArray(saved.values))
        }
        MaxLog.i("вход выполнен, чатов: " + chats.size)
        chatsChanged()
        resolveMissing(parsedChats.map { it.peerId }.filter { it != 0L }, live, generation, epoch)
        io { if (isCurrentLogin(live, generation, epoch)) fetchContacts(live, generation, epoch) }
        loadStories(live, generation, epoch)
        loadFolders(live, generation, epoch)
        // Новая сессия ничего не знает о подписке — повторяем для открытой переписки.
        subscribedChat?.let { id -> io { sendSubscribe(id, true, live, generation, epoch) } }
        if (isCurrentLogin(live, generation, epoch)) forEachListener { it.onSessionReady() }
        if (isCurrentLogin(live, generation, epoch) && MaxAuthRuntime.cachedView()?.queueEligible == true) {
            try {
                textOutboxWorker.execute {
                    val runtime = textOutboxRuntime
                    val identity = textOutboxIdentity
                    if (runtime != null && identity?.epoch == epoch && identity.namespace == MaxAuthRuntime.namespace &&
                        identity.accountId == MaxAuthRuntime.accountId) runCatching { drainTextOutbox(runtime) }
                }
            } catch (_: Throwable) { }
        }
    }

    private fun isCurrentLogin(live: Session, generation: Long, epoch: Long): Boolean =
        !authRetirementPending && authorized && session === live && physicalGeneration == generation && accountEpoch == epoch

    /** Переписка, на обновления которой подписаны (опкод 75). */
    @Volatile
    private var subscribedChat: Long? = null

    /**
     * Подписка на обновления открытого чата — опкод 75 `{chatId, subscribe}`, как у Komet
     * (ChatController при открытии, отписка при закрытии). Без неё сервер не шлёт пуши
     * реакций (155) — они появлялись только после повторного входа в чат.
     */
    fun subscribeChat(chatId: Long, subscribe: Boolean, expectedEpoch: Long = accountEpoch) {
        val captured = synchronized(authAdmissionLock) {
            if (authRetirementPending || accountEpoch != expectedEpoch) return
            if (subscribe) subscribedChat = chatId else if (subscribedChat == chatId) subscribedChat = null
            Triple(session ?: return, physicalGeneration, accountEpoch)
        }
        val (live, generation, epoch) = captured
        io { sendSubscribe(chatId, subscribe, live, generation, epoch) }
    }

    private fun sendSubscribe(chatId: Long, subscribe: Boolean, live: Session? = null, generation: Long = physicalGeneration, epoch: Long = accountEpoch) {
        try {
            val payload = JSONObject().put("chatId", chatId).put("subscribe", subscribe)
            if (live != null) {
                if (!isCurrentLogin(live, generation, epoch)) return
                live.blocking.requestJson(OP_CHAT_SUBSCRIBE, payload.toString())
                if (!isCurrentLogin(live, generation, epoch)) return
            } else request(OP_CHAT_SUBSCRIBE, payload)
        } catch (e: Throwable) {
            MaxLog.e("подписка на чат не прошла", e)
        }
    }

    // ---- люди ----

    /** Адресная книга: опкод 8, как у Komet (ContactsModule.syncFromServer). */
    private fun fetchContacts() {
        val live = session ?: return
        fetchContacts(live, physicalGeneration, accountEpoch)
    }

    private fun fetchContacts(live: Session, generation: Long, epoch: Long) {
        val capturedSession = live
        if (!isCurrentLogin(capturedSession, generation, epoch)) return
        val namespace = MaxAuthRuntime.namespace
        val cache = MaxCache.capture(namespace)
        if (!isCurrentLogin(capturedSession, generation, epoch)) return
        val answer = JSONObject(capturedSession.blocking.requestJson(OP_CONTACTS_GET, JSONObject().put("contactsSync", 0).toString()))
        check(isCurrentLogin(capturedSession, generation, epoch)) { "Аккаунт MAX изменился" }
        val list = MaxContact.parseList(answer.optJSONArray("contacts"))
        val presence = answer.optJSONObject("presence")?.let { JSONObject(it.toString()) }
        val applied = synchronized(authAdmissionLock) {
            if (authRetirementPending || !authorized || session !== capturedSession || physicalGeneration != generation || accountEpoch != epoch) {
                false
            } else {
                MaxContacts.putAll(list)
                MaxPresence.putAll(presence)
                contacts = list.filter { it.id != MaxStore.accountId }.sortedBy { it.name.lowercase() }
                true
            }
        }
        if (!applied) return
        cache?.saveBook(answer.optJSONArray("contacts"))
        forEachListener { it.onContactsChanged() }
        chatsChanged()
    }

    fun loadContacts(onDone: (Throwable?) -> Unit) {
        io {
            try {
                fetchContacts()
                onDone(null)
            } catch (e: Throwable) {
                MaxLog.e("loadContacts failed", e)
                onDone(e)
            }
        }
    }

    /**
     * Дозапрос людей, которых ещё не знаем (собеседники диалогов, авторы в группах):
     * опкод 32 с contactIds. Без него у диалогов не было бы имён.
     */
    fun resolveMissing(ids: Collection<Long>) = resolveMissing(ids, null, physicalGeneration, accountEpoch)

    private fun resolveMissing(ids: Collection<Long>, loginSession: Session?, generation: Long, epoch: Long) {
        val capturedSession = loginSession
        val missing = ids.filter { it != 0L && !MaxContacts.has(it) }.distinct()
        if (missing.isEmpty()) return
        io {
            missing.chunked(100).forEach { part ->
                if (capturedSession != null && !isCurrentLogin(capturedSession, generation, epoch)) return@io
                val payload = JSONObject().put("contactIds", JSONArray(part))
                val raw = if (capturedSession != null) {
                    capturedSession.blocking.requestJson(OP_CONTACT_INFO, payload.toString())
                } else request(OP_CONTACT_INFO, payload)
                val answer = JSONObject(raw)
                val parsed = MaxContact.parseList(answer.optJSONArray("contacts"))
                if (capturedSession != null) {
                    val applied = synchronized(authAdmissionLock) {
                        if (authRetirementPending || !authorized || session !== capturedSession || physicalGeneration != generation || accountEpoch != epoch) false
                        else { MaxContacts.putAll(parsed); true }
                    }
                    if (!applied) return@io
                } else {
                    MaxContacts.putAll(parsed)
                }
            }
            if (capturedSession != null && !isCurrentLogin(capturedSession, generation, epoch)) return@io
            chatsChanged()
            forEachListener { it.onContactsChanged() }
        }
    }

    /**
     * Полные сведения о человеке (опкод 32), как ContactInfoFetch у Komet: сырой объект
     * контакта — там описание, ссылка, дата регистрации, страна и прочее.
     */
    fun contactInfo(id: Long, onResult: (JSONObject?, Throwable?) -> Unit) {
        io {
            try {
                val answer = JSONObject(request(OP_CONTACT_INFO, JSONObject().put("contactIds", JSONArray(listOf(id)))))
                val raw = answer.optJSONArray("contacts")?.optJSONObject(0)
                MaxContact.parse(raw)?.let { fresh ->
                    // Своё имя из адресной книги не затираем: в ответе может быть только имя в MAX.
                    if (!MaxContacts.has(fresh.id) || contacts.none { it.id == fresh.id }) MaxContacts.put(fresh)
                }
                onResult(raw, null)
            } catch (e: Throwable) {
                MaxLog.e("contactInfo failed", e)
                onResult(null, e)
            }
        }
    }

    /** Фото профиля человека (опкод 39 `{contactId, from, count}` → `urls`, `total`), как у Komet. */
    fun contactPhotos(id: Long, from: Int = 0, onResult: (List<String>, Throwable?) -> Unit) {
        io {
            try {
                val payload = JSONObject().put("contactId", id).put("from", from).put("count", 25)
                val answer = JSONObject(request(OP_CONTACT_PHOTOS, payload))
                val urls = ArrayList<String>()
                answer.optJSONArray("urls")?.let { arr -> for (i in 0 until arr.length()) arr.optString(i, "").takeIf { it.isNotEmpty() }?.let { urls.add(it) } }
                onResult(urls, null)
            } catch (e: Throwable) {
                MaxLog.e("contactPhotos failed", e)
                onResult(emptyList(), e)
            }
        }
    }

    /**
     * Фото и видео чата (опкод 51), как SharedContent.fetchMedia у Komet: от сообщения
     * [anchorId] назад на [count] штук. Возвращает сообщения, новые сверху.
     */
    fun chatMedia(chatId: Long, anchorId: Long, count: Int, types: List<String> = listOf("PHOTO", "VIDEO"), onResult: (List<MaxMessage>, Throwable?) -> Unit) {
        chatMediaPage(chatId, anchorId, count, types) { page, error -> onResult(page?.messages ?: emptyList(), error) }
    }

    fun chatMediaPage(chatId: Long, anchorId: Long, count: Int, types: List<String> = listOf("PHOTO", "VIDEO"), onResult: (MaxChatMediaPage?, Throwable?) -> Unit) {
        io {
            try {
                val payload = JSONObject()
                    .put("chatId", chatId)
                    .put("messageId", anchorId)
                    .put("attachTypes", JSONArray(types))
                    .put("forward", 0)
                    .put("backward", count)
                val answer = JSONObject(request(OP_CHAT_MEDIA, payload))
                val out = ArrayList<MaxMessage>()
                answer.optJSONArray("messages")?.let { arr ->
                    for (i in 0 until arr.length()) MaxMessage.parse(arr.optJSONObject(i))?.let { m ->
                        if (m.attaches.any { it.type in types }) out.add(m)
                    }
                }
                out.sortByDescending { it.time }
                onResult(MaxChatMediaPage(out, answer.optInt("total", 0)), null)
            } catch (e: Throwable) {
                MaxLog.e("chatMedia failed", e)
                onResult(null, e)
            }
        }
    }

    /** Shared chats for a contact (opcode 198, same request contract as Komet). */
    fun commonChats(userId: Long, onResult: (List<MaxCommonChat>, Throwable?) -> Unit) {
        val epoch = accountEpoch
        io {
            try {
                val payload = JSONObject().put("userIds", JSONArray(listOf(userId)))
                val answer = JSONObject(requestOnce(OP_CHAT_SEARCH_COMMON_PARTICIPANTS, payload, epoch))
                val chats = ArrayList<MaxCommonChat>()
                answer.optJSONArray("commonChats")?.let { array ->
                    for (i in 0 until array.length()) {
                        MaxCommonChat.parse(array.optJSONObject(i) ?: continue)?.let(chats::add)
                    }
                }
                onResult(chats, null)
            } catch (e: Throwable) {
                MaxLog.e("commonChats failed", e)
                onResult(emptyList(), e)
            }
        }
    }

    /** Свежие сведения о чате (опкод 48): описание, ссылка, число участников. */
    fun chatInfo(chatId: Long, onResult: (JSONObject?, Throwable?) -> Unit) {
        io {
            try {
                val answer = JSONObject(request(OP_CHAT_INFO, JSONObject().put("chatIds", JSONArray(listOf(chatId)))))
                val raw = answer.optJSONArray("chats")?.optJSONObject(0)
                // Просмотр чужого публичного канала не должен добавлять его в мои чаты.
                if (chats.any { it.id == chatId }) applyChat(raw)
                onResult(raw, null)
            } catch (e: Throwable) {
                MaxLog.e("chatInfo failed", e)
                onResult(null, e)
            }
        }
    }

    /** Присутствие людей (опкод 35): «в сети» или когда были. */
    fun refreshPresence(ids: Collection<Long>) {
        val list = ids.filter { it != 0L }.distinct()
        if (list.isEmpty()) return
        io {
            val answer = JSONObject(request(OP_CONTACT_PRESENCE, JSONObject().put("contactIds", JSONArray(list))))
            MaxPresence.putAll(answer.optJSONObject("presence"))
            list.forEach { id -> forEachListener { it.onPresenceChanged(id) } }
        }
    }

    /** Поиск человека по точному номеру телефона. */
    fun findByPhone(phone: String, onResult: (MaxContact?, Throwable?) -> Unit) {
        io {
            try {
                val payload = JSONObject().put("phone", normalizePhone(phone))
                val answer = JSONObject(request(OP_CONTACT_INFO_BY_PHONE, payload))
                val found = MaxContact.parse(answer.optJSONObject("contact"))
                found?.let { MaxContacts.put(it) }
                onResult(found, null)
            } catch (e: Throwable) {
                MaxLog.e("findByPhone failed", e)
                onResult(null, e)
            }
        }
    }

    /** Участники группы (опкод 59), как у Komet: тип MEMBER, постранично. */
    data class MembersPage(val members: List<MaxContact>, val marker: Long)

    fun loadMembers(chatId: Long, marker: Long, onResult: (MembersPage?, Throwable?) -> Unit) {
        io {
            try {
                val payload = JSONObject()
                    .put("type", "MEMBER")
                    .put("marker", marker)
                    .put("chatId", chatId)
                    .put("count", 100)
                val answer = JSONObject(request(OP_CHAT_MEMBERS, payload))
                val out = ArrayList<MaxContact>()
                val members = answer.optJSONArray("members")
                if (members != null) {
                    for (i in 0 until members.length()) {
                        val m = members.optJSONObject(i) ?: continue
                        val contact = MaxContact.parse(m.optJSONObject("contact")) ?: continue
                        MaxContacts.put(contact)
                        MaxPresence.put(contact.id, m.optJSONObject("presence"))
                        out.add(contact)
                    }
                }
                onResult(MembersPage(out, answer.optLong("marker", marker)), null)
            } catch (e: Throwable) {
                MaxLog.e("loadMembers failed", e)
                onResult(null, e)
            }
        }
    }

    /** Глобальный поиск по имени: публичные чаты и каналы. */
    fun searchPublic(query: String, onResult: (List<MaxChat>?, Throwable?) -> Unit) {
        io {
            try {
                val payload = JSONObject()
                    .put("type", "ALL")
                    .put("count", 20)
                    .put("query", query)
                val answer = JSONObject(request(OP_PUBLIC_SEARCH, payload))
                // Как у Komet (parseSearchResult): result [{chat}], а не chats.
                val raw = answer.optJSONArray("result")
                val found = ArrayList<MaxChat>()
                if (raw != null) for (i in 0 until raw.length()) {
                    MaxChat.parse(raw.optJSONObject(i)?.optJSONObject("chat"))?.let { found.add(it) }
                }
                found.forEach { foreign[it.id] = it }
                onResult(found, null)
            } catch (e: Throwable) {
                MaxLog.e("searchPublic failed", e)
                onResult(null, e)
            }
        }
    }

    // ---- чаты ----

    /** Чат с человеком: существующий диалог или пустой новый (id = мой XOR его). */
    fun chatForContact(contactId: Long): MaxChat {
        val me = MaxStore.accountId
        return chats.firstOrNull { it.isDialog && (it.peerId == contactId || it.id == (me xor contactId)) }
            ?: MaxChat.dialogWith(contactId)
    }

    fun chatById(chatId: Long): MaxChat? = chats.firstOrNull { it.id == chatId } ?: foreign[chatId]

    /** Чаты, которых нет в списке: найденные поиском каналы, открытые по ссылке. */
    private val foreign = java.util.concurrent.ConcurrentHashMap<Long, MaxChat>()

    /** «Не беспокоить» по чатам: id -> dontDisturbUntil (−1 навсегда, 0 выкл.), из config.chats. */
    private val mutes = java.util.concurrent.ConcurrentHashMap<Long, Long>()

    fun isMuted(chatId: Long): Boolean {
        val until = mutes[chatId] ?: return false
        return until < 0 || until > System.currentTimeMillis()
    }

    /** Кто печатает в чате прямо сейчас (последние 6 секунд), или null. */
    fun typingIn(chatId: Long): Long? {
        val entry = typing[chatId] ?: return null
        return if (System.currentTimeMillis() - entry.second < 6_000L) entry.first else null
    }

    /** Отметка прочитанным, как у Komet: опкод 50, READ_MESSAGE, mark — время сообщения. */
    fun markRead(chatId: Long, message: MaxMessage) {
        if (privacyConfig?.optBoolean("SHOW_READ_MARK", true) == false) return
        if (message.id == 0L) return
        chatById(chatId)?.let {
            if (it.unread != 0) {
                it.unread = 0
                chatsChanged()
            }
        }
        io {
            val payload = JSONObject()
                .put("type", "READ_MESSAGE")
                .put("chatId", chatId)
                .put("messageId", message.id)
                .put("mark", message.time)
            request(OP_CHAT_MARK, payload)
        }
    }

    fun markUnread(chatId: Long, mark: Long, onResult: (Throwable?) -> Unit) {
        val epoch = accountEpoch
        call(onResult) {
            require(mark > 0)
            val payload = JSONObject().put("type", "SET_AS_UNREAD").put("chatId", chatId).put("mark", mark)
            val count = JSONObject(requestOnce(OP_CHAT_MARK, payload, epoch)).optInt("unread", -1)
            check(count >= 0) { "MAX не подтвердил отметку" }
            synchronized(authAdmissionLock) {
                check(accountEpoch == epoch && !authRetirementPending) { "Аккаунт изменился" }
                chatById(chatId)?.let {
                    it.unread = count
                    it.readMarks[MaxStore.accountId] = mark - 1
                }
            }
            chatsChanged()
        }
    }

    fun loadChatReadMarks(chatId: Long, onResult: (Map<Long, Long>) -> Unit) {
        val epoch = accountEpoch
        val cached = chatById(chatId)?.readMarks?.toMap().orEmpty()
        io {
            val fresh = try {
                val payload = JSONObject().put("chatIds", JSONArray().put(chatId))
                MaxChat.parseList(JSONObject(requestOnce(OP_CHAT_INFO, payload, epoch)).optJSONArray("chats"))
                    .firstOrNull { it.id == chatId }?.readMarks
            } catch (_: Exception) { null }
            if (accountEpoch == epoch && !authRetirementPending) onResult(fresh?.toMap() ?: cached)
        }
    }

    /** Незнакомый чат: дозапрашиваем его опкодом 48 и ставим наверх. */
    private fun fetchChat(chatId: Long) {
        val answer = JSONObject(request(OP_CHAT_INFO, JSONObject().put("chatIds", JSONArray(listOf(chatId)))))
        val fresh = MaxChat.parseList(answer.optJSONArray("chats")).firstOrNull() ?: return
        chats = (listOf(fresh) + chats.filter { it.id != chatId }).sortedByDescending { it.sortTime }
        chatsChanged()
        resolveMissing(listOf(fresh.peerId))
    }

    // ---- сообщения ----

    /**
     * История: [before] — время самого старого показанного сообщения, null — с конца.
     * Сервер отдаёт сообщения до этого времени включительно, дубли отсекает экран.
     */
    fun loadHistory(chatId: Long, before: Long?, count: Int, onResult: (List<MaxMessage>?, Throwable?) -> Unit) {
        val epoch = accountEpoch
        io {
            try {
                val namespace = MaxAuthRuntime.namespace
                val cache = MaxCache.capture(namespace)
                val revision = cache?.historyRevision(chatId)
                val payload = JSONObject()
                    .put("chatId", chatId)
                    .put("from", before ?: (System.currentTimeMillis() + 86_400_000L))
                    .put("forward", 0)
                    .put("backward", count)
                    .put("getMessages", true)
                val proof = textQueueProof?.takeIf { it.epoch == epoch && isCurrentTextQueueProof(it) }
                val answer = JSONObject(if (proof == null) request(OP_CHAT_HISTORY, payload)
                    else requestOnce(OP_CHAT_HISTORY, payload, epoch, proof.session))
                check(epoch == accountEpoch && !authRetirementPending) { "Аккаунт MAX изменился" }
                if (cache != null && revision != null) {
                    check(cache.acceptHistory(chatId, revision, if (before == null) answer.optJSONArray("messages") else null)) {
                        "История изменилась во время загрузки"
                    }
                }
                val list = MaxMessage.parseList(answer.optJSONArray("messages"))
                if (proof != null) list.forEach {
                    correlateTextOutboxPush(chatId, it, proof.session, proof.physicalGeneration, epoch)
                }
                resolveMissing(list.flatMap { listOf(it.senderId, it.forwardSenderId, it.reply?.senderId ?: 0L) })
                onResult(list, null)
            } catch (e: Throwable) {
                MaxLog.e("loadHistory failed", e)
                onResult(null, e)
            }
        }
    }

    /** Loads thread history (opcode 49) without merging comments into the channel cache. */
    fun loadComments(chatId: Long, postId: Long, fromTime: Long, onResult: (List<MaxMessage>?, Throwable?) -> Unit) {
        val epoch = accountEpoch
        io {
            try {
                require(postId != 0L) { "Missing post id" }
                val payload = JSONObject().put("chatId", chatId).put("postId", postId)
                    .put("from", fromTime).put("forward", 30).put("backward", 0).put("getMessages", true)
                val answer = JSONObject(requestOnce(OP_CHAT_HISTORY, payload, epoch))
                onResult(MaxMessage.parseList(answer.optJSONArray("messages")), null)
            } catch (e: Throwable) {
                onResult(null, e)
            }
        }
    }

    /** Requests comment totals for the supplied channel post ids (opcode 91). */
    fun loadCommentsInfo(chatId: Long, postIds: List<Long>, onResult: (Map<Long, Int>?, Throwable?) -> Unit) {
        val epoch = accountEpoch
        io {
            try {
                if (postIds.isEmpty()) { onResult(emptyMap(), null); return@io }
                val answer = JSONObject(requestOnce(91, JSONObject().put("chatId", chatId).put("postIds", JSONArray(postIds)), epoch))
                val counts = linkedMapOf<Long, Int>()
                val updates = answer.optJSONArray("commentsInfoUpdates")
                if (updates != null) for (index in 0 until updates.length()) {
                    val update = updates.optJSONObject(index) ?: continue
                    val postId = update.optString("postId", "").toLongOrNull() ?: update.optLong("postId", 0L)
                    val info = update.optJSONObject("commentsInfo") ?: continue
                    val count = info.optString("totalCount", "").toIntOrNull() ?: info.optInt("totalCount", -1)
                    if (postId in postIds && count >= 0) counts[postId] = count
                }
                onResult(counts, null)
            } catch (e: Throwable) { onResult(null, e) }
        }
    }

    /** Sends exactly once: opcode 64 is non-idempotent and a retry can duplicate a comment. */
    fun sendComment(chatId: Long, postId: Long, text: String, replyTo: MaxMessage?, onResult: (MaxMessage?, Throwable?) -> Unit) {
        val epoch = accountEpoch
        io {
            try {
                require(postId != 0L && text.isNotBlank()) { "Comment and post are required" }
                val message = JSONObject().put("text", text).put("cid", -System.currentTimeMillis())
                    .put("elements", JSONArray()).put("attaches", JSONArray())
                if (replyTo != null) message.put("link", JSONObject().put("type", "REPLY").put("chatId", chatId)
                    .put("postId", postId).put("messageId", replyTo.id))
                val answer = JSONObject(requestOnce(OP_MSG_SEND, JSONObject().put("chatId", chatId).put("postId", postId)
                    .put("message", message).put("notify", true), epoch))
                val sent = MaxMessage.parse(answer.optJSONObject("message"))
                check(sent != null) { "Comment response has no message" }
                onResult(sent, null)
            } catch (e: Throwable) { onResult(null, e) }
        }
    }

    internal fun loadHistoryAround(chatId: Long, time: Long, expectedEpoch: Long,
                                   onResult: (List<MaxMessage>?, Throwable?) -> Unit) {
        io {
            try {
                val payload = JSONObject().put("chatId", chatId).put("from", time)
                    .put("forward", 15).put("backward", 15).put("getMessages", true)
                val answer = JSONObject(requestOnce(OP_CHAT_HISTORY, payload, expectedEpoch))
                onResult(MaxMessage.parseList(answer.optJSONArray("messages")), null)
            } catch (error: Exception) {
                onResult(null, error)
            }
        }
    }

    /**
     * Отправка текста, при [replyTo] — ответом. [local] — уже показанное сообщение с тем
     * же cid; в ответ приходит подтверждённое сервером, экран заменяет им локальное.
     */
    fun loadTextOutbox(chatId: Long, expectedEpoch: Long, onResult: (TextOutboxView?, Throwable?) -> Unit) {
        submitTextOutbox(onResult) { complete ->
            check(accountEpoch == expectedEpoch && !authRetirementPending) { "Аккаунт MAX изменился" }
            val runtime = textOutboxRuntime(expectedEpoch, create = true)
            val rows = runtime.snapshot().filter { it.key.chatId == chatId }
            val recovery = MaxAuthRuntime.cachedView()?.phase == MaxAuthOwnershipPhase.RECOVERY_REQUIRED
            complete(TextOutboxView(rows, recovery))
            if (!recovery && MaxAuthRuntime.cachedView()?.queueEligible == true) runCatching { drainTextOutbox(runtime) }
        }
    }

    fun enqueueText(
        chatId: Long,
        expectedEpoch: Long,
        text: String,
        elements: JSONArray,
        replyId: Long?,
        onResult: (MaxOutboxRecord?, Throwable?) -> Unit,
    ) = enqueueTextIntent(chatId, expectedEpoch, MaxOutboxIntent(text, elements.toString(), replyId), onResult)

    fun enqueueScheduledText(
        chatId: Long,
        expectedEpoch: Long,
        text: String,
        elements: JSONArray,
        replyId: Long?,
        scheduledAt: Long,
        onResult: (MaxOutboxRecord?, Throwable?) -> Unit,
    ) = enqueueTextIntent(chatId, expectedEpoch,
        MaxOutboxIntent(text, elements.toString(), replyId, scheduledAt = scheduledAt), onResult)

    fun enqueueSticker(chatId: Long, expectedEpoch: Long, stickerId: Long, replyId: Long?,
                       onResult: (MaxOutboxRecord?, Throwable?) -> Unit) =
        enqueueTextIntent(chatId, expectedEpoch, MaxOutboxIntent("", replyId = replyId,
            attachments = listOf(MaxOutboxAttachment("STICKER", "sticker", stickerId))), onResult)

    private fun enqueueTextIntent(
        chatId: Long,
        expectedEpoch: Long,
        intent: MaxOutboxIntent,
        onResult: (MaxOutboxRecord?, Throwable?) -> Unit,
    ) {
        submitTextOutbox(onResult) { complete ->
            check(accountEpoch == expectedEpoch && !authRetirementPending) { "Аккаунт MAX изменился" }
            intent.scheduledAt?.let {
                require(intent.text.isNotBlank() && it > System.currentTimeMillis()) { "Выберите время в будущем" }
            }
            val runtime = textOutboxRuntime(expectedEpoch, create = true)
            armTextOutboxForNewSend(expectedEpoch)
            val rows = runtime.snapshot()
            val directory = textOutboxRuntimeDirectory ?: throw IllegalStateException("Outbox path unavailable")
            val cid = MaxTextOutboxSupport.reserveCid(checkNotNull(directory.parentFile), rows, System.currentTimeMillis())
            val row = runtime.enqueue(MaxOutboxKey(MaxAuthRuntime.accountId, chatId, cid), intent)
            complete(row)
            notifyTextOutboxChanged(chatId)
            runCatching { drainTextOutbox(runtime) }
        }
    }

    data class PickedMedia(
        val kind: String,
        val fileName: String?,
        val durationMs: Long? = null,
        val wave: ByteArray? = null,
        val open: () -> java.io.InputStream,
    )

    @OptIn(ExperimentalStdlibApi::class)
    fun enqueuePickedMedia(
        chatId: Long,
        expectedEpoch: Long,
        items: List<PickedMedia>,
        caption: String,
        replyId: Long?,
        onResult: (List<MaxOutboxRecord>?, Throwable?) -> Unit,
    ) {
        val selected = items.map { it.copy(wave = it.wave?.copyOf()) }
        submitTextOutbox(onResult) { complete ->
            require(selected.size in 1..10)
            // A photo-only preview is one durable album intent. Mixed selections keep
            // their current per-item sends, so photos never absorb video/file items.
            val photoAlbum = selected.all { it.kind == "PHOTO" }
            val runtime = textOutboxRuntime(expectedEpoch, create = true)
            armTextOutboxForNewSend(expectedEpoch)
            val directory = textOutboxRuntimeDirectory ?: error("Outbox path unavailable")
            check(directory.name == runtime.namespace) { "Очередь принадлежит другому входу" }
            val snapshots = MaxMediaSnapshots(File(directory, "media"))
            sweepOutboxMedia(runtime, snapshots)
            val retained = runtime.snapshot()
            val additions = try {
                if (photoAlbum) {
                    val attachments = selected.map { item ->
                        checkMediaOutboxOwner(runtime)
                        val name = item.fileName?.takeIf { it.isNotBlank() && it.length <= 255 &&
                            it != "." && it != ".." && it.none { char -> char == '/' || char == '\\' || char.isISOControl() } }
                        val staged = snapshots.stage(runtime.accountId, item.open(), 200L * 1024 * 1024)
                        MaxOutboxAttachment("PHOTO", staged.ref, fileName = name)
                    }
                    val cid = MaxTextOutboxSupport.reserveCid(checkNotNull(directory.parentFile), retained, System.currentTimeMillis())
                    listOf(MaxOutboxKey(runtime.accountId, chatId, cid) to MaxOutboxIntent(
                        text = caption, replyId = replyId, attachments = attachments,
                    ))
                } else selected.mapIndexed { index, item ->
                    checkMediaOutboxOwner(runtime)
                    if (item.kind == "AUDIO") {
                        require(item.durationMs != null && item.durationMs > 0L && item.wave?.size == 80 &&
                            item.wave.all { it.toInt() in 0..120 }) { "Некорректная запись голосового" }
                    }
                    val limit = when (item.kind) {
                        "PHOTO", "VIDEO" -> 200L * 1024 * 1024
                        "FILE", "AUDIO", "ROUND_VIDEO" -> 100L * 1024 * 1024
                        else -> error("Неподдерживаемое вложение")
                    }
                    val name = item.fileName?.takeIf { it.isNotBlank() && it.length <= 255 &&
                        it != "." && it != ".." && it.none { char -> char == '/' || char == '\\' || char.isISOControl() } }
                    val staged = snapshots.stage(runtime.accountId, item.open(), limit)
                    val cid = MaxTextOutboxSupport.reserveCid(checkNotNull(directory.parentFile), retained, System.currentTimeMillis())
                    val attachment = MaxOutboxAttachment(item.kind, staged.ref, fileName = name,
                        durationMs = item.durationMs, wave = item.wave?.toHexString())
                    MaxOutboxKey(runtime.accountId, chatId, cid) to MaxOutboxIntent(
                        text = if (index == 0) caption else "",
                        replyId = if (index == 0) replyId else null,
                        attachments = listOf(attachment),
                    )
                }
            } catch (error: Throwable) {
                runCatching { sweepOutboxMedia(runtime, snapshots) }
                throw error
            }
            val records = try {
                checkMediaOutboxOwner(runtime)
                runtime.enqueueBatch(additions)
            } catch (error: Throwable) {
                // A poisoned journal cannot establish which files survived an uncertain commit.
                runCatching { sweepOutboxMedia(runtime, snapshots) }
                throw error
            }
            complete(records)
            notifyTextOutboxChanged(chatId)
            runCatching { drainTextOutbox(runtime) }
        }
    }

    private fun checkMediaOutboxOwner(runtime: MaxOutboxRuntime) {
        check(runtime === textOutboxRuntime && runtime.accountEpoch == accountEpoch &&
            runtime.namespace == MaxAuthRuntime.namespace && runtime.accountId == MaxAuthRuntime.accountId &&
            !authRetirementPending) { "Аккаунт MAX изменился" }
    }

    private fun sweepOutboxMedia(runtime: MaxOutboxRuntime, snapshots: MaxMediaSnapshots) {
        val live = runtime.snapshot().asSequence().filter { it.status != MaxOutboxStatus.ACKNOWLEDGED }
            .flatMap { it.intent.attachments.asSequence() }
            .filter { it.kind in setOf("PHOTO", "VIDEO", "FILE", "AUDIO", "ROUND_VIDEO") }
            .map { it.localRef }.toSet()
        snapshots.sweep(runtime.accountId, live)
    }

    fun retryTextOutbox(chatId: Long, cid: Long, expectedEpoch: Long, onResult: (Throwable?) -> Unit) {
        submitTextOutbox(onResult) { complete ->
            check(accountEpoch == expectedEpoch && !authRetirementPending) { "Аккаунт MAX изменился" }
            val runtime = textOutboxRuntime(expectedEpoch, create = true)
            val row = runtime.snapshot().firstOrNull { it.key.chatId == chatId && it.key.cid == cid }
                ?: throw IllegalStateException("Сообщение очереди не найдено")
            check(row.status == MaxOutboxStatus.RETRYABLE) { "Результат отправки неизвестен; проверьте чат" }
            check(row.intent.scheduledAt?.let { it > System.currentTimeMillis() } != false) { "Время отправки прошло" }
            check(MaxAuthRuntime.cachedView()?.queueEligible == true && authorized && healthy(session)) {
                "Подключитесь к аккаунту MAX перед повтором"
            }
            check(runtime.retryPreSend(row.key)) { "Это сообщение нельзя безопасно повторить" }
            dispatchTextOutbox(runtime, row.key)
            if (row.intent.attachments.isNotEmpty()) runCatching { sweepCurrentOutboxMedia(runtime) }
            complete(null)
            notifyTextOutboxChanged(chatId)
        }
    }

    fun discardTextOutbox(chatId: Long, cid: Long, expectedEpoch: Long, onResult: (Throwable?) -> Unit) {
        submitTextOutbox(onResult) { complete ->
            check(accountEpoch == expectedEpoch && !authRetirementPending) { "Аккаунт MAX изменился" }
            val runtime = textOutboxRuntime(expectedEpoch, create = true)
            val key = MaxOutboxKey(MaxAuthRuntime.accountId, chatId, cid)
            check(runtime.discard(key)) { "Сообщение уже отправляется или отсутствует" }
            runCatching { sweepCurrentOutboxMedia(runtime) }
            complete(null)
            notifyTextOutboxChanged(chatId)
        }
    }

    /** Called only by an explicit user action; the auth proof is captured before queuing work. */
    fun recoverTextOutbox(expectedEpoch: Long, onResult: (Throwable?) -> Unit) {
        val proof = synchronized(authAdmissionLock) {
            textQueueProof?.takeIf {
                it.epoch == expectedEpoch && it.epoch == accountEpoch && session === it.session &&
                    physicalGeneration == it.physicalGeneration && authorized && !authRetirementPending
            }
        }
        submitTextOutbox(onResult) { complete ->
            val captured = proof ?: throw IllegalStateException("Переподключитесь к аккаунту MAX и повторите восстановление")
            val result = synchronized(connectLock) {
                MaxAuthRuntime.serialized { owner ->
                    if (!isCurrentTextQueueProof(captured)) return@serialized false to null
                    val recovered = owner.confirmRecovery(captured.ticket, captured.physicalGeneration)
                    val publication = MaxAuthRuntime.preparePublication(owner)
                    synchronized(authAdmissionLock) {
                        if (!isCurrentTextQueueProof(captured)) return@synchronized false to publication
                        if (recovered || publication.view?.phase == MaxAuthOwnershipPhase.BLOCKED) {
                            MaxAuthRuntime.publish(publication)
                            if (!recovered) {
                                authorized = false
                                textQueueProof = null
                            }
                        }
                        recovered to publication
                    }
                }
            }
            check(result.first) { if (result.second?.view?.phase == MaxAuthOwnershipPhase.BLOCKED) "Хранилище очереди заблокировано" else "Сессия MAX изменилась; повторите восстановление" }
            val runtime = textOutboxRuntime(expectedEpoch, create = true)
            check(runtime.namespace == MaxAuthRuntime.namespace && runtime.accountId == MaxAuthRuntime.accountId) {
                "Очередь принадлежит другому входу"
            }
            complete(null)
            runCatching { drainTextOutbox(runtime) }
            runCatching { runtime.snapshot().forEach { notifyTextOutboxChanged(it.key.chatId) } }
        }
    }

    private fun <T> submitTextOutbox(onResult: (T?, Throwable?) -> Unit, action: ((T) -> Unit) -> Unit) {
        val completed = java.util.concurrent.atomic.AtomicBoolean(false)
        val complete: (T?, Throwable?) -> Unit = { value, error ->
            if (completed.compareAndSet(false, true)) {
                try { onResult(value, error) } catch (callbackError: Throwable) { MaxLog.e("text outbox callback failed", callbackError) }
            }
        }
        try {
            textOutboxWorker.execute {
                try { action { value -> complete(value, null) } } catch (error: Throwable) { complete(null, error) }
            }
        } catch (error: Throwable) { complete(null, error) }
    }

    private fun submitTextOutbox(onResult: (Throwable?) -> Unit, action: ((Throwable?) -> Unit) -> Unit) {
        val completed = java.util.concurrent.atomic.AtomicBoolean(false)
        val complete: (Throwable?) -> Unit = { error ->
            if (completed.compareAndSet(false, true)) {
                try { onResult(error) } catch (callbackError: Throwable) { MaxLog.e("text outbox callback failed", callbackError) }
            }
        }
        try {
            textOutboxWorker.execute {
                try { action(complete) } catch (error: Throwable) { complete(error) }
            }
        } catch (error: Throwable) { complete(error) }
    }

    private fun textOutboxRuntime(expectedEpoch: Long, create: Boolean): MaxOutboxRuntime {
        ensureAuthRuntime()
        check(accountEpoch == expectedEpoch && !authRetirementPending) { "Аккаунт MAX изменился" }
        val view = MaxAuthRuntime.cachedView() ?: throw IllegalStateException("Состояние входа MAX недоступно")
        check(view.phase in setOf(MaxAuthOwnershipPhase.ACTIVE, MaxAuthOwnershipPhase.RECOVERY_REQUIRED)) {
            "Войдите в аккаунт MAX"
        }
        val namespace = MaxAuthRuntime.namespace ?: throw IllegalStateException("Вход MAX не подтверждён")
        val accountId = MaxAuthRuntime.accountId
        check(accountId != 0L) { "ID аккаунта MAX не подтверждён" }
        val identity = TextOutboxIdentity(namespace, accountId, expectedEpoch)
        val existing = textOutboxRuntime
        if (existing != null && textOutboxIdentity == identity) return existing
        check(create) { "Очередь ещё не загружена" }
        val proof = synchronized(authAdmissionLock) {
            textQueueProof?.takeIf {
                it.epoch == expectedEpoch && it.epoch == accountEpoch && session === it.session &&
                    physicalGeneration == it.physicalGeneration && authorized && !authRetirementPending
            }
        } ?: throw IllegalStateException("Переподключитесь к аккаунту MAX")
        existing?.close()
        synchronized(authAdmissionLock) {
            if (textOutboxRuntime === existing) {
                textOutboxRuntime = null
                textOutboxIdentity = null
                textOutboxRuntimeDirectory = null
            }
        }
        val context = org.telegram.messenger.ApplicationLoader.applicationContext
            ?: throw IllegalStateException("Application context unavailable")
        val directory = MaxTextOutboxSupport.directory(context.noBackupFilesDir.canonicalFile, namespace)
        val media = MaxMediaSnapshots(File(directory, "media"))
        val store = MaxOutboxStore(directory)
        val journal = MaxOutboxJournal(MaxOutboxCore(), store, expectedAccountId = accountId)
        val runtime = MaxOutboxRuntime(namespace, accountId, expectedEpoch, journal,
            object : MaxOutboxTransport {
                override fun prepare(record: MaxOutboxRecord): (MaxOutboxRecord, () -> Boolean) -> MaxOutboxTransport.Result =
                    prepareOutboxSend(identity, media, record)

                override fun send(record: MaxOutboxRecord, finalAdmission: () -> Boolean): MaxOutboxTransport.Result =
                    prepare(record)(record, finalAdmission)
            }, runtimeAdmission = {
                !authRetirementPending && accountEpoch == identity.epoch &&
                    MaxAuthRuntime.namespace == identity.namespace && MaxAuthRuntime.accountId == identity.accountId &&
                    MaxAuthRuntime.cachedView()?.queueEligible == true
            }, correlationAdmission = {
                val proof = textQueueProof
                val phase = MaxAuthRuntime.cachedView()?.phase
                !authRetirementPending && proof != null && proof.epoch == identity.epoch &&
                    proof.session === session && proof.physicalGeneration == physicalGeneration &&
                    accountEpoch == identity.epoch && MaxAuthRuntime.namespace == identity.namespace &&
                    MaxAuthRuntime.accountId == identity.accountId &&
                    phase in setOf(MaxAuthOwnershipPhase.ACTIVE, MaxAuthOwnershipPhase.RECOVERY_REQUIRED)
            })
        runtime.restoreOnce()
        runCatching { sweepOutboxMedia(runtime, media) }
        val installed = synchronized(authAdmissionLock) {
            if (authRetirementPending || accountEpoch != expectedEpoch || textQueueProof !== proof ||
                session !== proof.session || physicalGeneration != proof.physicalGeneration ||
                MaxAuthRuntime.namespace != namespace || MaxAuthRuntime.accountId != accountId) false
            else {
                textOutboxIdentity = identity
                textOutboxRuntimeDirectory = directory
                textOutboxRuntime = runtime
                true
            }
        }
        if (!installed) {
            runtime.close()
            throw IllegalStateException("Аккаунт MAX изменился")
        }
        return runtime
    }

    private fun armTextOutboxForNewSend(expectedEpoch: Long) {
        val result = MaxAuthRuntime.serialized { owner ->
            check(accountEpoch == expectedEpoch && !authRetirementPending) { "Аккаунт MAX изменился" }
            val state = owner.view()
            check(state.phase == MaxAuthOwnershipPhase.ACTIVE) {
                if (state.phase == MaxAuthOwnershipPhase.RECOVERY_REQUIRED) "Подтвердите восстановление очереди перед отправкой" else "Вход MAX недоступен"
            }
            val armed = state.queueEligible || owner.armQueue()
            val publication = MaxAuthRuntime.preparePublication(owner)
            synchronized(authAdmissionLock) {
                if (accountEpoch != expectedEpoch || authRetirementPending) return@serialized false to publication
                if (armed || publication.view?.phase == MaxAuthOwnershipPhase.BLOCKED) {
                    MaxAuthRuntime.publish(publication)
                    if (!armed && publication.view?.phase == MaxAuthOwnershipPhase.BLOCKED) {
                        authorized = false
                        textQueueProof = null
                    }
                }
            }
            armed to publication
        }
        check(result.first && result.second.view?.queueEligible == true) {
            if (result.second.view?.phase == MaxAuthOwnershipPhase.BLOCKED) "Хранилище очереди заблокировано" else "Очередь сообщений недоступна"
        }
    }

    private fun isCurrentTextQueueProof(proof: TextQueueProof): Boolean = synchronized(authAdmissionLock) {
        !authRetirementPending && accountEpoch == proof.epoch && session === proof.session &&
            physicalGeneration == proof.physicalGeneration && textQueueProof === proof && authorized
    }

    private fun drainTextOutbox(runtime: MaxOutboxRuntime) {
        if (!authorized || !healthy(session) || MaxAuthRuntime.cachedView()?.queueEligible != true) return
        val rows = runtime.snapshot().filter { it.status == MaxOutboxStatus.QUEUED }
        rows.forEach { dispatchTextOutbox(runtime, it.key) }
        if (rows.any { it.intent.attachments.isNotEmpty() }) runCatching { sweepCurrentOutboxMedia(runtime) }
    }

    private fun sweepCurrentOutboxMedia(runtime: MaxOutboxRuntime) {
        checkMediaOutboxOwner(runtime)
        val directory = textOutboxRuntimeDirectory ?: return
        check(directory.name == runtime.namespace) { "Очередь принадлежит другому входу" }
        sweepOutboxMedia(runtime, MaxMediaSnapshots(File(directory, "media")))
    }

    private val directTextAcks = java.util.concurrent.ConcurrentHashMap<MaxOutboxKey, MaxMessage>()

    // Confined to textOutboxWorker and held only while retrying an explicit server rejection.
    private data class OutboxMediaRetry(val key: MaxOutboxKey, val live: Session, val wire: String)
    private var outboxMediaRetry: OutboxMediaRetry? = null

    private fun dispatchTextOutbox(runtime: MaxOutboxRuntime, key: MaxOutboxKey) {
        try {
            for (attempt in 1..30) {
                runtime.dispatch(key)
                val retry = outboxMediaRetry ?: break
                if (attempt == 30 || retry.key != key) break
                Thread.sleep(1_000L)
                if (accountEpoch != runtime.accountEpoch || authRetirementPending || session !== retry.live ||
                    !healthy(retry.live) || !runtime.retryPreSend(key)) break
            }
            val sent = directTextAcks.remove(key)
            val identity = textOutboxIdentity
            if (sent != null && identity != null && key.accountId == identity.accountId && identity.epoch == accountEpoch) {
                applyConfirmedTextOutboxMessage(identity, key.chatId, sent)
            }
        } catch (error: Throwable) {
            MaxLog.e("text outbox send failed", error)
        } finally {
            outboxMediaRetry = null
        }
        notifyTextOutboxChanged(key.chatId)
    }

    @OptIn(ExperimentalStdlibApi::class)
    private fun prepareOutboxSend(
        identity: TextOutboxIdentity,
        media: MaxMediaSnapshots,
        record: MaxOutboxRecord,
    ): (MaxOutboxRecord, () -> Boolean) -> MaxOutboxTransport.Result {
        val live = synchronized(authAdmissionLock) {
            val captured = session
            check(captured != null && isOutboxSessionCurrent(identity, captured)) { "Соединение MAX изменилось" }
            pinSessionLocked(captured)
            captured
        }
        try {
            require(record.intent.attachments.size <= 10 &&
                (record.intent.attachments.size <= 1 || record.intent.attachments.all { it.kind == "PHOTO" })) {
                "Only photo albums can contain multiple outbox attachments"
            }
            val scheduledAt = record.intent.scheduledAt
            val attachmentsToSend = record.intent.attachments
            val attachment = attachmentsToSend.singleOrNull()
            val retry = outboxMediaRetry
            outboxMediaRetry = null
            check(retry == null || (retry.live === live && retry.key == record.key)) { "Соединение MAX изменилось" }
            val wire = retry?.wire ?: run {
                val elements = record.intent.elementsJson?.let(::JSONArray) ?: JSONArray()
                val attachments = JSONArray()
                if (attachment?.kind == "STICKER") {
                    val stickerId = checkNotNull(attachment.stickerId)
                    require(stickerId > 0L)
                    attachments.put(JSONObject().put("_type", "STICKER").put("stickerId", stickerId))
                } else {
                    attachmentsToSend.forEach { item ->
                        val data = media.resolve(identity.accountId, item.localRef).readBytes()
                        attachments.put(uploadMediaAttachment(item.kind, item.fileName, data, identity.epoch, live,
                            item.durationMs, item.wave?.hexToByteArray()))
                    }
                }
                val payload = MaxMessagePayloads.message(record.key.chatId, record.key.cid, record.intent.text,
                    elements, attachments, record.intent.replyId, scheduledAt)
                if (attachmentsToSend.any { it.kind in setOf("VIDEO", "AUDIO") }) {
                    payload.getJSONObject("message").put("isLive", false).put("detectShare", false)
                }
                payload.toString()
            }
            return { flight, finalAdmission -> sendPreparedOutbox(identity, live, flight, wire, finalAdmission) }
        } finally {
            unpinSession(live)
        }
    }

    private fun isOutboxSessionCurrent(identity: TextOutboxIdentity, live: Session): Boolean =
        session === live && authorized && healthy(live) && !authRetirementPending &&
            accountEpoch == identity.epoch && MaxAuthRuntime.namespace == identity.namespace &&
            MaxAuthRuntime.accountId == identity.accountId

    private fun sendPreparedOutbox(
        identity: TextOutboxIdentity,
        live: Session,
        record: MaxOutboxRecord,
        wire: String,
        finalAdmission: () -> Boolean,
    ): MaxOutboxTransport.Result {
        val scheduledAt = record.intent.scheduledAt
        synchronized(authAdmissionLock) {
            if (!isOutboxSessionCurrent(identity, live) ||
                (scheduledAt != null && scheduledAt <= System.currentTimeMillis()) || !finalAdmission()) {
                return MaxOutboxTransport.Result(false)
            }
            pinSessionLocked(live)
        }
        try {
            val answer = try {
                JSONObject(live.blocking.requestJson(OP_MSG_SEND, wire))
            } catch (error: ru.kolibri.KolibriException) {
                if (record.intent.attachments.any { it.kind in setOf("VIDEO", "ROUND_VIDEO", "AUDIO") } &&
                    error.message?.contains("errors.process.attachment.video.not.ready") == true) {
                    outboxMediaRetry = OutboxMediaRetry(record.key, live, wire)
                    return MaxOutboxTransport.Result(true, rejectedBeforeDelivery = true)
                }
                throw error
            }
            check(session === live && accountEpoch == identity.epoch && !authRetirementPending) {
                "Результат отправки неизвестен; проверьте чат"
            }
            val message = MaxTextOutboxSupport.normalizeRpcAck(answer.optJSONObject("message"), record, identity.accountId, System.currentTimeMillis())
                ?: throw IllegalStateException("Результат отправки неизвестен; проверьте чат")
            if (scheduledAt == null) directTextAcks[record.key] = message
            return MaxOutboxTransport.Result(true, message.id)
        } finally {
            unpinSession(live)
        }
    }

    private fun applyConfirmedTextOutboxMessage(identity: TextOutboxIdentity, chatId: Long, message: MaxMessage) {
        val accepted = synchronized(authAdmissionLock) {
            if (authRetirementPending || accountEpoch != identity.epoch || MaxAuthRuntime.namespace != identity.namespace ||
                MaxAuthRuntime.accountId != identity.accountId || message.senderId != identity.accountId || message.id <= 0L) false
            else {
                chatById(chatId)?.let { chat -> if (chat.lastMessage == null || chat.lastMessage!!.time <= message.time) chat.lastMessage = message }
                true
            }
        }
        if (accepted) forEachListener { it.onNewMessage(chatId, message) }
    }

    private fun correlateTextOutboxPush(chatId: Long, message: MaxMessage, live: Session, generation: Long, epoch: Long) {
        if (message.senderId == 0L || message.id <= 0L || message.cid == 0L) return
        val identity = textOutboxIdentity ?: return
        if (identity.epoch != epoch || identity.accountId != message.senderId || session !== live || physicalGeneration != generation) return
        try {
            textOutboxWorker.execute {
                if (!isCurrentLogin(live, generation, epoch) || MaxAuthRuntime.namespace != identity.namespace) return@execute
                val runtime = textOutboxRuntime ?: return@execute
                val row = runCatching { runtime.snapshot().firstOrNull {
                    it.key == MaxOutboxKey(identity.accountId, chatId, message.cid)
                } }.getOrNull() ?: return@execute
                if (row.status !in setOf(MaxOutboxStatus.IN_FLIGHT, MaxOutboxStatus.DELIVERY_UNKNOWN) ||
                    message.isService || message.attaches.map { attachment ->
                        if (attachment.isVideo && attachment.raw.opt("videoType") is Number &&
                            attachment.raw.optInt("videoType", -1) == 1) "ROUND_VIDEO" else attachment.type
                    } != row.intent.attachments.map { it.kind } || message.forwardFrom != null ||
                    message.forwardSenderId != 0L || message.scheduledAt != row.intent.scheduledAt ||
                    message.text != row.intent.text || message.reply?.messageId != row.intent.replyId) return@execute
                if (runtime.namespace == identity.namespace && runtime.accountId == identity.accountId && runtime.accountEpoch == identity.epoch &&
                    runtime.correlateVerifiedSelf(message.senderId, chatId, message.cid, message.id, epoch)) {
                    notifyTextOutboxChanged(chatId)
                }
            }
        } catch (_: Throwable) { }
    }

    private fun notifyTextOutboxChanged(chatId: Long) = forEachListener { it.onTextOutboxChanged(chatId) }

    fun sendMessage(chatId: Long, local: MaxMessage, replyTo: Long?, onResult: (MaxMessage?, Throwable?) -> Unit) {
        io {
            try {
                val message = JSONObject()
                    .put("cid", local.cid)
                    .put("text", local.text)
                    .put("elements", JSONArray(local.elements.toString()))
                    .put("attaches", JSONArray())
                if (replyTo != null && replyTo != 0L) {
                    message.put("link", JSONObject().put("type", "REPLY").put("chatId", chatId).put("messageId", replyTo))
                }
                onResult(send(chatId, message), null)
            } catch (e: Throwable) {
                MaxLog.e("sendMessage failed", e)
                onResult(null, e)
            }
        }
    }

    /**
     * Опкод 64. Вложение после загрузки сервер обрабатывает не сразу и отвечает ошибкой
     * «…not.ready» — как Komet, повторяем раз в секунду, не больше 30 раз. Текст ошибки
     * содержит её ключ (`errors.process.attachment.video.not.ready`), поэтому проверяем
     * по нему: у голосового и видео ключ один и тот же.
     */
    private fun send(chatId: Long, message: JSONObject): MaxMessage? {
        val payload = JSONObject().put("chatId", chatId).put("message", message).put("notify", true)
        var attempt = 0
        while (true) {
            try {
                val answer = JSONObject(request(OP_MSG_SEND, payload))
                val sent = MaxMessage.parse(answer.optJSONObject("message"))
                if (sent != null) onSent(chatId, sent)
                return sent
            } catch (e: Throwable) {
                if (!(e.message ?: "").contains("not.ready") || ++attempt >= 30) {
                    MaxLog.e("отправка: попыток $attempt, ответ сервера: ${MaxLog.describe(e)}")
                    throw e
                }
                if (attempt == 1 || attempt % 10 == 0) {
                    MaxLog.i("отправка: вложение ещё не готово, попытка $attempt")
                }
                Thread.sleep(1_000L)
            }
        }
    }

    /** Своё отправленное сообщение поднимает чат наверх, как входящее. */
    private fun onSent(chatId: Long, message: MaxMessage) {
        val existing = chatById(chatId)
        if (existing == null) {
            fetchChat(chatId)
            return
        }
        existing.lastMessage = message
        chats = (listOf(existing) + chats.filter { it.id != chatId })
        chatsChanged()
    }

    /** Правка своего сообщения (опкод 67), как у Komet. */
    fun editMessage(chatId: Long, messageId: Long, text: String, elements: JSONArray = JSONArray(), onResult: (Throwable?) -> Unit) {
        val epoch = accountEpoch
        val capturedElements = JSONArray(elements.toString())
        io {
            try {
                val payload = JSONObject()
                    .put("messageId", messageId)
                    .put("chatId", chatId)
                    .put("elements", capturedElements)
                    .put("text", text)
                requestOnce(OP_MSG_EDIT, payload, epoch)
                onResult(null)
            } catch (e: Throwable) {
                MaxLog.e("editMessage failed", e)
                onResult(e)
            }
        }
    }

    /** Удаление (опкод 66): у себя или у всех. */
    fun deleteMessages(chatId: Long, ids: List<Long>, forEveryone: Boolean, onResult: (Throwable?) -> Unit) {
        val epoch = accountEpoch
        val cache = MaxCache.capture(MaxAuthRuntime.namespace)
        val selected = ids.toList()
        io {
            try {
                val payload = JSONObject()
                    .put("messageIds", JSONArray(selected))
                    .put("chatId", chatId)
                    .put("forMe", !forEveryone)
                    .put("itemType", "REGULAR")
                requestOnce(OP_MSG_DELETE, payload, epoch)
                publishDeletedMessages(chatId, selected, epoch, cache)
                onResult(null)
            } catch (e: Throwable) {
                MaxLog.e("deleteMessages failed", e)
                onResult(e)
            }
        }
    }

    private fun publishDeletedMessages(chatId: Long, ids: List<Long>, epoch: Long, cache: MaxCache.Handle?) {
        val confirmed = ids.filter { it > 0L }.toSet()
        if (confirmed.isEmpty()) return
        cache?.removeHistoryMessages(chatId, confirmed)
        val previewCleared = synchronized(authAdmissionLock) {
            if (accountEpoch != epoch || authRetirementPending) return
            val chat = chatById(chatId)
            if (chat?.lastMessage?.id in confirmed) {
                chat?.lastMessage = null
                true
            } else false
        }
        forEachListener { it.onMessagesDeleted(chatId, confirmed.toList()) }
        if (previewCleared) chatsChanged()
    }

    /** Пересылка (опкод 64 со ссылкой FORWARD), как у Komet. */
    fun forwardMessage(targetChatId: Long, sourceChatId: Long, messageId: Long, onResult: (Throwable?) -> Unit) {
        val epoch = accountEpoch
        io {
            try {
                val message = JSONObject()
                    .put("isLive", false)
                    .put("detectShare", false)
                    .put("elements", JSONArray())
                    .put("attaches", JSONArray())
                    .put("cid", -System.currentTimeMillis())
                    .put("link", JSONObject().put("type", "FORWARD").put("chatId", sourceChatId).put("messageId", messageId))
                val payload = JSONObject().put("chatId", targetChatId).put("message", message).put("notify", true)
                val answer = JSONObject(requestOnce(OP_MSG_SEND, payload, epoch))
                val sent = MaxMessage.parse(answer.optJSONObject("message"))?.takeIf { it.id > 0L }
                    ?: error("Не удалось подтвердить пересылку. Проверьте чат")
                val updated = synchronized(authAdmissionLock) {
                    val chat = chatById(targetChatId)
                    if (accountEpoch != epoch || authRetirementPending || chat == null ||
                        (chat.lastMessage?.time ?: Long.MIN_VALUE) > sent.time) false else {
                        chat.lastMessage = sent
                        chats = listOf(chat) + chats.filter { it.id != targetChatId }
                        true
                    }
                }
                if (updated) chatsChanged()
                onResult(null)
            } catch (e: Throwable) {
                MaxLog.e("forwardMessage failed", e)
                onResult(e)
            }
        }
    }

    private var lastTypingSent = 0L

    /** «Печатает…» для собеседника (опкод 65), не чаще раза в 4 секунды. */
    fun sendTyping(chatId: Long) {
        val now = System.currentTimeMillis()
        if (now - lastTypingSent < 4_000L || !healthy(session)) return
        lastTypingSent = now
        io { request(OP_MSG_TYPING, JSONObject().put("chatId", chatId).put("type", "TEXT")) }
    }

    // ---- реакции, закрепы, поиск ----

    /**
     * Реакция на сообщение (опкод 178 `{chatId, messageId, reaction {reactionType: EMOJI, id}}`),
     * снятие — опкод 179. В ответе `reactionInfo`; сверено с Komet (messages.dart).
     */
    fun setReaction(chatId: Long, messageId: Long, emoji: String?, onResult: (MaxReactions?, Throwable?) -> Unit) {
        val key = chatId to messageId
        val sequence = reactionSequence.incrementAndGet()
        val epoch = accountEpoch
        reactionRequests[key] = sequence
        io {
            try {
                val payload = JSONObject().put("chatId", chatId).put("messageId", messageId)
                val answer = if (emoji == null) {
                    JSONObject(requestOnce(OP_MSG_CANCEL_REACTION, payload, epoch))
                } else {
                    payload.put("reaction", JSONObject().put("reactionType", "EMOJI").put("id", emoji))
                    JSONObject(requestOnce(OP_MSG_REACTION, payload, epoch))
                }
                val info = MaxReactions.parse(answer.optJSONObject("reactionInfo"), emoji)
                if (accountEpoch != epoch || reactionRequests[key] != sequence) return@io
                onResult(info, null)
            } catch (e: Throwable) {
                if (accountEpoch != epoch || reactionRequests[key] != sequence) return@io
                MaxLog.e("setReaction failed", e)
                onResult(null, e)
            } finally {
                reactionRequests.remove(key, sequence)
            }
        }
    }

    /** Закрепить (или открепить при [messageId] = 0) — опкод 55 с `pinMessageId`, как у Komet. */
    fun pinMessage(chatId: Long, messageId: Long, notify: Boolean, onResult: (Throwable?) -> Unit) {
        io {
            try {
                val payload = JSONObject().put("chatId", chatId).put("notifyPin", notify).put("pinMessageId", messageId)
                val answer = JSONObject(request(OP_CHAT_UPDATE, payload))
                if (!applyChat(answer.optJSONObject("chat"))) {
                    chatById(chatId)?.let { chat ->
                        chat.pinned = if (messageId == 0L) null else chat.pinned
                        chatsChanged()
                    }
                }
                onResult(null)
            } catch (e: Throwable) {
                MaxLog.e("pinMessage failed", e)
                onResult(e)
            }
        }
    }

    internal data class GlobalSearchHit(val chatId: Long, val message: MaxMessage)

    internal fun approveWebSession(link: String, epoch: Long, onResult: (Boolean) -> Unit) {
        scope.launch {
            val success = try {
                val approved = MaxWebQrLink.parse(link) ?: error("Invalid MAX web login link")
                check(accountEpoch == epoch && !authRetirementPending)
                ensureOnline()
                val live = session ?: error("MAX session unavailable")
                requestOnce(OP_PING, JSONObject().put("interactive", true), epoch, live)
                requestOnce(OP_SESSIONS_INFO, JSONObject(), epoch, live)
                kotlinx.coroutines.delay(300)
                requestOnce(OP_AUTH_QR_APPROVE, JSONObject().put("qrLink", approved), epoch, live)
                true
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
            onResult(success)
        }
    }

    internal fun resolveVisibleChat(chatId: Long, epoch: Long, onResult: (MaxChat?) -> Unit) {
        io {
            val chat = try {
                val payload = JSONObject().put("chatIds", JSONArray().put(chatId))
                MaxChat.parseList(JSONObject(requestOnce(OP_CHAT_INFO, payload, epoch)).optJSONArray("chats"))
                    .firstOrNull { it.id == chatId }
            } catch (_: Exception) { null }
            val resolved = synchronized(authAdmissionLock) {
                if (accountEpoch != epoch || authRetirementPending) null
                else chat?.also { foreign[it.id] = it }
            }
            onResult(resolved)
        }
    }

    internal suspend fun searchAllMessages(query: String, epoch: Long): List<GlobalSearchHit> =
        kotlinx.coroutines.withContext(Dispatchers.IO) {
            val payload = JSONObject().put("query", query).put("count", 50)
            val rows = JSONObject(requestOnce(OP_CHAT_SEARCH, payload, epoch)).optJSONArray("result")
                ?: return@withContext emptyList()
            (0 until rows.length()).mapNotNull { index ->
                val row = rows.optJSONObject(index) ?: return@mapNotNull null
                val chatId = row.optLong("chatId").takeIf { it != 0L } ?: return@mapNotNull null
                val message = MaxMessage.parse(row.optJSONObject("message"))?.takeIf { it.id > 0L }
                    ?: return@mapNotNull null
                GlobalSearchHit(chatId, message)
            }.distinctBy { it.chatId to it.message.id }.sortedByDescending { it.message.time }
        }

    /** Поиск по сообщениям чата — опкод 73 `{chatId, query, count}`, ответ `result [{message}]`. */
    fun searchMessages(chatId: Long, query: String, onResult: (List<MaxMessage>?, Throwable?) -> Unit) {
        io {
            try {
                val answer = JSONObject(request(OP_MSG_SEARCH, JSONObject().put("chatId", chatId).put("query", query).put("count", 50)))
                val raw = answer.optJSONArray("result")
                val out = ArrayList<MaxMessage>()
                if (raw != null) for (i in 0 until raw.length()) {
                    MaxMessage.parse(raw.optJSONObject(i)?.optJSONObject("message"))?.let { out.add(it) }
                }
                out.sortByDescending { it.time }
                resolveMissing(out.map { it.senderId })
                onResult(out, null)
            } catch (e: Throwable) {
                MaxLog.e("searchMessages failed", e)
                onResult(null, e)
            }
        }
    }

    // ---- действия с чатами, аккаунт, контакты (сверено с Komet) ----

    /** Без звука навсегда или включить: опкод 22 `{settings: {chats: {id: {dontDisturbUntil}}}}`. */
    fun setMuted(chatId: Long, muted: Boolean, onResult: (Throwable?) -> Unit) = call(onResult) {
        val until = if (muted) -1L else 0L
        val chatsCfg = JSONObject().put(chatId.toString(), JSONObject().put("dontDisturbUntil", until))
        request(OP_CONFIG, JSONObject().put("settings", JSONObject().put("chats", chatsCfg)))
        mutes[chatId] = until
        chatsChanged()
    }

    /** Очистить историю: опкод 54 `{chatId, lastEventTime, forAll}`. */
    fun clearHistory(chatId: Long, forAll: Boolean, onResult: (Throwable?) -> Unit) = call(onResult) {
        val epoch = accountEpoch
                val namespace = MaxAuthRuntime.namespace
                val cache = MaxCache.capture(namespace)
        val chat = chatById(chatId)
        request(OP_CHAT_CLEAR, JSONObject().put("chatId", chatId).put("lastEventTime", chat?.sortTime ?: System.currentTimeMillis()).put("forAll", forAll))
        chat?.lastMessage = null
        chat?.unread = 0
        check(epoch == accountEpoch && !authRetirementPending) { "Аккаунт MAX изменился" }
        cache?.saveHistory(chatId, JSONArray())
        chatsChanged()
    }

    /** Удалить чат: опкод 52 `{chatId, lastEventTime, forAll}`. */
    fun deleteChat(chatId: Long, forAll: Boolean, onResult: (Throwable?) -> Unit) = call(onResult) {
        val chat = chatById(chatId)
        request(OP_CHAT_DELETE, JSONObject().put("chatId", chatId).put("lastEventTime", chat?.sortTime ?: System.currentTimeMillis()).put("forAll", forAll))
        chats = chats.filter { it.id != chatId }
        leftChats.add(chatId)
        chatsChanged()
    }

    /** Отметить чат прочитанным до последнего сообщения. */
    fun markChatRead(chatId: Long) {
        val chat = chatById(chatId) ?: return
        val last = chat.lastMessage ?: return
        markRead(chatId, last)
    }

    /** Своё имя: опкод 16 `{firstName, lastName}`, в ответе profile.contact. */
    fun updateProfileName(firstName: String, lastName: String, onResult: (Throwable?) -> Unit) = call(onResult) {
        val answer = JSONObject(request(OP_PROFILE, JSONObject().put("firstName", firstName).put("lastName", lastName)))
        applyProfile(answer)
    }

    /** Своя аватарка: адрес опкодом 80 `{count: 1, profile: true}`, загрузка, опкод 16 `{photoToken, avatarType}`. */
    fun updateProfilePhoto(data: ByteArray, onResult: (Throwable?) -> Unit) = call(onResult) {
        val urlAnswer = JSONObject(request(OP_PHOTO_UPLOAD, JSONObject().put("count", 1).put("profile", true)))
        val url = urlAnswer.optString("url", "").ifEmpty { throw IllegalStateException("сервер не выдал адрес загрузки") }
        val live = session ?: throw IllegalStateException("нет соединения с MAX")
        val result = live.blocking.uploadPhoto(url, data, "avatar.jpg")
        if (result.status != 200) throw IllegalStateException("фото не загрузилось: ${result.status}")
        val token = photoToken(String(result.body, Charsets.UTF_8)) ?: throw IllegalStateException("сервер не вернул токен фото")
        val answer = JSONObject(request(OP_PROFILE, JSONObject().put("photoToken", token).put("avatarType", "USER_AVATAR")))
        // Invalidate old avatar URL before applying new profile
        val oldAvatarUrl = MaxContacts.get(MaxStore.accountId)?.avatarUrl
        applyProfile(answer, oldAvatarUrl)
    }

    /** Удалить выбранное фото профиля: опкод 43 `{photoId}`, ответ должен содержать профиль и контакт. */
    fun removeProfilePhoto(photoId: Long, onResult: (Long?, Throwable?) -> Unit) {
        if (photoId <= 0L) {
            onResult(null, IllegalArgumentException("Некорректный идентификатор фото"))
            return
        }
        val account = MaxStore.accountId
        val epoch = accountEpoch
        io {
            try {
                check(account > 0L && account == MaxStore.accountId && epoch == accountEpoch && !authRetirementPending) {
                    "Аккаунт MAX изменился"
                }
                val oldAvatarUrl = MaxContacts.get(MaxStore.accountId)?.avatarUrl
                val answer = JSONObject(requestOnce(OP_REMOVE_CONTACT_PHOTO, JSONObject().put("photoId", photoId), epoch))
                check(account == MaxStore.accountId && epoch == accountEpoch && !authRetirementPending) {
                    "Аккаунт MAX изменился"
                }
                val profile = answer.optJSONObject("profile")
                    ?: throw IllegalStateException("Сервер не подтвердил удаление фото")
                val contact = profile.optJSONObject("contact")
                    ?: throw IllegalStateException("Сервер не подтвердил удаление фото")
                applyProfile(answer, oldAvatarUrl)
                onResult(contact.optLong("photoId", 0L).takeIf { it > 0L }, null)
            } catch (e: Throwable) {
                MaxLog.e("removeProfilePhoto failed", e)
                onResult(null, e)
            }
        }
    }

    private fun applyProfile(answer: JSONObject, oldAvatarUrl: String? = null) {
        val profile = answer.optJSONObject("profile") ?: return
        MaxContact.parse(profile.optJSONObject("contact") ?: profile)?.let {
            MaxContacts.put(it)
            // Invalidate both old and new avatar URLs from cache
            oldAvatarUrl?.let { MaxImages.forget(it) }
            it.avatarUrl?.let { MaxImages.forget(it) }
        }
        forEachListener { it.onContactsChanged() }
    }

    class SessionInfo(val client: String, val location: String, val current: Boolean, val time: Long, val info: String)

    @Volatile private var privacyConfig: JSONObject? = null

    fun privacySettings(): JSONObject? = privacyConfig?.let { JSONObject(it.toString()) }

    fun updatePrivacy(key: String, value: Any, onResult: (JSONObject?, Throwable?) -> Unit) {
        io {
            try {
                val changes = JSONObject().put(key, value)
                val answer = JSONObject(request(OP_CONFIG, JSONObject().put("settings", JSONObject().put("user", changes))))
                val user = answer.optJSONObject("user") ?: throw IllegalStateException("Сервер не подтвердил настройки")
                val merged = privacySettings() ?: JSONObject()
                user.keys().forEach { merged.put(it, user.get(it)) }
                privacyConfig = merged
                onResult(JSONObject(merged.toString()), null)
            } catch (_: Throwable) {
                // Не включаем сырой ответ сервера в пользовательскую диагностику.
                onResult(null, IllegalStateException("Не удалось сохранить настройки конфиденциальности"))
            }
        }
    }

    data class TwoFactorPanel(val trackId: String, val enabled: Boolean, val hint: String?, val email: String?)

    private val securityTracks = java.util.concurrent.ConcurrentHashMap<String, Session>()

    private fun securityRequest(track: String, opcode: Int, payload: JSONObject): String {
        val live = securityTracks[track] ?: throw IllegalStateException("Откройте настройки пароля заново")
        require(session === live && healthy(live)) { "Соединение изменилось. Откройте настройки пароля заново" }
        // Не переподключаемся и не повторяем операции смены защиты автоматически.
        val response = live.blocking.requestJson(opcode, payload.toString())
        require(session === live && securityTracks[track] === live) { "Соединение изменилось" }
        return response
    }

    /** Пароли/коды не передаются в note/MaxLog и не сохраняются на диск. */
    fun twoFactorPanel(onResult: (TwoFactorPanel?, Throwable?) -> Unit) {
        io {
            try {
                ensureOnline()
                val live = session ?: throw IllegalStateException()
                val track = JSONObject(live.blocking.requestJson(112, JSONObject().put("type", 0).toString())).optString("trackId", "")
                require(track.isNotEmpty())
                securityTracks.clear()
                securityTracks[track] = live
                val password = JSONObject(securityRequest(track, 104, JSONObject().put("trackId", track))).optJSONObject("password")
                    ?: throw IllegalStateException()
                onResult(TwoFactorPanel(track, password.optBoolean("enabled", false),
                    password.optString("hint", "").ifEmpty { null }, password.optString("email", "").ifEmpty { null }), null)
            } catch (_: Throwable) { onResult(null, IllegalStateException("Не удалось получить состояние облачного пароля")) }
        }
    }

    fun checkTwoFactor(track: String, password: String, onResult: (Throwable?) -> Unit) {
        io {
            try {
                validateSecurityResponse(securityRequest(track, 113, JSONObject().put("trackId", track).put("password", password)))
                onResult(null)
            } catch (_: Throwable) { onResult(IllegalStateException("Пароль не принят или соединение прервано")) }
        }
    }

    private fun validateSecurityResponse(raw: String) {
        // Komet допускает пустой payload при успешной проверке пароля/подсказки.
        val value = raw.trim()
        if (value.isEmpty() || value == "null") return
        require(!JSONObject(value).has("error"))
    }

    fun prepareTwoFactor(track: String, password: String, hint: String?, onResult: (Throwable?) -> Unit) {
        io {
            try {
                validateSecurityResponse(securityRequest(track, 107, JSONObject().put("trackId", track).put("password", password)))
                if (hint != null) validateSecurityResponse(securityRequest(track, 108, JSONObject().put("trackId", track).put("hint", hint)))
                onResult(null)
            } catch (_: Throwable) { onResult(IllegalStateException("Пароль или подсказка не приняты. Проверьте соединение и начните заново")) }
        }
    }

    fun verifyRecoveryEmail(track: String, email: String, onResult: (Int?, Throwable?) -> Unit) {
        io {
            try {
                val answer = JSONObject(securityRequest(track, 109, JSONObject().put("trackId", track).put("email", email)))
                require(!answer.has("error"))
                onResult(answer.optInt("blockingDuration", 60), null)
            } catch (_: Throwable) { onResult(null, IllegalStateException("Не удалось отправить код на почту")) }
        }
    }

    fun checkRecoveryCode(track: String, code: String, onResult: (Throwable?) -> Unit) {
        io {
            try {
                val answer = JSONObject(securityRequest(track, 110, JSONObject().put("trackId", track).put("verifyCode", code)))
                require(!answer.has("error") && answer.optString("email", "").isNotEmpty())
                onResult(null)
            } catch (_: Throwable) { onResult(IllegalStateException("Код не принят или истёк")) }
        }
    }

    fun saveTwoFactor(track: String, password: String?, hint: String?, changing: Boolean,
                      withEmail: Boolean, remove: Boolean = false, emailOnly: Boolean = false, onResult: (Throwable?) -> Unit) {
        io {
            try {
                val payload = MaxSecurityPayloads.commit(track, password, hint, changing, withEmail, remove, emailOnly)
                if (!remove && !emailOnly) {
                    require(!password.isNullOrEmpty())
                    if (changing) {
                        validateSecurityResponse(securityRequest(track, 107, JSONObject().put("trackId", track).put("password", password)))
                    }
                    if (hint != null) {
                        if (changing) {
                            validateSecurityResponse(securityRequest(track, 108, JSONObject().put("trackId", track).put("hint", hint)))
                        }
                    }
                }
                val raw = securityRequest(track, 111, payload)
                validateSecurityResponse(raw)
                if (raw.trim().startsWith("{")) {
                    val answer = JSONObject(raw)
                    answer.optJSONObject("profile")?.let { applyProfile(answer) }
                }
                securityTracks.remove(track)
                onResult(null)
            } catch (_: Throwable) { onResult(IllegalStateException("Сервер не подтвердил изменение облачного пароля. Проверьте состояние перед повтором")) }
        }
    }

    /** Активные сеансы: опкод 96 → `sessions [{client, location, current, time, info}]`. */
    fun sessions(onResult: (List<SessionInfo>?, Throwable?) -> Unit) {
        io {
            try {
                val raw = JSONObject(request(OP_SESSIONS_INFO, JSONObject())).optJSONArray("sessions")
                val list = ArrayList<SessionInfo>()
                if (raw != null) for (i in 0 until raw.length()) {
                    val o = raw.optJSONObject(i) ?: continue
                    list.add(SessionInfo(o.optString("client", ""), o.optString("location", ""), o.optBoolean("current", false), o.optLong("time", 0L), o.optString("info", "")))
                }
                onResult(list.sortedByDescending { it.current }, null)
            } catch (e: Throwable) {
                MaxLog.e("sessions failed", e)
                onResult(null, e)
            }
        }
    }

    /** Завершить все сеансы, кроме этого: опкод 97. */
    fun closeOtherSessions(onResult: (Throwable?) -> Unit) = call(onResult) { request(OP_SESSIONS_CLOSE, JSONObject()) }

    /** Чёрный список: опкод 36 `{status: BLOCKED, count, from}` → contacts. */
    fun blocked(onResult: (List<MaxContact>?, Throwable?) -> Unit) {
        io {
            try {
                val answer = JSONObject(request(OP_CONTACT_LIST, JSONObject().put("status", "BLOCKED").put("count", 100).put("from", 0)))
                val list = MaxContact.parseList(answer.optJSONArray("contacts"))
                MaxContacts.putAll(list)
                onResult(list, null)
            } catch (e: Throwable) {
                MaxLog.e("blocked failed", e)
                onResult(null, e)
            }
        }
    }

    /** Заблокировать или разблокировать: опкод 34 `{contactId, action: BLOCK|UNBLOCK}`. */
    fun setBlocked(contactId: Long, blocked: Boolean, onResult: (Throwable?) -> Unit) = call(onResult) {
        request(OP_CONTACT_UPDATE, JSONObject().put("contactId", contactId).put("action", if (blocked) "BLOCK" else "UNBLOCK"))
    }

    /** Новый контакт по номеру: опкод 41 `{phone: +цифры, firstName, lastName}` → contact. */
    fun addContactByPhone(phone: String, firstName: String, lastName: String, onResult: (MaxContact?, Throwable?) -> Unit) {
        io {
            try {
                val digits = phone.filter { it.isDigit() }
                if (digits.length < 5) throw IllegalStateException("неверный номер")
                val answer = JSONObject(request(OP_CONTACT_ADD_BY_PHONE, JSONObject().put("phone", "+$digits").put("firstName", firstName).put("lastName", lastName)))
                val contact = MaxContact.parse(answer.optJSONObject("contact")) ?: throw IllegalStateException("пользователь не найден")
                MaxContacts.put(contact)
                contacts = (contacts.filter { it.id != contact.id } + contact).sortedBy { it.name.lowercase() }
                forEachListener { it.onContactsChanged() }
                onResult(contact, null)
            } catch (e: Throwable) {
                MaxLog.e("addContactByPhone failed", e)
                onResult(null, e)
            }
        }
    }

    /** Добавить, переименовать, удалить контакт: опкод 34, action ADD / UPDATE / REMOVE. */
    fun updateContact(contactId: Long, action: String, firstName: String = "", lastName: String = "", onResult: (Throwable?) -> Unit) = call(onResult) {
        val payload = JSONObject().put("contactId", contactId).put("action", action)
        if (action != "REMOVE") payload.put("firstName", firstName).put("lastName", lastName)
        val answer = JSONObject(request(OP_CONTACT_UPDATE, payload))
        MaxContact.parse(answer.optJSONObject("contact"))?.let { MaxContacts.put(it) }
        contacts = when (action) {
            "REMOVE" -> contacts.filter { it.id != contactId }
            else -> {
                val fresh = MaxContacts.get(contactId)
                if (fresh == null) contacts else (contacts.filter { it.id != contactId } + fresh).sortedBy { it.name.lowercase() }
            }
        }
        forEachListener { it.onContactsChanged() }
        chatsChanged()
    }

    /** Что за ссылка: опкод 89 `{link}` → chat (группа, канал) или user.contact. */
    fun resolveLink(link: String, onResult: (MaxChat?, MaxContact?, Throwable?) -> Unit) {
        io {
            try {
                val answer = JSONObject(request(OP_LINK_INFO, JSONObject().put("link", link)))
                val chat = MaxChat.parse(answer.optJSONObject("chat"))?.also { foreign[it.id] = it }
                val user = MaxContact.parse(answer.optJSONObject("user")?.optJSONObject("contact"))?.also { MaxContacts.put(it) }
                if (chat == null && user == null) throw IllegalStateException("по ссылке ничего не найдено")
                onResult(chat, user, null)
            } catch (e: Throwable) {
                MaxLog.e("resolveLink failed", e)
                onResult(null, null, e)
            }
        }
    }

    /** Вступить в группу или канал по ссылке: опкод 57 `{link}` → chat. */
    fun joinByLink(link: String, onResult: (MaxChat?, Throwable?) -> Unit) {
        io {
            try {
                val answer = JSONObject(request(OP_CHAT_JOIN, JSONObject().put("link", link)))
                val json = answer.optJSONObject("chat") ?: throw IllegalStateException("не удалось вступить")
                applyChat(json)
                leftChats.remove(json.optLong("id", 0L))
                onResult(chatById(json.optLong("id", 0L)), null)
            } catch (e: Throwable) {
                MaxLog.e("joinByLink failed", e)
                onResult(null, e)
            }
        }
    }

    /** Запрос в фоне с результатом-ошибкой. */
    private fun call(onResult: (Throwable?) -> Unit, body: () -> Unit) {
        io {
            try {
                body()
                onResult(null)
            } catch (e: Throwable) {
                MaxLog.e("запрос не выполнен", e)
                onResult(e)
            }
        }
    }

    // ---- опросы, геопозиция, контакт (сверено с Komet) ----

    /** Свежие результаты опросов: id сообщения -> опрос. */
    val polls = java.util.concurrent.ConcurrentHashMap<Long, MaxPoll>()
    private val pollsLoading = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<Long, Boolean>())

    /** Результаты опроса: опкод 306 `{chatId, polls: [{messageId, pollId}]}` → `polls`. */
    fun loadPoll(chatId: Long, messageId: Long, pollId: Long) {
        if (messageId == 0L || pollId == 0L || !pollsLoading.add(messageId)) return
        io {
            try {
                val item = JSONObject().put("messageId", messageId).put("pollId", pollId)
                val answer = JSONObject(request(OP_POLL_UPDATES, JSONObject().put("chatId", chatId).put("polls", JSONArray().put(item))))
                answer.optJSONArray("polls")?.optJSONObject(0)?.let { MaxPoll.parse(it) }?.let { polls[messageId] = it }
                forEachListener { it.onPollChanged(chatId, messageId) }
            } catch (e: Throwable) {
                MaxLog.e("loadPoll failed", e)
            } finally {
                pollsLoading.remove(messageId)
            }
        }
    }

    /** Голос: опкод 304 `{messageId, chatId, pollId, answersIds}` → `state`. */
    fun vote(chatId: Long, messageId: Long, poll: MaxPoll, answerIds: List<Int>, onResult: (Throwable?) -> Unit) = call(onResult) {
        val payload = JSONObject().put("messageId", messageId).put("chatId", chatId).put("pollId", poll.pollId).put("answersIds", JSONArray(answerIds))
        val answer = JSONObject(request(OP_SEND_VOTE, payload))
        val state = answer.optJSONObject("state")
        if (state != null) polls[messageId] = poll.withState(state)
        forEachListener { it.onPollChanged(chatId, messageId) }
        if (state == null) loadPoll(chatId, messageId, poll.pollId)
    }

    /** Новый опрос: вложение `{_type: POLL, title, settings, answers: [{text}]}` (Komet sendPollMessage). */
    fun sendPoll(chatId: Long, title: String, answers: List<String>, multiple: Boolean, anonymous: Boolean, onResult: (MaxMessage?, Throwable?) -> Unit) {
        io {
            try {
                val attach = JSONObject()
                    .put("_type", "POLL")
                    .put("title", title)
                    .put("settings", (if (anonymous) 4 else 0) or (if (multiple) 1 else 0))
                    .put("answers", JSONArray(answers.map { JSONObject().put("text", it) }))
                onResult(send(chatId, JSONObject().put("cid", -System.currentTimeMillis()).put("attaches", JSONArray().put(attach))), null)
            } catch (e: Throwable) {
                MaxLog.e("sendPoll failed", e)
                onResult(null, e)
            }
        }
    }

    /** Геопозиция: вложение `{_type: LOCATION, latitude, longitude, zoom: 15}`. */
    fun sendLocation(chatId: Long, lat: Double, lon: Double, onResult: (MaxMessage?, Throwable?) -> Unit) {
        io {
            try {
                val attach = JSONObject().put("_type", "LOCATION").put("latitude", lat).put("longitude", lon).put("zoom", 15)
                onResult(send(chatId, JSONObject().put("cid", -System.currentTimeMillis()).put("attaches", JSONArray().put(attach))), null)
            } catch (e: Throwable) {
                MaxLog.e("sendLocation failed", e)
                onResult(null, e)
            }
        }
    }

    /** Контакт: вложение `{_type: CONTACT, contactId}`. */
    fun sendContact(chatId: Long, contactId: Long, onResult: (MaxMessage?, Throwable?) -> Unit) {
        io {
            try {
                val attach = JSONObject().put("_type", "CONTACT").put("contactId", contactId)
                onResult(send(chatId, JSONObject().put("cid", -System.currentTimeMillis()).put("attaches", JSONArray().put(attach))), null)
            } catch (e: Throwable) {
                MaxLog.e("sendContact failed", e)
                onResult(null, e)
            }
        }
    }

    // ---- папки ----

    /** Папки чатов, как у Komet: «Личные», «Новые» и т. п. Без входа — пусто. */
    @Volatile
    var folders: List<MaxFolder> = emptyList()

    /** Опкод 272 `{folderSync: 0}` → `folders`, `foldersOrder` (Komet syncFromServer). */
    fun loadFolders() {
        val live = session ?: return
        loadFolders(live, physicalGeneration, accountEpoch)
    }

    private fun loadFolders(live: Session, generation: Long, epoch: Long) {
        io {
            try {
                if (!isCurrentLogin(live, generation, epoch)) return@io
                val answer = JSONObject(live.blocking.requestJson(OP_FOLDERS_GET, JSONObject().put("folderSync", 0).toString()))
                val parsed = MaxFolder.parseList(answer.optJSONArray("folders"), answer.optJSONArray("foldersOrder"))
                    .filter { !it.isAllChats }
                val applied = synchronized(authAdmissionLock) {
                    if (authRetirementPending || !authorized || session !== live || physicalGeneration != generation || accountEpoch != epoch) false
                    else { folders = parsed; true }
                }
                if (!applied) return@io
                chatsChanged()
            } catch (e: Throwable) {
                MaxLog.e("loadFolders failed", e)
            }
        }
    }

    /** Komet FOLDERS_UPDATE: create or replace a folder; the server returns `{folder: ...}`. */
    fun saveFolder(folder: MaxFolder?, title: String, include: Set<Long>, filters: Set<Int>, favorites: List<Long> = folder?.favorites.orEmpty(), onResult: (Throwable?) -> Unit) {
        val id = folder?.id ?: java.util.UUID.randomUUID().toString()
        val epoch = accountEpoch
        val payload = JSONObject().put("id", id).put("title", title.trim())
            .put("include", JSONArray().also { a -> include.forEach(a::put) })
            .put("filters", JSONArray().also { a -> filters.forEach(a::put) })
            .put("options", JSONArray().also { a -> folder?.options?.forEach(a::put) })
            .put("favorites", JSONArray().also { a -> favorites.forEach(a::put) })
        io {
            try {
                require(title.trim().isNotEmpty()) { "Folder title is required" }
                require(title.trim().length <= 20) { "Folder title exceeds Komet's 20-character limit" }
                val answer = JSONObject(requestOnce(OP_FOLDERS_UPDATE, payload, epoch))
                val raw = answer.optJSONObject("folder") ?: throw IllegalStateException("FOLDERS_UPDATE: response has no folder")
                val parsed = MaxFolder.parse(raw) ?: throw IllegalStateException("FOLDERS_UPDATE: invalid folder")
                val applied = synchronized(authAdmissionLock) {
                    if (accountEpoch != epoch || authRetirementPending || !authorized) false
                    else {
                        val updated = folders.toMutableList()
                        val index = updated.indexOfFirst { it.id == parsed.id }
                        if (index >= 0) updated[index] = parsed else updated.add(parsed)
                        folders = updated.filterNot { it.isAllChats }
                        true
                    }
                }
                check(applied) { "MAX account changed before folder update was applied" }
                chatsChanged()
                onResult(null)
            } catch (e: Throwable) { onResult(e) }
        }
    }

    /** Komet stores folder-local pin membership and stable top order in `favorites` via FOLDERS_UPDATE; no separate folder-pin RPC is defined. */
    fun setFolderFavorite(folderId: String, chatId: Long, pinned: Boolean, onResult: (Throwable?) -> Unit) {
        val folder = folders.firstOrNull { it.id == folderId }
        if (folder == null) { onResult(IllegalStateException("Folder no longer exists")); return }
        val favorites = folder.favorites.toMutableList()
        if (pinned) { if (chatId !in favorites) favorites.add(chatId) } else favorites.remove(chatId)
        saveFolder(folder, folder.title, folder.include, folder.filters, favorites, onResult)
    }

    /** Komet FOLDERS_DELETE accepts a list of IDs. */
    fun deleteFolder(folderId: String, onResult: (Throwable?) -> Unit) {
        val epoch = accountEpoch
        io {
            try {
                val answer = JSONObject(requestOnce(OP_FOLDERS_DELETE, JSONObject().put("folderIds", JSONArray().put(folderId)), epoch))
                val serverFolders = answer.optJSONArray("folders")
                val applied = synchronized(authAdmissionLock) {
                    if (accountEpoch != epoch || authRetirementPending || !authorized) false
                    else {
                        folders = if (serverFolders != null) MaxFolder.parseList(serverFolders, answer.optJSONArray("foldersOrder")).filterNot { it.isAllChats }
                            else folders.filterNot { it.id == folderId }
                        true
                    }
                }
                check(applied) { "MAX account changed before folder deletion was applied" }
                chatsChanged()
                onResult(null)
            } catch (e: Throwable) { onResult(e) }
        }
    }

    /** Komet FOLDERS_REORDER persists the complete ordered list of folder IDs. */
    fun reorderFolders(order: List<String>, onResult: (Throwable?) -> Unit = {}) {
        if (order.isEmpty()) return
        val epoch = accountEpoch
        io {
            try {
                val answer = JSONObject(requestOnce(OP_FOLDERS_REORDER,
                    JSONObject().put("foldersOrder", JSONArray().also { a -> order.forEach(a::put) }), epoch))
                val positions = order.withIndex().associate { it.value to it.index }
                val serverFolders = answer.optJSONArray("folders")
                val applied = synchronized(authAdmissionLock) {
                    if (accountEpoch != epoch || authRetirementPending || !authorized) false
                    else {
                        folders = folders.sortedBy { positions[it.id] ?: Int.MAX_VALUE }
                        serverFolders?.let { folders = MaxFolder.parseList(it, answer.optJSONArray("foldersOrder")).filterNot { f -> f.isAllChats } }
                        true
                    }
                }
                check(applied) { "MAX account changed before folder order was applied" }
                chatsChanged()
                onResult(null)
            } catch (e: Throwable) { onResult(e) }
        }
    }

    /** Komet FOLDERS_GET_BY_ID is used to refresh server-controlled folders before editing them. */
    fun loadFolder(folderId: String, onResult: (MaxFolder?, Throwable?) -> Unit) {
        val epoch = accountEpoch
        io {
            try {
                val answer = JSONObject(requestOnce(OP_FOLDERS_GET_BY_ID, JSONObject().put("folderIds", JSONArray().put(folderId)), epoch))
                val parsed = MaxFolder.parseList(answer.optJSONArray("folders"), answer.optJSONArray("foldersOrder")).firstOrNull()
                if (parsed != null) synchronized(authAdmissionLock) {
                    if (accountEpoch == epoch && !authRetirementPending && authorized && !parsed.isAllChats) {
                        val updated = folders.toMutableList()
                        val index = updated.indexOfFirst { it.id == parsed.id }
                        if (index >= 0) updated[index] = parsed else updated.add(parsed)
                        folders = updated
                    }
                }
                chatsChanged()
                onResult(parsed, null)
            } catch (e: Throwable) { onResult(null, e) }
        }
    }

    // ---- истории ----

    private fun storiesChanged() = forEachListener { it.onStoriesChanged() }

    private val storyCacheWorker = Executors.newSingleThreadExecutor()
    private val pendingStoryMarks = HashSet<Triple<Long, MaxStoryOwner, Long>>()

    private fun persistStories(epoch: Long) {
        val namespace = synchronized(authAdmissionLock) {
            if (!isWebAppAccountCurrent(epoch)) return
            MaxAuthRuntime.namespace ?: return
        }
        storyCacheWorker.execute {
            val rows = synchronized(authAdmissionLock) {
                if (!isWebAppAccountCurrent(epoch) || MaxAuthRuntime.namespace != namespace) return@execute
                Triple(MaxStoriesStore.previewRows(), MaxStoriesStore.peerRows(), MaxStoriesStore.progressRows())
            }
            MaxCache.capture(namespace)?.let {
                it.saveStoryPreviews(rows.first)
                it.savePeerStories(rows.second)
                it.saveStoryProgress(rows.third)
            }
        }
    }

    /** Лента колец (опкод 208 `{cursor: "", count}` -> `storiesPreviews`), как Komet loadFeed. */
    fun loadStories() {
        val live = session ?: return
        loadStories(live, physicalGeneration, accountEpoch)
    }

    private fun loadStories(live: Session, generation: Long, epoch: Long) {
        io {
            try {
                if (!isCurrentLogin(live, generation, epoch)) return@io
                val answer = JSONObject(live.blocking.requestJson(OP_STORIES_LIST, JSONObject().put("cursor", "").put("count", 30).toString()))
                if (!isCurrentLogin(live, generation, epoch)) return@io
                val raw = answer.optJSONArray("storiesPreviews")
                val list = ArrayList<MaxStoryPreview>()
                if (raw != null) for (i in 0 until raw.length()) MaxStoryPreview.parse(raw.optJSONObject(i))?.let { list.add(it) }
                // Своё кольцо лента не всегда несёт — спрашиваем отдельно.
                val me = MaxStore.accountId
                if (me != 0L && list.none { it.owner.id == me }) {
                    try {
                        if (!isCurrentLogin(live, generation, epoch)) return@io
                        val own = JSONObject(live.blocking.requestJson(OP_STORIES_GET_BY_OWNER, JSONObject().put("owners", JSONArray().put(MaxStoryOwner(me, 0).toJson())).toString()))
                        if (!isCurrentLogin(live, generation, epoch)) return@io
                        own.optJSONArray("storiesPreviews")?.let { arr ->
                            for (i in 0 until arr.length()) MaxStoryPreview.parse(arr.optJSONObject(i))?.let { list.add(it) }
                        }
                        applyPeerStories(own.optJSONArray("peerStories"), live, generation, epoch)
                    } catch (ignored: Throwable) {
                    }
                }
                val applied = synchronized(authAdmissionLock) {
                    if (authRetirementPending || !authorized || session !== live || physicalGeneration != generation || accountEpoch != epoch) false
                    else { MaxStoriesStore.replaceAll(list); true }
                }
                if (!applied) return@io
                resolveMissing(list.filter { it.owner.type == 0 }.map { it.owner.id }, live, generation, epoch)
                if (!isCurrentLogin(live, generation, epoch)) return@io
                persistStories(epoch)
                storiesChanged()
            } catch (e: Throwable) {
                MaxLog.e("loadStories failed", e)
            }
        }
    }

    private fun applyPeerStories(raw: JSONArray?, live: Session? = null, generation: Long = physicalGeneration, epoch: Long = accountEpoch) {
        if (raw == null) return
        val parsed = LinkedHashMap<MaxStoryOwner, List<MaxStory>>()
        for (i in 0 until raw.length()) {
            val peer = raw.optJSONObject(i) ?: continue
            val owner = MaxStoryOwner.parse(peer.optJSONObject("owner")) ?: continue
            parsed[owner] = MaxStory.parseList(peer.optJSONArray("stories")).filter { it.owner == owner }
        }
        synchronized(authAdmissionLock) {
            if (live != null && (authRetirementPending || !authorized || session !== live || physicalGeneration != generation || accountEpoch != epoch)) return
            MaxStoriesStore.stories.putAll(parsed)
        }
    }

    /** Истории владельца целиком (опкод 210 `{owners: [{ownerId, type}]}` -> `peerStories`). */
    fun storiesOf(owner: MaxStoryOwner, expectedEpoch: Long, onResult: (List<MaxStory>?, Throwable?) -> Unit) {
        io {
            val result = runCatching {
                val live = checkNotNull(mediaSession(expectedEpoch))
                try {
                    val generation = physicalGeneration
                    val payload = JSONObject().put("owners", JSONArray().put(owner.toJson()))
                    val answer = JSONObject(mediaRequestOnce(OP_STORIES_GET_BY_OWNER, payload, expectedEpoch, live))
                    val rows = answer.optJSONArray("peerStories") ?: error("MAX не вернул истории")
                    synchronized(authAdmissionLock) {
                        checkMediaSession(expectedEpoch, live)
                        MaxStoriesStore.stories.remove(owner)
                        applyPeerStories(rows, live, generation, expectedEpoch)
                        MaxStoriesStore.stories[owner].orEmpty()
                    }.also { persistStories(expectedEpoch) }
                } finally { unpinSession(live) }
            }
            onResult(result.getOrNull(), result.exceptionOrNull())
        }
    }

    fun storyResumeIndex(owner: MaxStoryOwner, stories: List<MaxStory>): Int = MaxStoriesStore.resumeIndex(owner, stories)

    fun saveStoryProgress(owner: MaxStoryOwner, storyId: Long?, expectedEpoch: Long) {
        synchronized(authAdmissionLock) {
            if (!isWebAppAccountCurrent(expectedEpoch)) return
            MaxStoriesStore.setLastViewed(owner, storyId)
        }
        persistStories(expectedEpoch)
    }

    /** Only confirmed and not already counted views move the local read count. */
    fun markStory(story: MaxStory, expectedEpoch: Long) {
        val key = Triple(expectedEpoch, story.owner, story.id)
        synchronized(authAdmissionLock) {
            if (!isWebAppAccountCurrent(expectedEpoch) || story.id == 0L ||
                story.id in MaxStoriesStore.progress[story.owner]?.readIds.orEmpty()) return
            val index = MaxStoriesStore.stories[story.owner]?.indexOfFirst { it.id == story.id } ?: -1
            val read = MaxStoriesStore.previews.firstOrNull { it.owner == story.owner }?.read ?: 0
            if (index in 0 until read || !pendingStoryMarks.add(key)) return
        }
        io {
            try {
                val payload = JSONObject().put("owner", story.owner.toJson()).put("storyId", story.id)
                val reply = JSONObject(requestOnce(OP_STORIES_MARK, payload, expectedEpoch))
                if (reply.has("error") && !reply.isNull("error")) return@io
                val changed = synchronized(authAdmissionLock) {
                    isWebAppAccountCurrent(expectedEpoch) && MaxStoriesStore.markRead(story.owner, story.id)
                }
                if (changed) {
                    persistStories(expectedEpoch)
                    storiesChanged()
                }
            } catch (_: Exception) {
                // A failed mark is eligible for another attempt on a later viewing.
            } finally {
                synchronized(authAdmissionLock) { pendingStoryMarks.remove(key) }
            }
        }
    }

    internal fun publishStory(file: File, isVideo: Boolean, durationMs: Long, audience: Int,
                              expectedEpoch: Long, attempt: MaxStoryPublishAttempt, onResult: (Throwable?) -> Unit) {
        io {
            val result = runCatching {
                require(audience == 1 || audience == 2)
                require(file.isFile && file.length() in 1..(if (isVideo) 200L else 32L) * 1024 * 1024)
                check(!attempt.isCancelled) { "Публикация отменена" }
                val live = checkNotNull(mediaSession(expectedEpoch))
                try {
                    fun checkUpload() {
                        check(!attempt.isCancelled) { "Публикация отменена" }
                        checkMediaSession(expectedEpoch, live)
                    }
                    checkUpload()
                    val cid = System.currentTimeMillis()
                    val payload = if (isVideo) {
                        val address = JSONObject(mediaRequestOnce(OP_VIDEO_UPLOAD, MaxStoryProtocol.videoUpload(), expectedEpoch, live))
                        val info = address.optJSONArray("info")?.optJSONObject(0) ?: error("MAX не выдал адрес загрузки")
                        val body = uploadStoryVideo(info.optString("url"), file, ::checkUpload)
                        val token = MaxStoryProtocol.videoToken(body, info.opt("token") as? String)
                            ?: error("MAX не подтвердил загрузку видео")
                        MaxStoryProtocol.publishVideo(cid, token, audience, durationMs)
                    } else {
                        val address = JSONObject(mediaRequestOnce(OP_PHOTO_UPLOAD, JSONObject().put("type", 1).put("count", 1), expectedEpoch, live))
                        val url = address.optString("url").also { check(MaxWebAppProtocol.httpsOrigin(it) != null) { "MAX не выдал защищённый адрес загрузки" } }
                        checkUpload()
                        val response = live.blocking.uploadPhoto(url, file.readBytes(), "story.jpg")
                        check(response.status == 200) { "Фото не загрузилось" }
                        MaxStoryProtocol.publishPhoto(cid, photoToken(String(response.body, Charsets.UTF_8))
                            ?: error("MAX не подтвердил загрузку фото"), audience)
                    }
                    val wire = payload.toString()
                    synchronized(authAdmissionLock) {
                        checkMediaSession(expectedEpoch, live)
                        check(attempt.tryCommit()) { "Публикация отменена" }
                    }
                    val answer = JSONObject(live.blocking.requestJson(OP_STORIES_SEND, wire))
                    val preview = MaxStoryPreview.parse(answer.optJSONObject("storiesPreview"))
                    val sent = MaxStory.parseList(answer.optJSONArray("stories"))
                    check(!answer.has("error") || answer.isNull("error")) { "MAX отклонил публикацию" }
                    check(preview != null || sent.isNotEmpty()) { "MAX не подтвердил публикацию" }
                    synchronized(authAdmissionLock) {
                        checkMediaSession(expectedEpoch, live)
                        preview?.let(MaxStoriesStore::apply)
                        sent.groupBy { it.owner }.forEach { (owner, stories) ->
                            MaxStoriesStore.stories[owner] = ((MaxStoriesStore.stories[owner] ?: emptyList()) + stories)
                                .distinctBy { it.id }.sortedBy { it.time }
                        }
                    }
                    persistStories(expectedEpoch)
                    storiesChanged()
                    loadStories()
                } finally {
                    unpinSession(live)
                }
            }
            onResult(result.exceptionOrNull())
        }
    }

    /** Story upload is a single fixed-length POST, not the chunked chat video endpoint. */
    private fun uploadStoryVideo(url: String, file: File, checkUpload: () -> Unit): String {
        check(MaxWebAppProtocol.httpsOrigin(url) != null) { "MAX не выдал защищённый адрес загрузки" }
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            val size = file.length()
            connection.instanceFollowRedirects = false
            connection.requestMethod = "POST"
            connection.connectTimeout = 30_000
            connection.readTimeout = 120_000
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/octet-stream")
            connection.setRequestProperty("Content-Disposition", "attachment; filename=${System.currentTimeMillis() and 0x7FFFFFFF}")
            connection.setRequestProperty("Content-Range", "bytes 0-${size - 1}/$size")
            connection.setRequestProperty("Connection", "close")
            connection.setFixedLengthStreamingMode(size)
            checkUpload()
            connection.outputStream.use { out ->
                file.inputStream().use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        checkUpload()
                        val count = input.read(buffer)
                        if (count < 0) break
                        out.write(buffer, 0, count)
                    }
                }
            }
            checkUpload()
            check(connection.responseCode == 200) { "Видео не загрузилось" }
            return connection.inputStream.reader(Charsets.UTF_8).use { reader ->
                val answer = CharArray(64 * 1024)
                var len = 0
                while (len < answer.size) {
                    val count = reader.read(answer, len, answer.size - len)
                    if (count < 0) return@use String(answer, 0, len)
                    len += count
                }
                error("Слишком большой ответ загрузки")
            }
        } finally {
            connection.disconnect()
        }
    }

    // ---- группы ----

    /** Свежий объект чата из ответа сервера заменяет наш. */
    private fun applyChat(json: JSONObject?): Boolean {
        val fresh = MaxChat.parse(json) ?: return false
        val old = chatById(fresh.id)
        if (fresh.lastMessage == null) fresh.lastMessage = old?.lastMessage
        if (old != null) fresh.unread = old.unread
        chats = (listOf(fresh) + chats.filter { it.id != fresh.id }).sortedByDescending { it.sortTime }
        chatsChanged()
        return true
    }

    /**
     * Новая группа: опкод 64 без chatId, вложение CONTROL `{event: new, chatType: CHAT,
     * title, userIds}`; в ответе `chat`. Как у Komet (_createChat).
     */
    fun createGroup(title: String, userIds: List<Long>, onResult: (MaxChat?, Throwable?) -> Unit) {
        createChat(title, userIds, false, onResult)
    }

    fun createChannel(title: String, onResult: (MaxChat?, Throwable?) -> Unit) {
        createChat(title, emptyList(), true, onResult)
    }

    private fun createChat(title: String, userIds: List<Long>, channel: Boolean, onResult: (MaxChat?, Throwable?) -> Unit) {
        io {
            try {
                val control = JSONObject()
                    .put("_type", "CONTROL")
                    .put("event", "new")
                    .put("chatType", if (channel) "CHANNEL" else "CHAT")
                    .put("title", title)
                    .put("userIds", JSONArray(userIds))
                val payload = JSONObject()
                    .put("message", JSONObject().put("cid", System.currentTimeMillis()).put("attaches", JSONArray().put(control)))
                    .put("notify", true)
                val answer = JSONObject(request(OP_MSG_SEND, payload))
                val json = answer.optJSONObject("chat") ?: throw IllegalStateException("сервер не вернул чат")
                applyChat(json)
                onResult(chatById(json.optLong("id", 0L)), null)
            } catch (e: Throwable) {
                MaxLog.e("createGroup failed", e)
                onResult(null, e)
            }
        }
    }

    /** Название группы — опкод 55 с полем `theme`, как у Komet (setChatTitle). */
    fun renameChat(chatId: Long, title: String, onResult: (Throwable?) -> Unit) {
        io {
            try {
                val answer = JSONObject(request(OP_CHAT_UPDATE, JSONObject().put("chatId", chatId).put("theme", title)))
                if (!applyChat(answer.optJSONObject("chat"))) fetchChat(chatId)
                onResult(null)
            } catch (e: Throwable) {
                MaxLog.e("renameChat failed", e)
                onResult(e)
            }
        }
    }

    /** Добавить или удалить участников — опкод 77 `{chatId, userIds, showHistory, operation}`. */
    fun updateMembers(chatId: Long, userIds: List<Long>, add: Boolean, showHistory: Boolean = true, onResult: (Throwable?) -> Unit) {
        io {
            try {
                val payload = JSONObject()
                    .put("chatId", chatId)
                    .put("userIds", JSONArray(userIds))
                    .put("operation", if (add) "add" else "remove")
                if (add) payload.put("showHistory", showHistory) else payload.put("cleanMsgPeriod", 0)
                val answer = JSONObject(request(OP_CHAT_MEMBERS_UPDATE, payload))
                if (!applyChat(answer.optJSONObject("chat"))) fetchChat(chatId)
                onResult(null)
            } catch (e: Throwable) {
                MaxLog.e("updateMembers failed", e)
                onResult(e)
            }
        }
    }

    /** Выйти из группы — опкод 58 `{chatId}`; чат убираем из списка. */
    fun leaveChat(chatId: Long, onResult: (Throwable?) -> Unit) {
        io {
            try {
                request(OP_CHAT_LEAVE, JSONObject().put("chatId", chatId))
                leftChats.add(chatId)
                chats = chats.filter { it.id != chatId }
                chatsChanged()
                onResult(null)
            } catch (e: Throwable) {
                MaxLog.e("leaveChat failed", e)
                onResult(e)
            }
        }
    }

    // ---- медиа ----

    /** Изменение флагов чата, формат Komet setChatOptions. */
    fun setChatOption(chatId: Long, name: String, enabled: Boolean, onResult: (Throwable?) -> Unit) {
        io {
            try {
                // Сохраняем остальные флаги, даже если сервер заменяет options целиком.
                val info = JSONObject(request(OP_CHAT_INFO, JSONObject().put("chatIds", JSONArray(listOf(chatId)))))
                    .optJSONArray("chats")?.optJSONObject(0) ?: throw IllegalStateException("не удалось получить настройки чата")
                val options = info.optJSONObject("options")?.let { JSONObject(it.toString()) } ?: JSONObject()
                options.put(name, enabled)
                val answer = JSONObject(request(OP_CHAT_UPDATE, JSONObject().put("chatId", chatId)
                    .put("options", options)))
                if (!applyChat(answer.optJSONObject("chat"))) fetchChat(chatId)
                onResult(null)
            } catch (e: Throwable) { onResult(e) }
        }
    }

    fun setChatPhoto(chatId: Long, data: ByteArray, onResult: (Throwable?) -> Unit) {
        io {
            try {
                val address = JSONObject(request(OP_PHOTO_UPLOAD, JSONObject().put("count", 1)))
                val url = address.optString("url", "")
                require(url.isNotEmpty()) { "сервер не выдал адрес загрузки" }
                val live = session ?: throw IllegalStateException("нет соединения с MAX")
                val result = live.blocking.uploadPhoto(url, data, "avatar.jpg")
                if (result.status != 200) throw IllegalStateException("фото не загрузилось: ${result.status}")
                val token = photoToken(String(result.body, Charsets.UTF_8)) ?: throw IllegalStateException("сервер не вернул фото")
                val answer = JSONObject(request(OP_CHAT_UPDATE, JSONObject().put("chatId", chatId).put("photoToken", token)))
                if (!applyChat(answer.optJSONObject("chat"))) fetchChat(chatId)
                onResult(null)
            } catch (e: Throwable) { onResult(e) }
        }
    }

    fun detailedReactions(chatId: Long, messageId: Long, onResult: (List<Pair<Long, String>>?, Throwable?) -> Unit) {
        io {
            try {
                val answer = JSONObject(request(181, JSONObject().put("chatId", chatId)
                    .put("messageId", messageId).put("count", 100)))
                val raw = answer.optJSONArray("reactions") ?: JSONArray()
                val rows = ArrayList<Pair<Long, String>>()
                for (i in 0 until raw.length()) {
                    val item = raw.optJSONObject(i) ?: continue
                    val id = item.optLong("userId")
                    val reaction = item.optString("reaction")
                    if (id != 0L && reaction.isNotEmpty()) rows.add(id to reaction)
                }
                resolveMissing(rows.map { it.first })
                onResult(rows, null)
            } catch (e: Throwable) { onResult(null, e) }
        }
    }

    fun scheduledMessages(chatId: Long, onResult: (List<MaxMessage>?, Throwable?) -> Unit) {
        val epoch = accountEpoch
        io {
            try {
                val proof = textQueueProof?.takeIf { it.epoch == epoch && isCurrentTextQueueProof(it) }
                val answer = JSONObject(requestOnce(OP_CHAT_HISTORY, MaxMessagePayloads.delayedHistory(chatId), epoch, proof?.session))
                val messages = MaxMessage.parseList(answer.optJSONArray("messages"))
                if (proof != null) messages.forEach {
                    correlateTextOutboxPush(chatId, it, proof.session, proof.physicalGeneration, epoch)
                }
                onResult(messages, null)
            } catch (e: Throwable) { onResult(null, e) }
        }
    }

    internal class ComplaintTicket internal constructor(
        internal val target: MaxComplaint.Target,
        internal val epoch: Long,
        internal val live: Session,
        internal val reasons: Set<Int>,
        internal val used: java.util.concurrent.atomic.AtomicBoolean = java.util.concurrent.atomic.AtomicBoolean(false)
    )

    internal fun complaintReasons(target: MaxComplaint.Target, callback: (ComplaintTicket?, List<MaxComplaint.Reason>) -> Unit) {
        val epoch = accountEpoch
        val live = synchronized(authAdmissionLock) { session?.takeIf { authorized && !authRetirementPending } }
        io {
            val result = try {
                check(live != null)
                val answer = JSONObject(requestOnce(162, JSONObject().put("complainSync", 0), epoch, live))
                check(!answer.has("error"))
                val reasons = MaxComplaint.reasons(answer, target.type)
                ComplaintTicket(target, epoch, live, reasons.map { it.id }.toSet()) to reasons
            } catch (_: Throwable) { null to emptyList<MaxComplaint.Reason>() }
            callback(result.first, result.second)
        }
    }

    internal fun isComplaintCurrent(ticket: ComplaintTicket): Boolean = synchronized(authAdmissionLock) {
        accountEpoch == ticket.epoch && session === ticket.live && authorized && !authRetirementPending
    }

    internal fun sendComplaint(ticket: ComplaintTicket, reason: Int, callback: (Boolean) -> Unit) {
        if (reason !in ticket.reasons || !ticket.used.compareAndSet(false, true)) { callback(false); return }
        io {
            val success = try {
                val answer = JSONObject(requestOnce(161, ticket.target.payload(reason), ticket.epoch, ticket.live))
                !answer.has("error") && answer.opt("success") == true
            } catch (_: Throwable) { false }
            callback(success)
        }
    }

    /** New non-idempotent operations never use request()'s reconnect-and-replay path. */
    private fun requestOnce(opcode: Int, payload: JSONObject, epoch: Long, expectedSession: Session? = null): String {
        check(accountEpoch == epoch && !authRetirementPending) { "Аккаунт изменился" }
        ensureOnline()
        val live = synchronized(authAdmissionLock) {
            check(accountEpoch == epoch && authorized && !authRetirementPending) { "Аккаунт изменился" }
            val captured = session ?: throw IllegalStateException("Нет соединения")
            check(expectedSession == null || captured === expectedSession) { "Соединение изменилось" }
            pinSessionLocked(captured)
            captured
        }
        try {
            // Do not resolve the mutable session again after capture, and never retry here.
            checkMediaSession(epoch, live)
            val result = live.blocking.requestJson(opcode, payload.toString())
            check(accountEpoch == epoch && session === live && !authRetirementPending) {
                "Соединение изменилось. Проверьте результат операции"
            }
            return result
        } finally {
            unpinSession(live)
        }
    }

    fun botCallback(chatId: Long, messageId: Long, callbackId: String, payload: String?, onResult: (JSONObject?, Throwable?) -> Unit) {
        val epoch = accountEpoch
        io {
            try {
                val answer = JSONObject(requestOnce(118,
                    MaxBotKeyboard.callbackPayload(chatId, messageId, callbackId, payload), epoch))
                onResult(answer, null)
            } catch (e: Throwable) { onResult(null, e) }
        }
    }

    internal fun isWebAppAccountCurrent(epoch: Long): Boolean =
        accountEpoch == epoch && !authRetirementPending && MaxAuthRuntime.namespace != null

    internal fun launchWebApp(chatId: Long, botId: Long, startParam: String?, onResult: (MaxWebAppLaunch?, Throwable?) -> Unit) {
        val epoch = accountEpoch
        io {
            val result = runCatching {
                check(isWebAppAccountCurrent(epoch)) { "Аккаунт MAX изменился" }
                val answer = JSONObject(requestOnce(MaxWebAppProtocol.OPEN_APP,
                    MaxWebAppProtocol.payload(chatId, botId, startParam), epoch))
                check(isWebAppAccountCurrent(epoch)) { "Аккаунт MAX изменился" }
                MaxWebAppProtocol.parseLaunch(answer, epoch)
            }
            onResult(result.getOrNull(), result.exceptionOrNull())
        }
    }

    fun startPersonalCall(peerId: Long, isVideo: Boolean, onResult: (MaxCallApi.Endpoint?, Throwable?) -> Unit) {
        val epoch = accountEpoch
        val conversationId = MaxCallApi.newConversationId()
        val params = MaxCallApi.internalParams(MaxStore.deviceId)
        io { callResult(onResult) {
                require(peerId > 0L) { "Invalid call recipient" }
                val answer = JSONObject(requestOnce(
                    MaxCallApi.VIDEO_CHAT_START_ACTIVE,
                    MaxCallApi.startPersonal(conversationId, peerId, params, isVideo),
                    epoch,
                ))
                check(accountEpoch == epoch && !authRetirementPending) { "MAX account changed" }
                MaxCallApi.parseEndpoint(answer, conversationId, peerId, isVideo)
            } }
    }

    fun createCallConference(onResult: (MaxCallApi.Conference?, Throwable?) -> Unit) {
        val epoch = accountEpoch
        val conversationId = MaxCallApi.newConversationId()
        io { callResult(onResult) {
                val answer = JSONObject(requestOnce(
                    MaxCallApi.VIDEO_CHAT_START, MaxCallApi.startConference(conversationId), epoch,
                ))
                check(accountEpoch == epoch && !authRetirementPending) { "MAX account changed" }
                MaxCallApi.parseConference(answer, conversationId)
            } }
    }

    fun createCallJoinLink(conversationId: String, onResult: (String?, Throwable?) -> Unit) {
        val epoch = accountEpoch
        io { callResult(onResult) {
                require(conversationId.isNotBlank())
                val answer = JSONObject(requestOnce(
                    MaxCallApi.VIDEO_CHAT_CREATE_JOIN_LINK,
                    MaxCallApi.createJoinLink(conversationId),
                    epoch,
                ))
                check(accountEpoch == epoch && !authRetirementPending) { "MAX account changed" }
                MaxCallApi.parseJoinLink(answer)
                    ?: error("Call response has no join link")
            } }
    }

    fun resolveCallJoinLink(link: String, onResult: (MaxCallApi.LinkPreview?, Throwable?) -> Unit) {
        val epoch = accountEpoch
        io { callResult(onResult) {
                val answer = JSONObject(requestOnce(MaxCallApi.LINK_INFO, MaxCallApi.linkInfo(link), epoch))
                check(accountEpoch == epoch && !authRetirementPending) { "MAX account changed" }
                MaxCallApi.parseLinkPreview(answer)
                    ?: error("Link is not a call")
            } }
    }

    fun joinCallByLink(link: String, isVideo: Boolean, onResult: (MaxCallApi.Endpoint?, Throwable?) -> Unit) {
        val epoch = accountEpoch
        val params = MaxCallApi.internalParams(MaxStore.deviceId)
        io { callResult(onResult) {
                val token = MaxCallApi.normalizeJoinToken(link) ?: error("Invalid call link")
                val answer = JSONObject(requestOnce(
                    MaxCallApi.VIDEO_CHAT_JOIN_BY_LINK,
                    MaxCallApi.joinByLink(token, params, isVideo),
                    epoch,
                ))
                check(accountEpoch == epoch && !authRetirementPending) { "MAX account changed" }
                MaxCallApi.parseEndpoint(answer, "", 0L, isVideo)
            } }
    }

    fun loadCallHistory(onResult: (List<MaxCallApi.HistoryItem>?, Throwable?) -> Unit) {
        val epoch = accountEpoch
        io { callResult(onResult) {
                val answer = JSONObject(requestOnce(
                    MaxCallApi.VIDEO_CHAT_HISTORY, MaxCallApi.historyRequest(), epoch,
                ))
                check(accountEpoch == epoch && !authRetirementPending) { "MAX account changed" }
                MaxCallApi.parseHistory(answer)
            } }
    }

    fun deleteCallHistory(historyIds: List<Long>, onResult: (Throwable?) -> Unit) {
        if (historyIds.isEmpty()) {
            io { onResult(null) }
            return
        }
        val epoch = accountEpoch
        io {
            val error = try {
                val answer = JSONObject(requestOnce(
                    MaxCallApi.VIDEO_CHAT_DELETE_HISTORY,
                    MaxCallApi.deleteHistory(historyIds),
                    epoch,
                ))
                check(accountEpoch == epoch && !authRetirementPending) { "MAX account changed" }
                check(answer.optBoolean("success", true)) { "Call history deletion failed" }
                null
            } catch (failure: Throwable) {
                failure
            }
            onResult(error)
        }
    }

    private inline fun <T> callResult(onResult: (T?, Throwable?) -> Unit, request: () -> T) {
        val result = try {
            request() to null
        } catch (error: Throwable) {
            null to error
        }
        onResult(result.first, result.second)
    }

    fun editScheduledMessage(chatId: Long, messageId: Long, text: String, timeToFire: Long, onResult: (Throwable?) -> Unit) {
        val epoch = accountEpoch
        io {
            try {
                requestOnce(OP_MSG_EDIT, MaxMessagePayloads.editDelayed(chatId, messageId, text, timeToFire), epoch)
                onResult(null)
            } catch (e: Throwable) { onResult(e) }
        }
    }

    fun deleteScheduledMessage(chatId: Long, messageId: Long, onResult: (Throwable?) -> Unit) {
        val epoch = accountEpoch
        io {
            try {
                requestOnce(OP_MSG_DELETE, JSONObject().put("chatId", chatId)
                    .put("messageIds", JSONArray().put(messageId)).put("forMe", false).put("itemType", "DELAYED"), epoch)
                onResult(null)
            } catch (e: Throwable) { onResult(e) }
        }
    }

    data class StickerPack(val name: String, val ids: List<Long>, val id: Long = 0L, val favorite: Boolean = false,
                           val link: String? = null)
    data class Sticker(val id: Long, val url: String, val lottieUrl: String? = null, val setId: Long = 0L,
                       val tags: List<String> = emptyList())

    private fun stickerPack(raw: JSONObject, favorite: Boolean = false): StickerPack? {
        val id = raw.optLong("id").takeIf { it > 0L } ?: return null
        val stickers = raw.optJSONArray("stickers") ?: JSONArray()
        val ids = (0 until stickers.length()).map { stickers.optLong(it) }.filter { it > 0L }
        return StickerPack(raw.optString("name", "Стикеры"), ids, id, favorite,
            MaxBotKeyboard.safeUrl(raw.optString("link")))
    }

    fun resolveStickerPack(link: String, onResult: (StickerPack?, Throwable?) -> Unit) {
        val epoch = accountEpoch
        io {
            try {
                val path = stickerPackPath(link) ?: error("Некорректная ссылка на набор")
                val answer = JSONObject(requestOnce(OP_LINK_INFO, JSONObject().put("link", path), epoch))
                val pack = answer.optJSONObject("stickerSet")?.let { stickerPack(it) } ?: error("Набор не найден")
                onResult(pack, null)
            } catch (error: Exception) { onResult(null, error) }
        }
    }

    internal fun stickerPackPath(link: String): String? {
        val value = link.trim()
        val uri = runCatching { java.net.URI(if ("://" in value) value else "https://$value") }.getOrNull()
            ?: return null
        if (uri.scheme.lowercase() !in setOf("https", "http", "max") ||
            uri.host?.lowercase() !in setOf("max.ru", "www.max.ru") || uri.userInfo != null) return null
        val segments = uri.path.trim('/').split('/')
        if (segments.size != 2 || !segments.first().equals("stickerset", ignoreCase = true) ||
            segments[1].isBlank()) return null
        return "stickerset/${segments[1]}"
    }

    fun stickerPackById(setId: Long, onResult: (StickerPack?, Throwable?) -> Unit) {
        val epoch = accountEpoch
        io {
            try {
                require(setId > 0L)
                val payload = JSONObject().put("type", "STICKER_SET").put("ids", JSONArray().put(setId))
                val answer = JSONObject(requestOnce(28, payload, epoch))
                val packs = answer.optJSONArray("stickerSets") ?: error("Набор не найден")
                val pack = (0 until packs.length()).asSequence().mapNotNull { packs.optJSONObject(it) }
                    .firstOrNull { it.optLong("id") == setId }?.let { stickerPack(it) }
                    ?: error("Набор не найден")
                onResult(pack, null)
            } catch (error: Exception) { onResult(null, error) }
        }
    }

    fun stickerPacks(onResult: (List<StickerPack>, Throwable?) -> Unit) {
        io {
            try {
                fun sections(type: String): JSONObject = JSONObject(request(27, JSONObject().put("type", type).put("sync", 0)))
                val ids = LinkedHashSet<Long>()
                val favorites = HashSet<Long>()
                fun addIds(array: JSONArray?) { if (array != null) for (i in 0 until array.length()) array.optLong(i).takeIf { it != 0L }?.let { ids.add(it) } }
                val fav = sections("FAVORITE_STICKER").optJSONArray("sections")
                if (fav != null) for (i in 0 until fav.length()) {
                    val s = fav.optJSONObject(i) ?: continue
                    if (s.optString("id") == "FAVORITE_STICKER_SETS") {
                        addIds(s.optJSONArray("stickerSets"))
                        favorites.addAll(ids)
                    }
                }
                val sections = sections("STICKER").optJSONArray("sections")
                var marker = 0L
                if (sections != null) for (i in 0 until sections.length()) {
                    val s = sections.optJSONObject(i) ?: continue
                    if (s.optString("id") == "NEW_STICKER_SETS") {
                        addIds(s.optJSONArray("stickerSets")); marker = s.optLong("marker")
                    }
                }
                var pages = 0
                while (marker != 0L && pages++ < 50) {
                    val page = JSONObject(request(26, JSONObject().put("sectionId", "NEW_STICKER_SETS").put("from", marker).put("count", 100)))
                    val previous = marker
                    addIds(page.optJSONArray("stickerSets")); marker = page.optLong("marker")
                    if (marker == previous) break
                }
                val packs = ArrayList<StickerPack>()
                ids.toList().chunked(100).forEach { batch ->
                    val answer = JSONObject(request(28, JSONObject().put("type", "STICKER_SET").put("ids", JSONArray(batch))))
                    val arr = answer.optJSONArray("stickerSets") ?: JSONArray()
                    val byId = HashMap<Long, StickerPack>()
                    for (i in 0 until arr.length()) {
                        val pack = arr.optJSONObject(i) ?: continue
                        val id = pack.optLong("id")
                        stickerPack(pack, id in favorites)?.let { byId[id] = it }
                    }
                    batch.mapNotNullTo(packs) { byId[it] }
                }
                onResult(packs, null)
            } catch (e: Throwable) { onResult(emptyList(), e) }
        }
    }

    fun stickers(ids: List<Long>, onResult: (List<Sticker>, Throwable?) -> Unit) {
        io {
            try {
                val found = HashMap<Long, Sticker>()
                ids.chunked(100).forEach { batch ->
                    val answer = JSONObject(request(28, JSONObject().put("type", "STICKER").put("ids", JSONArray(batch))))
                    val arr = answer.optJSONArray("stickers") ?: JSONArray()
                    for (i in 0 until arr.length()) {
                        val item = arr.optJSONObject(i) ?: continue
                        val id = item.optLong("id")
                        val url = item.optString("url", "")
                        val lottie = item.optString("lottieUrl").ifEmpty { null }
                        val tags = item.optJSONArray("tags")
                        if (id > 0L && (url.isNotEmpty() || lottie != null)) found[id] = Sticker(id, url,
                            lottie, item.optLong("setId"), tags?.let { values ->
                                (0 until values.length()).mapNotNull { values.opt(it) as? String }
                            }.orEmpty())
                    }
                }
                onResult(ids.mapNotNull { found[it] }, null)
            } catch (e: Throwable) { onResult(emptyList(), e) }
        }
    }

    /** Favorites in MAX are sets, not individual sticker IDs (Komet stickers.dart). */
    fun favoriteStickerPack(setId: Long, favorite: Boolean, onResult: (Throwable?) -> Unit) {
        require(setId != 0L)
        io {
            try {
                val payload = JSONObject().put("type", "FAVORITE_STICKER_SET")
                if (favorite) payload.put("id", setId) else payload.put("ids", JSONArray().put(setId))
                val answer = JSONObject(request(if (favorite) 29 else 259, payload))
                check(answer.optBoolean("success")) { "Не удалось изменить избранные наборы" }
                onResult(null)
            } catch (e: Throwable) { onResult(e) }
        }
    }

    fun recentStickers(onResult: (List<Long>, Throwable?) -> Unit) {
        io {
            try {
                val answer = JSONObject(request(27, JSONObject().put("type", "STICKER").put("sync", 0)))
                val sections = answer.optJSONArray("sections") ?: JSONArray()
                val ids = LinkedHashSet<Long>()
                for (i in 0 until sections.length()) {
                    val section = sections.optJSONObject(i) ?: continue
                    if (section.optString("type") != "RECENTS") continue
                    val recent = section.optJSONArray("recentsList") ?: continue
                    for (j in 0 until recent.length()) recent.optLong(j).takeIf { it != 0L }?.let(ids::add)
                }
                onResult(ids.toList(), null)
            } catch (e: Throwable) { onResult(emptyList(), e) }
        }
    }

    fun sendSticker(chatId: Long, stickerId: Long, cid: Long, replyId: Long? = null, onResult: (MaxMessage?, Throwable?) -> Unit) {
        io {
            try {
                val message = JSONObject().put("cid", cid).put("attaches", JSONArray().put(JSONObject().put("_type", "STICKER").put("stickerId", stickerId)))
                if (replyId != null && replyId != 0L) message.put("link", JSONObject().put("type", "REPLY").put("chatId", chatId).put("messageId", replyId))
                onResult(send(chatId, message), null)
            } catch (e: Throwable) { onResult(null, e) }
        }
    }

    /**
     * Видео: опкод 82 `{uploaderType: 0, type: 0, count: 1}` -> `info[0] {url, videoId, token}`,
     * загрузка частями через ядро, затем вложение `{videoType: 0, _type: VIDEO, token}`.
     * Сверено с Komet (requestVideoUploadUrl, uploadVideoFile, sendVideoMessage).
     */
    fun sendRoundVideo(chatId: Long, data: ByteArray, durationMs: Long, cid: Long, replyId: Long? = null, onResult: (MaxMessage?, Throwable?) -> Unit) {
        require(data.isNotEmpty() && data.size <= 100 * 1024 * 1024 && durationMs in 1..60_000)
        val epoch = accountEpoch
        io {
            try {
                ensureOnline()
                val live = synchronized(connectLock) {
                    check(accountEpoch == epoch && authorized) { "Аккаунт изменился" }
                    session ?: throw IllegalStateException("Нет соединения")
                }
                val attachment = uploadMediaAttachment("ROUND_VIDEO", null, data, epoch, live, durationMs)
                val payload = MaxMessagePayloads.message(chatId, cid, "", attaches = JSONArray().put(attachment), replyId = replyId)
                val sent = MaxMessage.parse(JSONObject(requestOnce(OP_MSG_SEND, payload, epoch, live)).optJSONObject("message"))
                    ?: throw IllegalStateException("Не удалось подтвердить отправку. Проверьте чат перед повтором")
                onSent(chatId, sent)
                onResult(sent, null)
            } catch (e: Throwable) { onResult(null, e) }
        }
    }

    private fun mediaSession(expectedEpoch: Long?): Session? {
        if (expectedEpoch == null) return null
        check(accountEpoch == expectedEpoch && !authRetirementPending) { "Аккаунт MAX изменился" }
        ensureOnline()
        return synchronized(authAdmissionLock) {
            check(accountEpoch == expectedEpoch && authorized && !authRetirementPending) { "Аккаунт MAX изменился" }
            (session ?: throw IllegalStateException("Нет соединения с MAX")).also(::pinSessionLocked)
        }
    }

    private fun checkMediaSession(epoch: Long, live: Session) = synchronized(authAdmissionLock) {
        check(accountEpoch == epoch && authorized && !authRetirementPending && session === live) {
            "Соединение MAX изменилось"
        }
    }

    private fun mediaRequestOnce(opcode: Int, payload: JSONObject, epoch: Long, live: Session): String {
        checkMediaSession(epoch, live)
        val answer = live.blocking.requestJson(opcode, payload.toString())
        checkMediaSession(epoch, live)
        return answer
    }

    private fun mediaUploadRequest(opcode: Int, payload: JSONObject, epoch: Long?, live: Session?): JSONObject =
        JSONObject(if (epoch == null) request(opcode, payload) else mediaRequestOnce(opcode, payload, epoch, checkNotNull(live)))

    private fun uploadMediaAttachment(
        kind: String,
        fileName: String?,
        data: ByteArray,
        epoch: Long?,
        captured: Session?,
        durationMs: Long? = null,
        wave: ByteArray? = null,
    ): JSONObject {
        fun requestUpload(opcode: Int, payload: JSONObject): Pair<JSONObject, Session> {
            val answer = mediaUploadRequest(opcode, payload, epoch, captured)
            val live = captured ?: session ?: error("нет соединения с MAX")
            if (epoch != null) checkMediaSession(epoch, live)
            return answer to live
        }
        return when (kind) {
            "PHOTO" -> {
                val (answer, live) = requestUpload(OP_PHOTO_UPLOAD, JSONObject().put("count", 1))
                val url = answer.optString("url")
                check(url.isNotBlank()) { "сервер не выдал адрес загрузки" }
                val result = live.blocking.uploadPhoto(url, data, "photo.jpg")
                check(result.status == 200) { "фото не загрузилось: ${result.status}" }
                val token = photoToken(String(result.body, Charsets.UTF_8))
                    ?: error("сервер не вернул токен фото")
                JSONObject().put("_type", "PHOTO").put("photoToken", token)
            }
            "VIDEO", "ROUND_VIDEO" -> {
                val round = kind == "ROUND_VIDEO"
                val (answer, live) = requestUpload(OP_VIDEO_UPLOAD, MaxMessagePayloads.videoUpload(round))
                val info = answer.optJSONArray("info")?.optJSONObject(0) ?: error("сервер не выдал адрес загрузки")
                val url = info.optString("url")
                val token = info.optString("token")
                check(url.isNotBlank() && token.isNotBlank()) { "сервер не выдал адрес загрузки" }
                check(live.blocking.uploadVideo(url, data, 2 * 1024 * 1024, 4)) { "видео не загрузилось" }
                MaxMessagePayloads.video(token, round, durationMs ?: 0L)
            }
            "AUDIO" -> {
                val duration = checkNotNull(durationMs)
                val waveform = checkNotNull(wave)
                val answer = requestUpload(OP_VIDEO_UPLOAD,
                    JSONObject().put("uploaderType", 1).put("type", 2).put("count", 1)).first
                val info = answer.optJSONArray("info")?.optJSONObject(0) ?: error("сервер не выдал адрес загрузки")
                val url = info.optString("url")
                val token = info.optString("token")
                check(url.isNotBlank() && token.isNotBlank()) { "сервер не выдал адрес загрузки" }
                val body = uploadVoice(url, data)
                if (body.contains("error_msg") || body.contains("error_code")) {
                    error("сервер отклонил голосовое")
                }
                JSONObject()
                    .put("duration", duration)
                    .put("_type", "AUDIO")
                    .put("wave", JSONObject().put("\$bin", Base64.encodeToString(waveform, Base64.NO_WRAP)))
                    .put("token", token)
            }
            "FILE" -> {
                val (answer, live) = requestUpload(OP_FILE_UPLOAD, JSONObject().put("count", 1))
                val info = answer.optJSONArray("info")?.optJSONObject(0) ?: error("сервер не выдал адрес загрузки")
                val url = info.optString("url")
                val fileId = info.optLong("fileId", 0L)
                val token = info.optString("token")
                check(url.isNotBlank() && (token.isNotBlank() || fileId > 0L)) { "сервер не выдал адрес загрузки" }
                val result = live.blocking.uploadFile(url, data, fileName ?: "file")
                check(result.status == 200) { "файл не загрузился: ${result.status}" }
                JSONObject().put("_type", "FILE").apply {
                    if (token.isNotEmpty()) put("token", token) else put("fileId", fileId)
                }
            }
            else -> error("Неподдерживаемое вложение")
        }
    }

    private fun requestPickedMediaSend(payload: JSONObject, epoch: Long, live: Session): String {
        var attempt = 1
        while (true) {
            try {
                return mediaRequestOnce(OP_MSG_SEND, payload, epoch, live)
            } catch (error: Exception) {
                if (attempt >= 30 || error.message?.contains("errors.process.attachment.video.not.ready") != true) throw error
                attempt++
                Thread.sleep(1_000L)
            }
        }
    }

    private fun sendPickedMedia(chatId: Long, message: JSONObject, epoch: Long?, live: Session?, replyId: Long?): MaxMessage? {
        MaxMessagePayloads.addReply(message, chatId, replyId)
        if (epoch == null) return send(chatId, message)
        val payload = JSONObject().put("chatId", chatId).put("message", message).put("notify", true)
        val sent = try {
            MaxMessage.parse(JSONObject(requestPickedMediaSend(payload, epoch, checkNotNull(live))).optJSONObject("message"))
                ?.takeIf { it.id > 0L }
        } catch (error: Exception) {
            throw IllegalStateException("Не удалось подтвердить отправку. Проверьте чат", error)
        } ?: throw IllegalStateException("Не удалось подтвердить отправку. Проверьте чат")
        val updated = synchronized(authAdmissionLock) {
            val chat = chatById(chatId)
            if (accountEpoch != epoch || authRetirementPending || session !== live ||
                chat == null || (chat.lastMessage?.time ?: Long.MIN_VALUE) > sent.time) false
            else {
                chat.lastMessage = sent
                chats = listOf(chat) + chats.filter { it.id != chatId }
                true
            }
        }
        if (updated) chatsChanged()
        return sent
    }

    fun sendVideo(chatId: Long, data: ByteArray, caption: String, cid: Long = -System.currentTimeMillis(),
                  expectedEpoch: Long? = null, replyId: Long? = null, onResult: (MaxMessage?, Throwable?) -> Unit) {
        io {
            var captured: Session? = null
            try {
                captured = mediaSession(expectedEpoch)
                val attachment = uploadMediaAttachment("VIDEO", null, data, expectedEpoch, captured)
                val message = JSONObject()
                    .put("isLive", false)
                    .put("detectShare", false)
                    .put("elements", JSONArray())
                    .put("cid", cid)
                    .put("attaches", JSONArray().put(attachment))
                if (caption.isNotEmpty()) message.put("text", caption)
                onResult(sendPickedMedia(chatId, message, expectedEpoch, captured, replyId), null)
            } catch (e: Throwable) {
                MaxLog.e("sendVideo failed", e)
                onResult(null, e)
            } finally {
                captured?.let(::unpinSession)
            }
        }
    }

    /**
     * Фото: адрес загрузки (опкод 80), загрузка через ядро, токен из ответа CDN, затем
     * сообщение с вложением PHOTO. Схема сверена с Komet (file_uploader.dart).
     */
    fun sendPhoto(chatId: Long, data: ByteArray, caption: String, cid: Long = -System.currentTimeMillis(),
                  expectedEpoch: Long? = null, replyId: Long? = null, onResult: (MaxMessage?, Throwable?) -> Unit) {
        io {
            var captured: Session? = null
            try {
                captured = mediaSession(expectedEpoch)
                val attachment = uploadMediaAttachment("PHOTO", null, data, expectedEpoch, captured)
                val message = JSONObject()
                    .put("cid", cid)
                    .put("attaches", JSONArray().put(attachment))
                if (caption.isNotEmpty()) message.put("text", caption)
                onResult(sendPickedMedia(chatId, message, expectedEpoch, captured, replyId), null)
            } catch (e: Throwable) {
                MaxLog.e("sendPhoto failed", e)
                onResult(null, e)
            } finally {
                captured?.let(::unpinSession)
            }
        }
    }

    private fun photoToken(body: String): String? = try {
        val json = JSONObject(body)
        var found: String? = null
        json.optJSONObject("photos")?.let { photos ->
            photos.keys().forEach { k ->
                val t = photos.optJSONObject(k)?.optString("token", "") ?: ""
                if (found == null && t.isNotEmpty()) found = t
            }
        }
        found ?: json.optString("photoToken", "").ifEmpty { null }
    } catch (e: Throwable) {
        MaxLog.e("ответ CDN на фото не разобран", e)
        null
    }

    /** Файл: адрес загрузки (опкод 87 → url, fileId, token), загрузка, сообщение FILE. */
    fun sendFile(chatId: Long, data: ByteArray, name: String, cid: Long = -System.currentTimeMillis(),
                 expectedEpoch: Long? = null, caption: String = "", replyId: Long? = null, onResult: (MaxMessage?, Throwable?) -> Unit) {
        io {
            var captured: Session? = null
            try {
                captured = mediaSession(expectedEpoch)
                val attach = uploadMediaAttachment("FILE", name, data, expectedEpoch, captured)
                val message = JSONObject()
                    .put("cid", cid)
                    .put("attaches", JSONArray().put(attach))
                if (caption.isNotEmpty()) message.put("text", caption)
                onResult(sendPickedMedia(chatId, message, expectedEpoch, captured, replyId), null)
            } catch (e: Throwable) {
                MaxLog.e("sendFile failed", e)
                onResult(null, e)
            } finally {
                captured?.let(::unpinSession)
            }
        }
    }

    /**
     * Голосовое: адрес загрузки — опкод 82 с uploaderType 1, type 2 (как у Komet
     * requestAudioUploadUrl), загрузка Ogg/Opus, затем вложение AUDIO с token, duration
     * в миллисекундах и волной из 80 значений.
     */
    fun sendVoice(chatId: Long, data: ByteArray, durationMs: Long, wave: ByteArray, onResult: (MaxMessage?, Throwable?) -> Unit) {
        io {
            try {
                val attach = uploadMediaAttachment("AUDIO", null, data, null, null, durationMs, wave)
                val message = JSONObject()
                    .put("isLive", false)
                    .put("detectShare", false)
                    .put("elements", JSONArray())
                    .put("cid", -System.currentTimeMillis())
                    .put("attaches", JSONArray().put(attach))
                
                onResult(send(chatId, message), null)
            } catch (e: Throwable) {
                MaxLog.e("sendVoice failed: ${e.message}", e)
                onResult(null, e)
            }
        }
    }

    /** CDN голосовых требует octet-stream; uploadFile ядра задаёт другой Content-Type. */
    private fun uploadVoice(url: String, data: ByteArray): String {
        val target = URL(url)
        require(target.protocol == "https") { "небезопасный адрес загрузки голосового" }
        require(data.isNotEmpty()) { "пустое голосовое" }
        val connection = target.openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.requestMethod = "POST"
            connection.connectTimeout = 30_000
            connection.readTimeout = 300_000
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/octet-stream")
            connection.setRequestProperty("Content-Disposition", "attachment; filename=${(System.currentTimeMillis() and 0x7FFFFFFF)}")
            connection.setRequestProperty("Content-Range", "bytes 0-${data.size - 1}/${data.size}")
            connection.setRequestProperty("Connection", "close")
            connection.setFixedLengthStreamingMode(data.size)
            connection.outputStream.use { it.write(data) }
            val status = connection.responseCode
            if (status != 200) throw IllegalStateException("голосовое не загрузилось: $status")
            return connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }

    /** Ссылка на скачивание файла (опкод 88 с fileId), как у Komet getFileUrl. */
    /**
     * Расшифровка голосового (202, как в Komet requestTranscription): `{chatId, messageId, mediaId}`,
     * ответ `{transcriptionStatus, transcription}`. Статус 1 — готово, 0 — ещё идёт (придёт push 293).
     */
    fun requestTranscription(chatId: Long, messageId: Long, audioId: Long, onResult: (Int, String?) -> Unit) {
        io {
            try {
                val payload = JSONObject()
                    .put("chatId", chatId)
                    .put("messageId", messageId)
                    .put("mediaId", audioId)
                val data = JSONObject(request(OP_AUDIO_TRANSCRIPTION, payload))
                val status = data.optInt("transcriptionStatus", -1)
                val text = data.optString("transcription", "").ifEmpty { null }
                onResult(status, text)
            } catch (e: Throwable) {
                MaxLog.e("requestTranscription failed", e)
                onResult(-1, null)
            }
        }
    }

    fun fileUrl(chatId: Long, messageId: Long, fileId: Long, onResult: (String?, Throwable?) -> Unit) {
        io {
            try {
                val payload = JSONObject()
                    .put("fileId", fileId)
                    .put("chatId", chatId)
                    .put("messageId", messageId)
                    .put("itemType", "REGULAR")
                val answer = JSONObject(request(OP_FILE_DOWNLOAD, payload))
                onResult(answer.optString("url", "").ifEmpty { null }, null)
            } catch (e: Throwable) {
                MaxLog.e("fileUrl failed", e)
                onResult(null, e)
            }
        }
    }

    /** Ссылка на видео (опкод 83): в ответе качества, берём лучшее. */
    fun videoUrl(chatId: Long, messageId: Long, videoId: Long, token: String, onResult: (String?, Throwable?) -> Unit) {
        io {
            try {
                val payload = JSONObject()
                    .put("messageId", messageId)
                    .put("chatId", chatId)
                    .put("token", token)
                    .put("videoId", videoId)
                val answer = JSONObject(request(OP_VIDEO_PLAY, payload))
                var best: String? = null
                answer.keys().forEach { k ->
                    val v = answer.opt(k)
                    if (v is String && v.startsWith("http")) best = v
                }
                onResult(best, null)
            } catch (e: Throwable) {
                MaxLog.e("videoUrl failed", e)
                onResult(null, e)
            }
        }
    }

    // ---- пуши ----

    /**
     * Входящее сообщение (или правка — у неё тот же id): обновляет превью и счётчик чата,
     * поднимает его наверх, раздаёт экранам и, если чат не открыт, показывает уведомление.
     */
    private fun onIncoming(chatId: Long, message: MaxMessage) {
        val existing = chatById(chatId)
        val isNew = existing?.lastMessage?.sameAs(message) != true && !message.edited
        if (existing == null) {
            io { fetchChat(chatId) }
        } else {
            existing.lastMessage = message
            if (isNew && !message.isOutgoing && openChatId != chatId) existing.unread += 1
            chats = (listOf(existing) + chats.filter { it.id != chatId })
            chatsChanged()
        }
        // Закреп, название, состав: служебное сообщение — повод перечитать чат целиком.
        if (message.isService && existing != null) {
            val event = message.attaches.firstOrNull()?.raw?.optString("event", "") ?: ""
            if (event in setOf("pin", "changeTitle", "changeIcon", "add", "remove", "leave")) io { fetchChat(chatId) }
        }
        typing.remove(chatId)
        resolveMissing(listOf(message.senderId, message.forwardSenderId))
        forEachListener { it.onNewMessage(chatId, message) }
        if (isNew && !message.isOutgoing && openChatId != chatId && !isMuted(chatId)) MaxNotifier.show(chatId, message)
    }

    private fun startPushLoop(live: Session, epoch: Long, generation: Long) {
        pushJob?.cancel()
        pushJob = scope.launch {
            try {
                live.pushes().collect { push ->
                    if (!authRetirementPending && session === live && physicalGeneration == generation && accountEpoch == epoch) {
                        handlePush(push.opcode, push.json, live, generation, epoch)
                    }
                }
            } catch (e: Throwable) {
                MaxLog.e("цикл пушей остановлен", e)
            }
        }
    }

    private fun handlePush(opcode: Int, json: String, live: Session, generation: Long, epoch: Long) {
        try {
            val body = JSONObject(json)
            val chatId = body.optLong("chatId", 0L)
            when (opcode) {
                MaxCallApi.NOTIF_CALL_START -> {
                    if (!isCurrentLogin(live, generation, epoch)) return
                    MaxCallApi.parseIncomingCall(body)?.let { incoming ->
                        forEachListener { it.onIncomingCall(incoming) }
                    }
                }
                159 -> applyProfile(body)
                91 -> {
                    // Counts identify posts but do not identify their chats individually.
                    // Use the push's explicit chatId; never guess one from a post id or open screen.
                    if (chatId == 0L || !isCurrentLogin(live, generation, epoch)) return
                    val updates = body.optJSONArray("commentsInfoUpdates") ?: return
                    val counts = linkedMapOf<Long, Int>()
                    for (index in 0 until updates.length()) {
                        val update = updates.optJSONObject(index) ?: continue
                        val postId = update.optString("postId", "").toLongOrNull() ?: update.optLong("postId", 0L)
                        val info = update.optJSONObject("commentsInfo") ?: continue
                        val count = info.optString("totalCount", "").toIntOrNull() ?: info.optInt("totalCount", -1)
                        if (postId != 0L && count >= 0) counts[postId] = count
                    }
                    if (counts.isNotEmpty()) forEachListener { it.onCommentsInfoChanged(chatId, counts) }
                }
                PUSH_MESSAGE -> {
                    val rawMessage = body.optJSONObject("message") ?: return
                    val link = rawMessage.optJSONObject("link")
                    val postId = body.optString("postId", "").toLongOrNull()
                        ?: link?.optString("postId", "")?.toLongOrNull()
                        ?: rawMessage.optString("postId", "").toLongOrNull()
                    if (postId != null && postId != 0L) {
                        // A comment belongs to a thread; never let it enter the channel timeline/cache.
                        MaxMessage.parse(rawMessage)?.let { comment ->
                            if (isCurrentLogin(live, generation, epoch)) {
                                forEachListener { it.onCommentReceived(chatId, postId, comment) }
                            }
                        }
                    } else MaxMessage.parse(rawMessage)?.let {
                        correlateTextOutboxPush(chatId, it, live, generation, epoch)
                        if (it.scheduledAt?.let { time -> time > System.currentTimeMillis() } != true) onIncoming(chatId, it)
                    }
                }
                PUSH_TYPING -> {
                    val userId = body.optLong("userId", 0L)
                    if (userId != 0L && userId != MaxStore.accountId) {
                        typing[chatId] = userId to System.currentTimeMillis()
                        forEachListener { it.onTyping(chatId, userId) }
                    }
                }
                PUSH_MARK -> {
                    val userId = body.optLong("userId", 0L)
                    val mark = body.optLong("mark", 0L)
                    if (body.optBoolean("setAsUnread", false) || userId == 0L) return
                    chatById(chatId)?.let { chat ->
                        chat.readMarks[userId] = mark
                        if (userId == MaxStore.accountId) chat.unread = 0
                    }
                    forEachListener { it.onReadMarkChanged(chatId) }
                    chatsChanged()
                }
                PUSH_PRESENCE -> {
                    val userId = body.optLong("userId", 0L)
                    MaxPresence.put(userId, body.optJSONObject("presence"))
                    forEachListener { it.onPresenceChanged(userId) }
                }
                PUSH_REACTIONS -> {
                    val messageId = body.optString("messageId", "").toLongOrNull() ?: return
                    val info = if ((body.optJSONArray("counters")?.length() ?: 0) == 0) null else MaxReactions.parse(body)
                    forEachListener { it.onReactionsChanged(chatId, messageId, info) }
                }
                PUSH_TRANSCRIPTION_RESULT -> {
                    val src = body.optJSONObject("message") ?: body
                    val messageId = src.optString("messageId", "").toLongOrNull()
                        ?: src.optLong("messageId", 0L).takeIf { it != 0L }
                        ?: src.optString("msgId", "").toLongOrNull()
                        ?: return
                    if (src.optInt("transcriptionStatus", 1) != 1) return
                    MaxVoice.acceptPush(messageId, src.optString("transcription", "").ifEmpty { null })
                }
                PUSH_STORIES -> {
                    MaxStoryPreview.parse(body.optJSONObject("storiesPreview"))?.let {
                        synchronized(authAdmissionLock) {
                            if (!isCurrentLogin(live, generation, epoch)) return
                            MaxStoriesStore.apply(it)
                        }
                        if (it.owner.type == 0) resolveMissing(listOf(it.owner.id), live, generation, epoch)
                        persistStories(epoch)
                        storiesChanged()
                    }
                }
                PUSH_MSG_DELETE -> {
                    val id = if (chatId != 0L) chatId else body.optJSONObject("chat")?.optLong("id", 0L) ?: 0L
                    val raw = body.optJSONArray("messageIds") ?: return
                    val ids = (0 until raw.length()).mapNotNull { raw.optString(it, "").toLongOrNull() }
                    val namespace = synchronized(authAdmissionLock) {
                        if (!isCurrentLogin(live, generation, epoch)) return
                        MaxAuthRuntime.namespace
                    }
                    publishDeletedMessages(id, ids, epoch, MaxCache.capture(namespace))
                }
            }
        } catch (e: Throwable) {
            MaxLog.e("пуш $opcode не разобран", e)
        }
    }

    // ---- служебное ----

    /**
     * Отпечаток клиента, которого требует сервер при авторизации. Ядро считает его из
     * дайджестов эталонного клиента; в JSON двоичное поле помечается как $bin.
     */
    private fun fingerprint(): JSONObject? {
        if (callsSeed == 0L) {
            MaxLog.e("callsSeed неизвестен — отпечаток не отправляется")
            return null
        }
        return try {
            val bytes = Auth.fingerprint(callsSeed, MaxStore.deviceId, SIGNATURE_DIGEST, DEX_DIGEST, SO_DIGEST)
            JSONObject().put("\$bin", Base64.encodeToString(bytes, Base64.NO_WRAP))
        } catch (e: Throwable) {
            MaxLog.e("fingerprint failed", e)
            null
        }
    }

    private fun normalizePhone(raw: String): String {
        val digits = raw.filter { it.isDigit() }
        return "+$digits"
    }
}

/** Номер не зарегистрирован: вместо входа нужно завершить регистрацию. */
class RegistrationRequired : Exception("нужна регистрация")

/** На аккаунте облачный пароль: после кода нужно ввести его. [hint] — подсказка владельца. */
class PasswordRequired(val hint: String?) : Exception("нужен облачный пароль")

class WrongPassword : Exception("неверный пароль")
