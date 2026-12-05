package org.telegram.max

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.MediaController
import java.io.ByteArrayOutputStream
import java.io.File
import java.lang.reflect.Method
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Запись голосовых для MAX кодировщиком Opus самого Telegram. MAX принимает Ogg/Opus;
 * Komet пишет, что нативный Opus Android сервер не дообрабатывает (вложение навсегда
 * «not.ready»), и кодирует своим libopus. У Telegram свой libopus с Ogg-обёрткой — те же
 * методы, которыми Telegram пишет свои голосовые: startRecord(путь, 48000) (0 — ошибка),
 * writeFrame(кадр 20 мс, длина), stopRecord(). Они закрытые, поэтому через рефлексию;
 * R8 их не трогает — пакет org.telegram.messenger целиком в keep.
 */
object MaxRecorder {

    private const val SAMPLE_RATE = 48_000
    private const val FRAME_BYTES = 1920 // 20 мс моно PCM16 на 48 кГц
    private const val FRAME_SAMPLES = 960

    private var startRecord: Method? = null
    private var writeFrame: Method? = null
    private var stopRecord: Method? = null

    @Volatile
    private var running = false
    private var thread: Thread? = null
    private var file: File? = null
    private val peaks = ArrayList<Float>()
    @Volatile
    private var bytes = 0L

    val isRecording: Boolean
        get() = running

    /** Сколько уже записано, мс: 96 байт PCM16 моно на миллисекунду при 48 кГц. */
    val elapsedMs: Long
        get() = bytes / 96L

    private fun bind(): Boolean {
        if (startRecord != null) return true
        return try {
            val cls = MediaController::class.java
            startRecord = cls.getDeclaredMethod("startRecord", String::class.java, Int::class.javaPrimitiveType).apply { isAccessible = true }
            writeFrame = cls.getDeclaredMethod("writeFrame", ByteBuffer::class.java, Int::class.javaPrimitiveType).apply { isAccessible = true }
            stopRecord = cls.getDeclaredMethod("stopRecord").apply { isAccessible = true }
            true
        } catch (e: Throwable) {
            MaxLog.e("кодировщик голосовых Telegram недоступен", e)
            false
        }
    }

