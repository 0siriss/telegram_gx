package org.telegram.max

import android.content.Context
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.telegram.messenger.AndroidUtilities
import org.telegram.ui.ActionBar.BaseFragment
import org.telegram.ui.ActionBar.Theme
import org.telegram.ui.Components.LayoutHelper
import java.util.Collections
import java.util.concurrent.Executors

/** Предпросмотр перед передачей выбранных файлов вызывающему экрану. */
class MaxAttachmentPreviewFragment(
    items: List<Item>,
    private val initialCaption: String = "",
    private val allowMediaEdit: Boolean = true,
    private val onSend: (List<Item>, String, (Throwable?) -> Unit) -> Unit,
) : BaseFragment() {
    data class Item(
        val uri: Uri,
        val name: String,
        val mime: String,
        var edit: MaxAttachmentEdits.Edit = MaxAttachmentEdits.Edit(),
    )

    private val selected = items.toMutableList().also { require(it.isNotEmpty() && it.size <= 10) }
    private val worker = Executors.newSingleThreadExecutor()
    private val epoch = MaxClient.accountEpoch
    private lateinit var rows: LinearLayout
    private lateinit var caption: EditText
    private lateinit var send: TextView
    private var destroyed = false
    private var busy = false
    private var generation = 0
    private var sendOperation = 0

    override fun onBackPressed(invoked: Boolean): Boolean {
        if (busy) return false
        return super.onBackPressed(invoked)
    }

    override fun createView(context: Context): View {
        actionBar.setBackButtonImage(org.telegram.messenger.R.drawable.ic_ab_back)
        actionBar.setTitle("Предпросмотр")
        actionBar.setActionBarMenuOnItemClick(object : org.telegram.ui.ActionBar.ActionBar.ActionBarMenuOnItemClick() {
            override fun onItemClick(id: Int) { if (id == -1 && !busy) finishFragment() }
        })
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite))
        }
        val scroll = ScrollView(context)
        rows = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(rows)
        column.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        caption = EditText(context).apply {
            hint = "Добавить подпись"
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16f)
            setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText))
            setHintTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            maxLines = 4
            setText(initialCaption)
            setPadding(dp(16), dp(10), dp(16), dp(10))
        }
        column.addView(caption, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT))
        send = TextView(context).apply {
            text = "Отправить"
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16f)
            typeface = AndroidUtilities.bold()
            setTextColor(Theme.getColor(Theme.key_featuredStickers_buttonText))
            background = Theme.createRoundRectDrawable(dp(22), Theme.getColor(Theme.key_featuredStickers_addButton))
            setOnClickListener { sendSelected() }
        }
        column.addView(send, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48, 16f, 8f, 16f, 16f))
        renderRows()
        fragmentView = column
        return column
    }

    private fun dp(value: Int) = AndroidUtilities.dp(value.toFloat())

    private fun renderRows() {
        val token = ++generation
        rows.removeAllViews()
        val context = rows.context
        selected.forEach { item ->
            val row = LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(8), dp(16), dp(8))
            }
            val image = ImageView(context).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundGray))
                contentDescription = "Предпросмотр"
            }
            row.addView(image, LinearLayout.LayoutParams(dp(72), dp(72)))
            val label = TextView(context).apply {
                text = item.name.ifBlank { "Файл" } + "\n" + item.mime
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f)
                setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText))
                maxLines = 2
                setPadding(dp(12), 0, dp(8), 0)
            }
            row.addView(label, LinearLayout.LayoutParams(0, -2, 1f))
            val isPhoto = item.mime.startsWith("image/", ignoreCase = true)
            val isVideo = item.mime.startsWith("video/", ignoreCase = true)
            var videoDuration: Long? = null
            if (allowMediaEdit && (isPhoto || isVideo)) {
                val edit = TextView(context).apply {
                    text = "Изменить"
                    gravity = Gravity.CENTER
                    setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText2))
                    setPadding(dp(6), 0, dp(6), 0)
                    setOnClickListener {
                        if (busy || destroyed || epoch != MaxClient.accountEpoch) return@setOnClickListener
                        val onSave: (MaxAttachmentEdits.Edit) -> Unit = { result ->
                            if (!busy && !destroyed && epoch == MaxClient.accountEpoch) {
                                item.edit = result
                                renderRows()
                            }
                        }
                        if (isPhoto) MaxAttachmentEdits.showPhotoEditor(context, item.uri, item.edit, onSave)
                        else MaxAttachmentEdits.showVideoEditor(context, item.edit, videoDuration, onSave)
                    }
                }
                row.addView(edit, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(48)))
            }
            val remove = TextView(context).apply {
                text = "✕"
                gravity = Gravity.CENTER
                contentDescription = "Удалить ${item.name}"
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 20f)
                setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText))
                setOnClickListener {
                    if (!busy && !destroyed) {
                        selected.remove(item)
                        if (selected.isEmpty()) finishFragment() else renderRows()
                    }
                }
            }
            row.addView(remove, LinearLayout.LayoutParams(dp(48), dp(48)))
            rows.addView(row)
            if (isPhoto || isVideo) {
                val edit = item.edit
                worker.execute {
                    var duration: Long? = null
                    val bitmap = try {
                        if (isVideo) {
                            val retriever = MediaMetadataRetriever()
                            try {
                                retriever.setDataSource(context, item.uri)
                                duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
                                val timeUs = (edit.videoStartMs ?: 0L) * 1000
                                if (android.os.Build.VERSION.SDK_INT >= 27) {
                                    retriever.getScaledFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 256, 256)
                                } else null
                            } finally {
                                retriever.release()
                            }
                        } else if (!edit.isDefault) {
                            MaxAttachmentEdits.openEditedPhoto(context, item.uri, edit).use {
                                BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = 4 })
                            }
                        } else {
                            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                            context.contentResolver.openInputStream(item.uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
                            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) null else {
                                var sample = 1
                                while (bounds.outWidth / sample > 512 || bounds.outHeight / sample > 512) sample *= 2
                                context.contentResolver.openInputStream(item.uri)?.use {
                                    BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
                                }
                            }
                        }
                    } catch (_: Exception) { null } catch (_: OutOfMemoryError) { null }
                    AndroidUtilities.runOnUIThread {
                        if (!destroyed && token == generation && epoch == MaxClient.accountEpoch) {
                            videoDuration = duration
                            if (isVideo) image.rotation = edit.rotationDegrees.toFloat()
                            image.setImageBitmap(bitmap)
                        } else bitmap?.recycle()
                    }
                }
            }
        }
    }

    private fun sendSelected() {
        if (destroyed || busy || selected.isEmpty() || epoch != MaxClient.accountEpoch) return
        busy = true
        caption.isEnabled = false
        send.text = "Сохранение…"
        send.isEnabled = false
        send.alpha = 0.5f
        val operation = ++sendOperation
        val snapshot = Collections.unmodifiableList(ArrayList(selected))
        val complete: (Throwable?) -> Unit = { error -> AndroidUtilities.runOnUIThread {
            if (destroyed || operation != sendOperation || epoch != MaxClient.accountEpoch) return@runOnUIThread
            sendOperation++
            busy = false
            caption.isEnabled = true
            send.text = "Отправить"
            send.isEnabled = true
            send.alpha = 1f
            if (error == null) finishFragment() else {
                val context = parentActivity ?: return@runOnUIThread
                showDialog(org.telegram.ui.ActionBar.AlertDialog.Builder(context)
                    .setTitle("Не удалось сохранить вложения")
                    .setMessage(MaxLog.describe(error))
                    .setPositiveButton("Хорошо", null).create())
            }
        } }
        try { onSend(snapshot, caption.text.toString(), complete) } catch (error: Exception) { complete(error) }
    }

    override fun onFragmentDestroy() {
        destroyed = true
        generation++
        sendOperation++
        worker.shutdownNow()
        super.onFragmentDestroy()
    }
}
