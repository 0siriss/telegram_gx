package org.telegram.max

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.media.ExifInterface
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.MediaController
import org.telegram.messenger.VideoEditedInfo
import org.telegram.messenger.video.MediaCodecVideoConvertor
import org.telegram.ui.ActionBar.AlertDialog
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min

/** Non-destructive media edits applied while staging the outgoing upload. */
object MaxAttachmentEdits {
    data class Edit(
        val rotationDegrees: Int = 0,
        val centerCropAspect: Float? = null,
        val videoStartMs: Long? = null,
        val videoEndMs: Long? = null,
    ) {
        init {
            require(rotationDegrees in setOf(0, 90, 180, 270))
            require(centerCropAspect == null || centerCropAspect in 0.1f..10f)
            require(videoStartMs == null || videoStartMs >= 0)
            require(videoEndMs == null || videoEndMs > 0)
            require(videoStartMs == null || videoEndMs == null || videoEndMs > videoStartMs)
        }

        val isDefault: Boolean get() = rotationDegrees == 0 && centerCropAspect == null && videoStartMs == null && videoEndMs == null
    }

    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val cropChoices = arrayOf(null, 1f, 4f / 3f, 3f / 4f, 16f / 9f, 9f / 16f)
    private val cropLabels = arrayOf("Исходный", "1:1", "4:3", "3:4", "16:9", "9:16")
    private const val MAX_VIDEO_BYTES = 100L * 1024 * 1024
    private const val MAX_VIDEO_EDGE = 1280

    /** Opens a small preview editor. The original Uri is never modified. */
    fun showPhotoEditor(context: Context, uri: Uri, initial: Edit = Edit(), onSave: (Edit) -> Unit) {
        worker.execute {
            val bitmap = try { loadBitmap(context, uri, 1_000_000) } catch (_: Exception) { null } catch (_: OutOfMemoryError) { null }
            main.post {
                if (bitmap == null) {
                    AlertDialog.Builder(context).setMessage("Не удалось открыть фото для редактирования")
                        .setPositiveButton("Хорошо", null).show()
                    return@post
                }
                showEditorDialog(context, uri, bitmap, initial, onSave)
            }
        }
    }

    /** Returns an encoded JPEG stream with edits applied; caller owns and closes it. */
    fun openEditedPhoto(context: Context, uri: Uri, edit: Edit): InputStream {
        require(!edit.isDefault) { "Default edit should use the original photo stream" }
        require(edit.rotationDegrees != 0 || edit.centerCropAspect != null) { "Edit has no photo operations" }
        val source = loadBitmap(context, uri, 12_000_000)
            ?: throw IllegalArgumentException("Unable to decode selected photo")
        val edited = try { transform(source, edit) } finally { source.recycle() }
        return try {
            ByteArrayOutputStream().use { output ->
                check(edited.compress(Bitmap.CompressFormat.JPEG, 92, output)) { "Unable to encode edited photo" }
                ByteArrayInputStream(output.toByteArray())
            }
        } finally {
            edited.recycle()
        }
    }

