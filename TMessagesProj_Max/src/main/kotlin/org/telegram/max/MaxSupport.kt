package org.telegram.max

import android.content.Context
import android.content.SharedPreferences
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.FileLog
import java.security.SecureRandom
import java.util.UUID

/**
 * Проверка нативной библиотеки ядра. Собирается в CI не под все архитектуры, поэтому
 * раздел должен уметь честно сказать, что он недоступен, вместо падения приложения.
 */
object MaxNative {

    val available: Boolean by lazy {
        try {
            System.loadLibrary("kolibri_kotlin")
            true
        } catch (e: Throwable) {
            MaxLog.e("нативная библиотека MAX недоступна", e)
            false
        }
    }
}

/** Логи раздела идут в общий лог приложения, чтобы их было видно в отладочных выгрузках. */
object MaxLog {
    private const val TAG = "GramBasMax"
    private const val LINE = 3_500
    val isDebuggable: Boolean
        get() = (org.telegram.messenger.ApplicationLoader.applicationContext?.applicationInfo?.flags ?: 0) and
            android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0

    fun i(message: String) {
        FileLog.d("MAX: $message")
        logcat(android.util.Log.INFO, message)
    }

    fun e(message: String, e: Throwable? = null) {
        if (e != null) {
            FileLog.e("MAX: $message", e)
        } else {
            FileLog.e("MAX: $message")
        }
        logcat(android.util.Log.ERROR, if (e == null) message else "$message: ${describe(e)}")
    }

    /**
     * Дубль в logcat: файл приложения лежит во внутреннем каталоге, с телефона его не
     * достать (release-сборка не debuggable, run-as не работает), а adb logcat читается
     * всегда. Строки режем: logcat ограничивает длину записи.
     */
    private fun logcat(level: Int, message: String) {
        if (!isDebuggable) return
        try {
            var start = 0
            while (start < message.length) {
                val end = minOf(message.length, start + LINE)
                android.util.Log.println(level, TAG, message.substring(start, end))
                start = end
            }
        } catch (ignored: Throwable) {
        }
    }

    /**
     * Текст ошибки для экрана. У исключения может не быть сообщения — тогда показываем
     * хотя бы имя класса и причину, иначе пользователь видит пустую строку и сказать по
     * ней нечего.
     */
    fun describe(e: Throwable?): String {
        if (e == null) return "неизвестная ошибка"
        val own = e.message?.trim().orEmpty()
        val cause = e.cause?.message?.trim().orEmpty()
        val text = when {
            own.isNotEmpty() && cause.isNotEmpty() && own != cause -> "$own ($cause)"
            own.isNotEmpty() -> own
            cause.isNotEmpty() -> cause
            else -> e.javaClass.simpleName
        }
        return text
    }
}

/**
 * Состояние аккаунта MAX. Хранится отдельно от UserConfig: слоты аккаунтов Telegram
 * остаются за MTProto, раздел их не занимает.
 */
object MaxStore {

    private const val PREFS = "max_account"
    private const val KEY_TOKEN = "token"
    // Новые ключи: прежний deviceId был UUID и уже засветился в неудачных попытках входа.
    // Старый ключ "device_id" не читаем, чтобы все установки получили свежую пару.
    private const val KEY_DEVICE_ID = "device_id_hex"
    private const val KEY_INSTANCE_ID = "instance_id"

    private val prefs: SharedPreferences
        get() = ApplicationLoader.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    val token: String?
        get() = MaxAuthRuntime.token

    val accountId: Long
        get() = MaxAuthRuntime.accountId

    /**
     * Идентификатор устройства: 16 hex-символов, в формате Android ID, как у официального
     * клиента и у Komet. С UUID сервер принимал запрос кода, но код не отправлял.
     * Постоянный: участвует в отпечатке клиента.
     */
    val deviceId: String
        get() = stored(KEY_DEVICE_ID) {
            val bytes = ByteArray(8)
            SecureRandom().nextBytes(bytes)
            bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }
        }

    /** Идентификатор установки — отдельный UUID, не совпадает с deviceId. */
    val instanceId: String
        get() = stored(KEY_INSTANCE_ID) { UUID.randomUUID().toString() }

    private fun stored(key: String, generate: () -> String): String {
        val existing = prefs.getString(key, null)
        if (!existing.isNullOrEmpty()) return existing
        val generated = generate()
        prefs.edit().putString(key, generated).apply()
        return generated
    }

}