    /** Начать запись. false — не получилось (нет кодировщика или микрофона). */
    fun start(context: Context): Boolean {
        if (running || !bind()) return false
        val controller = MediaController.getInstance()
        val target = File(context.cacheDir, "max_voice_" + System.currentTimeMillis() + ".ogg")
        val ok = try {
            (startRecord!!.invoke(controller, target.path, SAMPLE_RATE) as Int) != 0
        } catch (e: Throwable) {
            MaxLog.e("startRecord упал", e)
            false
        }
        if (!ok) {
            MaxLog.e("кодировщик не открыл файл ${target.name}")
            return false
        }
        val minBuffer = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val recorder = try {
            AudioRecord(MediaRecorder.AudioSource.MIC, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuffer, FRAME_BYTES * 4))
        } catch (e: Throwable) {
            MaxLog.e("микрофон недоступен", e)
            safeStop(controller)
            return false
        }
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            MaxLog.e("микрофон не инициализировался, состояние ${recorder.state}")
            recorder.release()
            safeStop(controller)
            return false
        }
        file = target
        synchronized(peaks) { peaks.clear() }
        bytes = 0L
        running = true
        recorder.startRecording()
        thread = Thread({ loop(recorder, controller) }, "max-voice").apply { start() }
        return true
    }

    /**
     * Читаем микрофон и отдаём кодировщику ровно по 20 мс. Короткий кадр Telegram
     * принимает за конец записи и ставит конец потока посреди файла, поэтому неполный
     * кадр сначала добираем, а на остановке дополняем тишиной.
     */
    private fun loop(recorder: AudioRecord, controller: MediaController) {
        val frame = ByteBuffer.allocateDirect(FRAME_BYTES).order(ByteOrder.nativeOrder())
        val pcm = ByteArray(FRAME_BYTES)
        var filled = 0
        var emptyReads = 0
        try {
            while (running) {
                val read = recorder.read(pcm, filled, pcm.size - filled)
                if (read <= 0) {
                    emptyReads++
                    continue
                }
                filled += read
                if (filled < pcm.size) continue
                encode(frame, pcm, controller)
                filled = 0
            }
            if (filled > 0) {
                java.util.Arrays.fill(pcm, filled, pcm.size, 0.toByte())
                encode(frame, pcm, controller)
            }
        } catch (e: Throwable) {
            MaxLog.e("запись голосового прервалась", e)
        } finally {
            try {
                recorder.stop()
            } catch (ignored: Throwable) {
            }
            recorder.release()
            safeStop(controller)
            if (emptyReads > 0) MaxLog.i("микрофон: пустых чтений $emptyReads")
        }
    }

    /** Кадр ровно на 20 мс: кодировщик ждёт его целиком, иначе решает, что запись кончилась. */
    private fun encode(frame: ByteBuffer, pcm: ByteArray, controller: MediaController) {
        frame.clear()
        frame.put(pcm, 0, FRAME_BYTES)
        frame.position(0)
        val written = writeFrame!!.invoke(controller, frame, FRAME_BYTES) as Int
        if (written == 0) MaxLog.e("кодировщик отказался писать кадр")
        synchronized(peaks) { peaks.add(peak(frame, FRAME_BYTES)) }
        bytes += FRAME_BYTES
    }

    private fun safeStop(controller: MediaController) {
        try {
            stopRecord?.invoke(controller)
        } catch (e: Throwable) {
            MaxLog.e("stopRecord упал", e)
        }
    }

    /** Пик кадра от 0 до 1. */
    private fun peak(frame: ByteBuffer, bytes: Int): Float {
        var max = 0
        var i = 0
        while (i + 1 < bytes) {
            val sample = Math.abs(frame.getShort(i).toInt())
            if (sample > max) max = sample
            i += 2
        }
        return (max / 32768f).coerceIn(0f, 1f)
    }

    class Result(val file: File, val durationMs: Long, val wave: ByteArray)

    /**
     * Остановить запись. [send] = false — выбросить файл. Колбэк на фоновом потоке,
     * после того как кодировщик дописал и закрыл файл.
     */
    fun stop(send: Boolean, onDone: (Result?) -> Unit) {
        if (!running) {
            onDone(null)
            return
        }
        running = false
        val worker = thread
        val target = file
        Thread {
            try {
                worker?.join(3_000L)
            } catch (ignored: InterruptedException) {
            }
            val total = bytes
            val duration = total / 96L
            if (!send || target == null || duration < 700L) {
                target?.delete()
                onDone(null)
                return@Thread
            }
            val summary = finishOgg(target, total / 2L)
            val copy = if (MaxLog.isDebuggable) keepForDebug(target) else null
            MaxLog.i("голосовое: ${duration} мс, PCM $total байт, файл ${target.length()} байт, $summary" +
                (if (copy != null) ", копия $copy" else ""))
            onDone(Result(target, duration, wave()))
        }.start()
    }

    /**
     * Кодировщик Telegram при остановке сбрасывает страницы, но не ставит на последнюю
     * флаг конца потока, пишет длительность без предварительного пропуска декодера и
     * кладёт по странице на каждые 20 мс. Сервер MAX такой файл считает недокачанным и
     * вечно отвечает attachment.not.ready, поэтому пересобираем контейнер так, как это
     * делает клиент MAX (и Komet): страница заголовка, страница тегов, дальше все
     * звуковые пакеты в как можно меньше страниц, длительность с предпропуском на каждой,
     * конец потока на последней. Звук (пакеты libopus) не трогаем.
     *
     * Возвращает строку для журнала.
     */
    private fun finishOgg(file: File, samples: Long): String {
        val source = try {
            file.readBytes()
        } catch (e: Throwable) {
            MaxLog.e("не прочитать запись для завершения Ogg", e)
            return "файл не прочитан"
        }
        val parsed = try {
            parseOgg(source)
        } catch (e: Throwable) {
            MaxLog.e("не разобрать Ogg", e)
            return "Ogg не разобран"
        }
        if (parsed == null) {
            MaxLog.e("Ogg не разобран: файл ${source.size} байт")
            return "Ogg не разобран"
        }
        val (packets, serial) = parsed
        if (packets.size < 3) {
            MaxLog.e("в записи только ${packets.size} пакетов, звука нет")
            return "пакетов ${packets.size}"
        }
        val head = packets[0]
        val tags = packets[1]
        if (head.size < 12 || String(head, 0, 8, Charsets.US_ASCII) != "OpusHead" ||
            tags.size < 8 || String(tags, 0, 8, Charsets.US_ASCII) != "OpusTags"
        ) {
            MaxLog.e("Ogg не Opus: первый пакет ${head.size} байт")
            return "не Opus"
        }
        val preSkip = (head[10].toInt() and 0xFF) or ((head[11].toInt() and 0xFF) shl 8)
        val audio = packets.subList(2, packets.size)
        val total = audio.size.toLong() * FRAME_SAMPLES
        if (samples > 0 && samples != total) MaxLog.i("Ogg: кадров ${audio.size}, было ${samples} сэмплов")

        val out = ByteArrayOutputStream(source.size + 256)
        var seq = 0
        out.write(page(0x02, 0L, serial, seq++, listOf(head)))
        out.write(page(0x00, 0L, serial, seq++, listOf(tags)))
        var batch = ArrayList<ByteArray>()
        var segments = 0
        var written = 0L
        for (packet in audio) {
            val need = packet.size / 255 + 1
            if (batch.isNotEmpty() && segments + need > 255) {
                out.write(page(0x00, written + preSkip, serial, seq++, batch))
                batch = ArrayList()
                segments = 0
            }
            batch.add(packet)
            segments += need
            written += FRAME_SAMPLES
        }
        out.write(page(0x04, total + preSkip, serial, seq, batch))
        val rebuilt = out.toByteArray()
        try {
            file.writeBytes(rebuilt)
        } catch (e: Throwable) {
            MaxLog.e("не записать завершённый Ogg", e)
            return "не записан"
        }
        return "страниц ${seq + 1}, пакетов ${audio.size}, предпропуск $preSkip"
    }

    /** Пакеты Ogg по порядку и номер потока; null — файл не Ogg или обрезан. */
    private fun parseOgg(bytes: ByteArray): Pair<List<ByteArray>, Int>? {
        val packets = ArrayList<ByteArray>()
        val current = ByteArrayOutputStream()
        var offset = 0
        var serial = -1
        while (offset + 27 <= bytes.size) {
            if (bytes[offset] != 'O'.code.toByte() || bytes[offset + 1] != 'g'.code.toByte() ||
                bytes[offset + 2] != 'g'.code.toByte() || bytes[offset + 3] != 'S'.code.toByte()
            ) return null
            if (serial < 0) serial = readInt(bytes, offset + 14)
            val segments = bytes[offset + 26].toInt() and 0xFF
            if (offset + 27 + segments > bytes.size) return null
            var body = offset + 27 + segments
            for (i in 0 until segments) {
                val size = bytes[offset + 27 + i].toInt() and 0xFF
                if (body + size > bytes.size) return null
                current.write(bytes, body, size)
                body += size
                if (size < 255) {
                    packets.add(current.toByteArray())
                    current.reset()
                }
            }
            offset = body
        }
        if (offset != bytes.size || current.size() > 0 || serial < 0) return null
        return packets to serial
    }

    private fun readInt(bytes: ByteArray, at: Int): Int =
        (bytes[at].toInt() and 0xFF) or ((bytes[at + 1].toInt() and 0xFF) shl 8) or
            ((bytes[at + 2].toInt() and 0xFF) shl 16) or ((bytes[at + 3].toInt() and 0xFF) shl 24)

    /** Страница Ogg с одним или несколькими пакетами и посчитанным CRC. */
    private fun page(type: Int, granule: Long, serial: Int, sequence: Int, packets: List<ByteArray>): ByteArray {
        var segments = 0
        var body = 0
        for (packet in packets) {
            segments += packet.size / 255 + 1
            body += packet.size
        }
        val out = ByteArray(27 + segments + body)
        out[0] = 'O'.code.toByte()
        out[1] = 'g'.code.toByte()
        out[2] = 'g'.code.toByte()
        out[3] = 'S'.code.toByte()
        out[5] = type.toByte()
        for (i in 0 until 8) out[6 + i] = ((granule ushr (8 * i)) and 0xFF).toByte()
        for (i in 0 until 4) out[14 + i] = ((serial ushr (8 * i)) and 0xFF).toByte()
        for (i in 0 until 4) out[18 + i] = ((sequence ushr (8 * i)) and 0xFF).toByte()
        out[26] = segments.toByte()
        var segPos = 27
        var bodyPos = 27 + segments
        for (packet in packets) {
            var left = packet.size
            while (left >= 255) {
                out[segPos++] = 255.toByte()
                left -= 255
            }
            out[segPos++] = left.toByte()
            System.arraycopy(packet, 0, out, bodyPos, packet.size)
            bodyPos += packet.size
        }
        val crc = crc(out)
        out[22] = (crc and 0xFF).toByte()
        out[23] = ((crc ushr 8) and 0xFF).toByte()
        out[24] = ((crc ushr 16) and 0xFF).toByte()
        out[25] = ((crc ushr 24) and 0xFF).toByte()
        return out
    }

    private fun crc(bytes: ByteArray): Int {
        var crc = 0
        for (b in bytes) {
            crc = (crc shl 8) xor OGG_CRC[((crc ushr 24) xor (b.toInt() and 0xFF)) and 0xFF]
        }
        return crc
    }

    /**
     * Копия записи в общий каталог приложения (Android/data/.../files/voice): оттуда файл
     * можно забрать по adb и разобрать. Держим последние пять.
     */
    private fun keepForDebug(file: File): String? {
        return try {
            val root = ApplicationLoader.applicationContext.getExternalFilesDir(null) ?: return null
            val dir = File(root, "voice").apply { mkdirs() }
            val copy = File(dir, file.name)
            file.copyTo(copy, overwrite = true)
            dir.listFiles()?.sortedBy { it.lastModified() }?.dropLast(5)?.forEach { it.delete() }
            copy.path
        } catch (e: Throwable) {
            MaxLog.e("не сохранить копию записи", e)
            null
        }
    }

    /** CRC Ogg: полином 0x04C11DB7, старший бит вперёд, без отражения. */
    private val OGG_CRC = IntArray(256) { index ->
        var value = index shl 24
        repeat(8) {
            value = if (value and 0x80000000.toInt() != 0) {
                (value shl 1) xor 0x04C11DB7
            } else {
                value shl 1
            }
        }
        value
    }

    /** Волна для MAX, как у Komet: 80 столбиков, пики 0..120. */
    private fun wave(): ByteArray {
        val amps = synchronized(peaks) { peaks.toList() }
        val bars = 80
        val out = ByteArray(bars)
        if (amps.isEmpty()) return out
        for (i in 0 until bars) {
            val start = i * amps.size / bars
            val end = maxOf(start + 1, minOf(amps.size, ((i + 1) * amps.size + bars - 1) / bars))
            var peak = 0f
            for (j in start until end) if (amps[j] > peak) peak = amps[j]
            out[i] = (peak * 120).toInt().coerceIn(0, 120).toByte()
        }
        return out
    }
}