    /** Remuxes a video to app cache with an optional trim and rotation hint. Delete happens on stream close. */
    fun openEditedVideo(context: Context, uri: Uri, edit: Edit): InputStream {
        require(edit.rotationDegrees != 0 || edit.centerCropAspect != null || edit.videoStartMs != null || edit.videoEndMs != null) {
            "Video edits are empty"
        }
        if (edit.centerCropAspect != null) return transcodeCroppedVideo(context, uri, edit)
        val source = context.contentResolver.openFileDescriptor(uri, "r")
            ?: throw IllegalArgumentException("Unable to open selected video")
        val output = File.createTempFile("max_outgoing_edit_", ".mp4", context.cacheDir)
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        try {
            source.use { descriptor -> extractor.setDataSource(descriptor.fileDescriptor) }
            val mappings = HashMap<Int, Int>()
            var videoRotation = edit.rotationDegrees
            for (index in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(index)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (!mime.startsWith("video/") && !mime.startsWith("audio/")) continue
                extractor.selectTrack(index)
                mappings[index] = if (muxer == null) {
                    muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                    muxer!!.addTrack(format)
                } else muxer!!.addTrack(format)
                if (mime.startsWith("video/") && format.containsKey("rotation-degrees")) {
                    videoRotation = (videoRotation + format.getInteger("rotation-degrees")) % 360
                }
            }
            val activeMuxer = muxer ?: throw IllegalArgumentException("No audio or video tracks found")
            require(mappings.keys.any { extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true }) {
                "Selected file has no video track"
            }
            activeMuxer.setOrientationHint(videoRotation)
            val requestedStartUs = (edit.videoStartMs ?: 0L) * 1000L
            val requestedEndUs = edit.videoEndMs?.times(1000L) ?: Long.MAX_VALUE
            extractor.seekTo(requestedStartUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val actualStartUs = extractor.sampleTime.coerceAtLeast(0L)
            activeMuxer.start()
            val maxBuffer = mappings.keys.maxOfOrNull { track ->
                val format = extractor.getTrackFormat(track)
                if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) else 1024 * 1024
            } ?: (1024 * 1024)
            val buffer = java.nio.ByteBuffer.allocateDirect(maxBuffer.coerceIn(1024 * 1024, 8 * 1024 * 1024))
            val info = android.media.MediaCodec.BufferInfo()
            while (true) {
                val track = extractor.sampleTrackIndex
                val timeUs = extractor.sampleTime
                if (track < 0 || timeUs < 0 || timeUs > requestedEndUs) break
                buffer.clear()
                val size = extractor.readSampleData(buffer, 0)
                if (size < 0) break
                info.set(0, size, (timeUs - actualStartUs).coerceAtLeast(0L), extractor.sampleFlags)
                mappings[track]?.let { activeMuxer.writeSampleData(it, buffer, info) }
                require(output.length() <= MAX_VIDEO_BYTES) { "Видео больше 100 МБ" }
                if (!extractor.advance()) break
            }
            activeMuxer.stop()
            require(output.length() <= MAX_VIDEO_BYTES) { "Видео больше 100 МБ" }
            return DeletingInputStream(output)
        } catch (error: Exception) {
            output.delete()
            throw error
        } finally {
            try { muxer?.release() } catch (_: Exception) { }
            extractor.release()
        }
    }

    private fun transcodeCroppedVideo(context: Context, uri: Uri, edit: Edit): InputStream {
        val input = File.createTempFile("max_video_source_", ".media", context.cacheDir)
        val output = File.createTempFile("max_video_edited_", ".mp4", context.cacheDir)
        try {
            context.contentResolver.openInputStream(uri)?.use { source ->
                input.outputStream().use { target ->
                    val buffer = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val read = source.read(buffer)
                        if (read < 0) break
                        total += read
                        require(total <= MAX_VIDEO_BYTES) { "Видео больше 100 МБ" }
                        target.write(buffer, 0, read)
                    }
                }
            } ?: throw IllegalArgumentException("Не удалось открыть выбранное видео")

            val metadata = MediaMetadataRetriever()
            val width: Int
            val height: Int
            val durationMs: Long
            val originalRotation: Int
            val bitrate: Int
            try {
                metadata.setDataSource(input.absolutePath)
                width = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                height = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                durationMs = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                originalRotation = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
                bitrate = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toIntOrNull() ?: 2_000_000
            } finally { metadata.release() }
            require(width > 0 && height > 0 && durationMs > 0) { "Не удалось прочитать параметры видео" }

            val startMs = (edit.videoStartMs ?: 0L).coerceIn(0L, durationMs)
            val endMs = (edit.videoEndMs ?: durationMs).coerceIn(startMs, durationMs)
            require(endMs > startMs) { "Проверьте начало и конец обрезки" }
            val rotation = ((originalRotation + edit.rotationDegrees) % 360 + 360) % 360
            val quarterTurn = rotation % 180 != 0
            val rotatedWidth = if (quarterTurn) height else width
            val rotatedHeight = if (quarterTurn) width else height
            val sourceAspect = rotatedWidth.toFloat() / rotatedHeight
            val aspect = edit.centerCropAspect!!
            val crop = MediaController.CropState().apply {
                if (sourceAspect > aspect) cropPw = aspect / sourceAspect else cropPh = sourceAspect / aspect
                transformRotation = edit.rotationDegrees
                orientation = rotation
            }
            val cropWidth = rotatedWidth * crop.cropPw
            val cropHeight = rotatedHeight * crop.cropPh
            val longest = min(MAX_VIDEO_EDGE.toFloat(), max(cropWidth, cropHeight))
            var resultWidth = if (aspect >= 1f) longest.toInt() else (longest * aspect).toInt()
            var resultHeight = if (aspect >= 1f) (longest / aspect).toInt() else longest.toInt()
            resultWidth = (resultWidth.coerceAtLeast(2) / 2) * 2
            resultHeight = (resultHeight.coerceAtLeast(2) / 2) * 2
            // The converter swaps these dimensions for a quarter turn before configuring the encoder.
            crop.transformWidth = if (quarterTurn) resultHeight else resultWidth
            crop.transformHeight = if (quarterTurn) resultWidth else resultHeight
            val editedInfo = VideoEditedInfo().apply {
                originalPath = input.absolutePath
                originalWidth = width
                originalHeight = height
                originalDuration = durationMs * 1000L
                startTime = startMs * 1000L
                endTime = endMs * 1000L
                rotationValue = rotation
                this.resultWidth = resultWidth
                this.resultHeight = resultHeight
                originalBitrate = bitrate
                this.bitrate = min(bitrate, 2_500_000)
                framerate = 30
                cropState = crop
                muted = false
                volume = 1f
            }
            var tooLarge = false
            val callback = object : MediaController.VideoConvertorListener {
                override fun checkConversionCanceled(): Boolean = tooLarge
                override fun didWriteData(availableSize: Long, progress: Float) {
                    if (output.length() > MAX_VIDEO_BYTES) tooLarge = true
                }
            }
            val params = MediaCodecVideoConvertor.ConvertVideoParams.of(
                input.absolutePath, output, 0L, rotation, false,
                width, height, resultWidth, resultHeight, 30, editedInfo.bitrate, bitrate,
                editedInfo.startTime, editedInfo.endTime, -1L, true, editedInfo.endTime - editedInfo.startTime,
                callback, editedInfo
            )
            val failed = MediaCodecVideoConvertor().convertVideo(params)
            require(!tooLarge) { "Отредактированное видео больше 100 МБ" }
            require(!failed && output.isFile && output.length() > 0L && output.length() <= MAX_VIDEO_BYTES) {
                "Не удалось обработать видео"
            }
            return DeletingInputStream(output)
        } catch (error: Exception) {
            output.delete()
            throw error
        } finally {
            input.delete()
        }
    }

    /** Trim, rotate and crop controls. The caller reads the duration off the UI thread. */
    fun showVideoEditor(context: Context, initial: Edit = Edit(), durationMs: Long?, onSave: (Edit) -> Unit) {
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(AndroidUtilities.dp(20f), AndroidUtilities.dp(12f), AndroidUtilities.dp(20f), AndroidUtilities.dp(8f))
        }
        fun field(label: String, ms: Long?): EditText = EditText(context).apply {
            hint = label
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setSingleLine(true)
            ms?.let { setText(java.math.BigDecimal.valueOf(it, 3).stripTrailingZeros().toPlainString()) }
        }
        val start = field("Начало, секунды", initial.videoStartMs ?: 0L)
        val end = field("Конец, секунды", initial.videoEndMs ?: durationMs)
        content.addView(start, LinearLayout.LayoutParams(-1, AndroidUtilities.dp(52f)))
        content.addView(end, LinearLayout.LayoutParams(-1, AndroidUtilities.dp(52f)))
        var rotation = initial.rotationDegrees
        var cropIndex = cropChoices.indices.firstOrNull { cropChoices[it] == initial.centerCropAspect } ?: 0
        val rotate = TextView(context).apply {
            gravity = Gravity.CENTER
            setPadding(AndroidUtilities.dp(12f), AndroidUtilities.dp(12f), AndroidUtilities.dp(12f), AndroidUtilities.dp(12f))
            text = "Поворот: $rotation°"
            setOnClickListener { rotation = (rotation + 90) % 360; text = "Поворот: $rotation°" }
        }
        content.addView(rotate, LinearLayout.LayoutParams(-1, AndroidUtilities.dp(48f)))
        val crop = TextView(context).apply {
            gravity = Gravity.CENTER
            setPadding(AndroidUtilities.dp(12f), AndroidUtilities.dp(12f), AndroidUtilities.dp(12f), AndroidUtilities.dp(12f))
            text = "Кадр: ${cropLabels[cropIndex]}"
            setOnClickListener { cropIndex = (cropIndex + 1) % cropChoices.size; text = "Кадр: ${cropLabels[cropIndex]}" }
        }
        content.addView(crop, LinearLayout.LayoutParams(-1, AndroidUtilities.dp(48f)))
        AlertDialog.Builder(context)
            .setTitle("Изменить видео")
            .setView(content)
            .setPositiveButton("Применить") { _, _ ->
                fun parseTime(value: String): Long? = runCatching {
                    value.replace(',', '.').toBigDecimal().movePointRight(3).longValueExact()
                        .takeIf { it in 0..Long.MAX_VALUE / 1000 }
                }.getOrNull()
                val startMs = parseTime(start.text.toString())
                val endMs = if (end.text.isBlank()) durationMs else parseTime(end.text.toString())
                if (startMs == null || (endMs == null && end.text.isNotBlank()) ||
                    (endMs != null && (endMs <= startMs || (durationMs != null && endMs > durationMs)))) {
                    android.widget.Toast.makeText(context, "Проверьте начало и конец обрезки", android.widget.Toast.LENGTH_SHORT).show()
                } else {
                    onSave(Edit(rotationDegrees = rotation, centerCropAspect = cropChoices[cropIndex],
                        videoStartMs = startMs.takeIf { it > 0L },
                        videoEndMs = endMs?.takeUnless { it == durationMs }))
                }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private class DeletingInputStream(file: File) : FileInputStream(file) {
        private val temp = file
        override fun close() {
            try { super.close() } finally { temp.delete() }
        }
    }

    private fun showEditorDialog(context: Context, uri: Uri, source: Bitmap, initial: Edit, onSave: (Edit) -> Unit) {
        var edit = initial
        var cropIndex = cropChoices.indices.minByOrNull { index ->
            if (cropChoices[index] == edit.centerCropAspect) 0 else 1
        } ?: 0
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(AndroidUtilities.dp(16f), AndroidUtilities.dp(8f), AndroidUtilities.dp(16f), AndroidUtilities.dp(8f))
        }
        val image = ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
        content.addView(image, LinearLayout.LayoutParams(-1, AndroidUtilities.dp(300f)))
        val controls = LinearLayout(context).apply { gravity = Gravity.CENTER }
        val rotate = TextView(context).apply { text = "Повернуть"; setPadding(16, 12, 16, 12) }
        val crop = TextView(context).apply { setPadding(16, 12, 16, 12) }
        controls.addView(rotate)
        controls.addView(crop)
        content.addView(controls)
        var dialog: AlertDialog? = null
        var rendered: Bitmap? = null
        fun redraw() {
            val preview = try { transform(source, edit) } catch (_: Exception) { null }
            if (rendered !== source) rendered?.recycle()
            rendered = preview
            image.setImageBitmap(preview)
            crop.text = "Кадр: ${cropLabels[cropIndex]}"
        }
        rotate.setOnClickListener { edit = edit.copy(rotationDegrees = (edit.rotationDegrees + 90) % 360); redraw() }
        crop.setOnClickListener {
            cropIndex = (cropIndex + 1) % cropChoices.size
            edit = edit.copy(centerCropAspect = cropChoices[cropIndex])
            redraw()
        }
        redraw()
        dialog = AlertDialog.Builder(context)
            .setTitle("Изменить фото")
            .setView(content)
            .setPositiveButton("Применить") { _, _ -> onSave(edit) }
            .setNegativeButton("Отмена", null)
            .create()
        dialog.setOnDismissListener {
            if (rendered !== source) rendered?.recycle()
            source.recycle()
        }
        dialog.show()
    }

    private fun loadBitmap(context: Context, uri: Uri, maxPixels: Long): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth.toLong() / sample * (bounds.outHeight.toLong() / sample) > maxPixels) sample *= 2
        val decoded = context.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
        } ?: return null
        val orientation = try {
            context.contentResolver.openInputStream(uri)?.use { ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL) }
                ?: ExifInterface.ORIENTATION_NORMAL
        } catch (_: Throwable) { ExifInterface.ORIENTATION_NORMAL }
        val degrees = when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90, ExifInterface.ORIENTATION_TRANSPOSE -> 90
            ExifInterface.ORIENTATION_ROTATE_180 -> 180
            ExifInterface.ORIENTATION_ROTATE_270, ExifInterface.ORIENTATION_TRANSVERSE -> 270
            else -> 0
        }
        if (degrees == 0) return decoded
        val oriented = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, Matrix().apply { postRotate(degrees.toFloat()) }, true)
        if (oriented !== decoded) decoded.recycle()
        return oriented
    }

    private fun transform(source: Bitmap, edit: Edit): Bitmap {
        var bitmap = if (edit.rotationDegrees == 0) source else Bitmap.createBitmap(
            source, 0, 0, source.width, source.height,
            Matrix().apply { postRotate(edit.rotationDegrees.toFloat()) }, true
        )
        val aspect = edit.centerCropAspect
        if (aspect != null) {
            val current = bitmap.width.toFloat() / bitmap.height
            val cropWidth: Int
            val cropHeight: Int
            if (current > aspect) {
                cropHeight = bitmap.height
                cropWidth = max(1, (cropHeight * aspect).toInt())
            } else {
                cropWidth = bitmap.width
                cropHeight = max(1, (cropWidth / aspect).toInt())
            }
            val cropped = Bitmap.createBitmap(bitmap, (bitmap.width - cropWidth) / 2, (bitmap.height - cropHeight) / 2, min(bitmap.width, cropWidth), min(bitmap.height, cropHeight))
            if (cropped !== bitmap && bitmap !== source) bitmap.recycle()
            bitmap = cropped
        }
        return bitmap
    }
}
