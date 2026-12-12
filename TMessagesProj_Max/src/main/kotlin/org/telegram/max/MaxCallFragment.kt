package org.telegram.max

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.GridLayout
import android.view.View
import android.widget.Chronometer
import android.os.SystemClock
import android.util.TypedValue
import android.widget.LinearLayout
import android.widget.TextView
import android.media.projection.MediaProjectionManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import org.telegram.messenger.AndroidUtilities
import org.telegram.ui.ActionBar.BaseFragment
import org.telegram.messenger.R
import org.telegram.ui.Components.BackupImageView
import org.telegram.ui.Components.voip.AcceptDeclineView
import org.telegram.ui.Components.voip.VoIpGradientLayout
import org.telegram.ui.Components.voip.VoIPBackgroundProvider
import org.telegram.ui.Components.voip.VoIPToggleButton
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer

/** MAX-only call screen. */
class MaxCallFragment(private val callId: String, private val autoAccept: Boolean = false) : BaseFragment() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var destroyed = false
    private var current: MaxCalls.Snapshot? = null
    private lateinit var root: FrameLayout
    private lateinit var backdrop: VoIpGradientLayout
    private lateinit var avatar: BackupImageView
    private lateinit var timer: Chronometer
    private lateinit var incoming: AcceptDeclineView
    private lateinit var more: TextView
    private var startedAt = 0L
    private var avatarKey: Triple<Long, String, String?>? = null
    private val buttons = mutableListOf<VoIPToggleButton>()
    private lateinit var title: TextView
    private lateinit var status: TextView
    private lateinit var detail: TextView
    private lateinit var controls: LinearLayout
    private lateinit var videoBox: FrameLayout
    private val remoteRenderers = linkedMapOf<String?, SurfaceViewRenderer>()
    private var renderedVideoMids: List<String?>? = null
    private var localRenderer: SurfaceViewRenderer? = null
    private var renderersMedia: MaxCallMedia? = null
    private var autoAcceptHandled = false

    override fun onBecomeFullyVisible() {
        super.onBecomeFullyVisible()
        if (!autoAccept || autoAcceptHandled) return
        autoAcceptHandled = true
        requestAccept()
    }

    override fun createView(context: Context): android.view.View {
        actionBar.setAddToContainer(false)
        root = FrameLayout(context)
        backdrop = VoIpGradientLayout(context, false, VoIPBackgroundProvider())
        root.addView(backdrop, FrameLayout.LayoutParams(-1, -1))
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, dp(8), 0, dp(8))
        }
        root.addView(column, FrameLayout.LayoutParams(-1, -1))
        if (Build.VERSION.SDK_INT >= 21) root.setOnApplyWindowInsetsListener { _, insets ->
            column.setPadding(insets.systemWindowInsetLeft, dp(8) + insets.systemWindowInsetTop,
                insets.systemWindowInsetRight, dp(8) + insets.systemWindowInsetBottom)
            insets
        }
        fun label(size: Float) = TextView(context).apply {
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, size)
            setPadding(dp(12), 0, dp(12), 0)
        }
        val compact = context.resources.configuration.screenHeightDp < 480
        more = label(15f).apply { text = "Ещё ⋯"; minHeight = dp(48); setOnClickListener { showMore() } }
        column.addView(more, LinearLayout.LayoutParams(-2, -2).apply { gravity = Gravity.END })
        val stage = FrameLayout(context)
        column.addView(stage, LinearLayout.LayoutParams(-1, 0, 1f))
        avatar = BackupImageView(context)
        val size = if (compact) 52 else 112
        stage.addView(avatar, FrameLayout.LayoutParams(dp(size), dp(size), Gravity.CENTER))
        videoBox = FrameLayout(context)
        stage.addView(videoBox, FrameLayout.LayoutParams(-1, -1))
        title = label(if (compact) 22f else 28f).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END }
        status = label(16f).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
        detail = label(14f).apply { setTextColor(0xE0FFFFFF.toInt()); setPadding(0, dp(2), 0, dp(8)) }
        column.addView(title); column.addView(status)
        timer = Chronometer(context).apply {
            gravity = Gravity.CENTER; setTextColor(Color.WHITE); setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16f)
        }
        column.addView(timer); column.addView(detail)
        incoming = AcceptDeclineView(context).apply {
            visibility = View.GONE
            setListener(object : AcceptDeclineView.Listener {
                override fun onAccept() { if (current?.phase == MaxCalls.Phase.RINGING) requestAccept() }
                override fun onDecline() { MaxCalls.end(callId) }
            })
        }
        column.addView(incoming, LinearLayout.LayoutParams(-1, dp(if (compact) 120 else 186)))
        controls = LinearLayout(context).apply {
            gravity = Gravity.CENTER
            orientation = LinearLayout.HORIZONTAL
        }
        repeat(4) {
            val button = VoIPToggleButton(context, 52f)
            buttons.add(button)
            controls.addView(button, LinearLayout.LayoutParams(0, dp(84), 1f))
        }
        column.addView(controls, LinearLayout.LayoutParams(-1, -2))
        fragmentView = root
        scope.launch {
            try {
                MaxCalls.current.collect { snapshot ->
                    if (!destroyed && snapshot?.id == callId) render(snapshot)
                    else if (!destroyed && current != null && snapshot?.id != callId) finishFragment()
                }
            } catch (_: CancellationException) {
            }
        }
        MaxCalls.current.value?.takeIf { it.id == callId }?.let(::render)
        return root
    }

    private fun render(snapshot: MaxCalls.Snapshot) {
        val previous = current?.phase
        current = snapshot
        val name = snapshot.title.ifBlank { if (snapshot.conference) "Конференция MAX" else "Собеседник MAX" }
        title.text = name
        val key = Triple(snapshot.peerId, name, if (!snapshot.conference) MaxContacts.get(snapshot.peerId)?.avatarUrl else null)
        if (key != avatarKey) {
            avatarKey = key
            MaxImages.bindAvatar(avatar, key.first, key.second, key.third, 112)
        }
        status.text = when (snapshot.phase) {
            MaxCalls.Phase.RINGING -> "Входящий звонок"
            MaxCalls.Phase.DIALING -> "Вызов…"
            MaxCalls.Phase.CONNECTING -> "Соединение…"
            MaxCalls.Phase.ACTIVE -> ""
            MaxCalls.Phase.RECONNECTING -> "Восстанавливаем соединение…"
            MaxCalls.Phase.ENDED -> "Звонок завершён"
            MaxCalls.Phase.FAILED -> snapshot.problem?.takeIf { it.isNotBlank() } ?: "Не удалось соединиться"
        }
        detail.text = if (snapshot.conference) "Участники: ${snapshot.participants.size}"
            else if (snapshot.video) "Видеозвонок" else "Аудиозвонок"
        val ringing = snapshot.phase == MaxCalls.Phase.RINGING
        val active = snapshot.phase == MaxCalls.Phase.ACTIVE
        val terminal = snapshot.phase == MaxCalls.Phase.ENDED || snapshot.phase == MaxCalls.Phase.FAILED
        incoming.visibility = if (ringing) View.VISIBLE else View.GONE
        controls.visibility = if (ringing) View.GONE else View.VISIBLE
        if (previous != snapshot.phase) {
            if (ringing) incoming.setRetryMod(false) else incoming.stopAnimations()
            if (active) {
                if (startedAt == 0L) startedAt = SystemClock.elapsedRealtime()
                timer.base = startedAt; timer.start()
                backdrop.switchToCallConnected(root.width / 2, root.height / 2, previous != null)
            } else timer.stop()
        }
        timer.visibility = if (active) View.VISIBLE else View.GONE
        status.visibility = if (active) View.GONE else View.VISIBLE
        more.visibility = if (active && (snapshot.camera || snapshot.conference)) View.VISIBLE else View.INVISIBLE
        if (terminal) releaseRenderers() else showVideo(snapshot)
        if (ringing) return
        fun button(i: Int, icon: Int, text: String, description: String, selected: Boolean = false,
                   cross: Boolean = false, red: Boolean = false, action: () -> Unit) {
            buttons[i].apply {
                visibility = View.VISIBLE
                setData(icon, if (selected) Color.BLACK else Color.WHITE,
                    if (red) 0xFFF01D2C.toInt() else if (selected) Color.WHITE else 0x55000000,
                    text, cross, false)
                contentDescription = description
                setOnClickListener { if (!destroyed) action() }
            }
        }
        if (terminal) {
            buttons.take(3).forEach { it.visibility = View.GONE }
            button(3, R.drawable.ic_close_white, "Закрыть", "Закрыть окно звонка") { finishFragment() }
            if (snapshot.phase == MaxCalls.Phase.ENDED && previous != snapshot.phase)
                AndroidUtilities.runOnUIThread({ if (!destroyed && current?.phase == MaxCalls.Phase.ENDED) finishFragment() }, 1000)
            return
        }
        button(0, R.drawable.calls_speaker, "Динамик", if (snapshot.speaker) "Выключить громкую связь" else "Включить громкую связь", snapshot.speaker) { MaxCalls.toggleSpeaker(callId) }
        if (active) button(1, R.drawable.calls_video, "Камера", if (snapshot.camera) "Выключить камеру" else "Включить камеру", snapshot.camera, !snapshot.camera) {
            if (permissionGranted(Manifest.permission.CAMERA)) MaxCalls.toggleCamera(callId)
            else requestCallPermission(Manifest.permission.CAMERA)
        } else buttons[1].visibility = View.GONE
        button(2, R.drawable.calls_unmute, "Микрофон", if (snapshot.microphone) "Выключить микрофон" else "Включить микрофон", !snapshot.microphone, !snapshot.microphone) { MaxCalls.toggleMic(callId) }
        button(3, R.drawable.calls_decline, "Завершить", "Завершить звонок", red = true) { MaxCalls.end(callId) }
    }

    private fun showMore() {
        val snapshot = current?.takeIf { it.phase == MaxCalls.Phase.ACTIVE } ?: return
        val context = parentActivity ?: return
        val options = mutableListOf<Pair<String, () -> Unit>>()
        fun item(text: String, action: () -> Unit) { options.add(text to action) }
        if (snapshot.camera) item("Сменить камеру") { MaxCalls.switchCamera(callId) }
        if (snapshot.conference) {
            if (snapshot.participants.isNotEmpty()) item("Участники · ${snapshot.participants.size}") { showParticipantsDialog(snapshot) }
            if (!snapshot.organizer) item("Поднять руку") {
                MaxCalls.participantCommand(callId, "raise-hand")
            }
            item(if (snapshot.screenSharing) "Остановить показ" else "Показать экран") {
                if (snapshot.screenSharing) MaxCalls.setScreenSharing(callId, null)
                else requestScreenCapture()
            }
            if (snapshot.organizer) {
                item("Включить зал ожидания") { MaxCalls.participantCommand(callId, "enable-waiting-hall") }
                item("Выключить зал ожидания") { MaxCalls.participantCommand(callId, "disable-waiting-hall") }
                snapshot.joinLink?.takeIf { it.isNotBlank() }?.let { link ->
                    item("Поделиться ссылкой") { shareJoinLink(link) }
                }
            }
        }
        showDialog(org.telegram.ui.ActionBar.AlertDialog.Builder(context).setTitle("Действия")
            .setItems(options.map { it.first }.toTypedArray()) { _, i ->
                if (current?.phase == MaxCalls.Phase.ACTIVE) options.getOrNull(i)?.second?.invoke()
            }.setNegativeButton("Закрыть", null).create())
    }

    private fun requestAccept() {
        if (permissionGranted(Manifest.permission.RECORD_AUDIO)) {
            MaxCalls.accept(callId)
        }
        else requestCallPermission(Manifest.permission.RECORD_AUDIO)
    }

    private fun showVideo(snapshot: MaxCalls.Snapshot) {
        val hasVideo = snapshot.video || snapshot.camera || snapshot.screenSharing || snapshot.videoSlots.isNotEmpty()
        if (!::videoBox.isInitialized || !hasVideo || snapshot.phase == MaxCalls.Phase.RINGING) {
            releaseRenderers()
            return
        }
        val media = MaxCalls.media(callId) ?: return
        val egl = media.eglContext() ?: return
        val context = parentActivity ?: return
        if (renderersMedia !== media) {
            releaseRenderers()
            val local = SurfaceViewRenderer(context).apply {
                init(egl, rendererEvents())
                setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
                setEnableHardwareScaler(true)
                setMirror(true)
                (this as? android.view.SurfaceView)?.setZOrderMediaOverlay(true)
            }
            localRenderer = local
            renderersMedia = media
            renderedVideoMids = null
            media.attachLocalRenderer(local)
        }
        localRenderer?.visibility = if (snapshot.camera) View.VISIBLE else View.GONE

        val slots = snapshot.videoSlots.take(if (snapshot.conference) 4 else 1)
        val desiredMids = slots.mapTo(linkedSetOf()) { it.mid }
        remoteRenderers.keys.filterNot { it in desiredMids }.toList().forEach { mid ->
            remoteRenderers.remove(mid)?.let { renderer ->
                media.detachRemoteRenderer(mid, renderer)
                renderer.release()
            }
        }

        slots.forEach { slot ->
            if (slot.mid !in remoteRenderers) {
                val renderer = SurfaceViewRenderer(context).apply {
                    init(egl, rendererEvents())
                    setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
                    setEnableHardwareScaler(true)
                }
                remoteRenderers[slot.mid] = renderer
                media.attachRemoteRenderer(slot.mid, renderer)
            }
        }

        val slotMids = slots.map { it.mid }
        if (renderedVideoMids != slotMids) {
            videoBox.removeAllViews()
            val remoteViews = slots.mapNotNull { slot -> remoteRenderers[slot.mid] }
            if (remoteViews.isNotEmpty()) {
                val columns = if (remoteViews.size > 1) 2 else 1
                val rows = (remoteViews.size + columns - 1) / columns
                val grid = GridLayout(context).apply {
                    columnCount = columns
                    rowCount = rows
                }
                remoteViews.forEachIndexed { index, renderer ->
                    (renderer.parent as? android.view.ViewGroup)?.removeView(renderer)
                    val row = index / columns
                    val column = index % columns
                    grid.addView(renderer, GridLayout.LayoutParams(
                        GridLayout.spec(row, 1, 1f),
                        GridLayout.spec(column, 1, 1f),
                    ).apply {
                        width = 0
                        height = 0
                    })
                }
                videoBox.addView(grid, FrameLayout.LayoutParams(-1, -1))
            }
            localRenderer?.let { local ->
                videoBox.addView(local, FrameLayout.LayoutParams(dp(112), dp(152), Gravity.END or Gravity.TOP).apply {
                    topMargin = dp(12)
                    marginEnd = dp(12)
                })
            }
            renderedVideoMids = slotMids
        }
    }

    private fun rendererEvents() = object : RendererCommon.RendererEvents {
        override fun onFirstFrameRendered() = Unit
        override fun onFrameResolutionChanged(videoWidth: Int, videoHeight: Int, rotation: Int) = Unit
    }

    private fun showParticipantsDialog(snapshot: MaxCalls.Snapshot) {
        val context = parentActivity ?: return
        val rows = snapshot.participants.map { id ->
            val name = participantName(snapshot, id)
            if (snapshot.organizer) "$name · управление" else name
        }.toTypedArray()
        showDialog(org.telegram.ui.ActionBar.AlertDialog.Builder(context)
            .setTitle("Участники")
            .setItems(rows) { _, index ->
                if (snapshot.organizer) showParticipantActions(
                    snapshot.participants.getOrNull(index) ?: return@setItems,
                    participantName(snapshot, snapshot.participants[index]),
                )
            }
            .setNegativeButton("Закрыть", null)
            .create())
    }

    private fun participantName(snapshot: MaxCalls.Snapshot, participant: Long): String {
        val externalId = snapshot.participantExternalIds[participant]
        return externalId?.let { MaxContacts.get(it)?.name } ?: "Участник ${externalId ?: participant}"
    }

    private fun showParticipantActions(participant: Long, name: String) {
        val actions = if (current?.creator == true) {
            arrayOf("Закрепить", "Выключить микрофон", "Удалить участника", "Передать права администратора", "Отозвать права администратора")
        } else arrayOf("Закрепить", "Выключить микрофон", "Удалить участника")
        val context = parentActivity ?: return
        showDialog(org.telegram.ui.ActionBar.AlertDialog.Builder(context)
            .setTitle(name)
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> MaxCalls.participantCommand(callId, "pin-participant", participant)
                    1 -> MaxCalls.participantCommand(callId, "switch-micro", participant)
                    2 -> MaxCalls.participantCommand(callId, "remove-participant", participant)
                    3 -> MaxCalls.participantCommand(callId, "grant-admin", participant)
                    4 -> MaxCalls.participantCommand(callId, "revoke-admin", participant)
                }
            }.create())
    }

    private fun shareJoinLink(link: String) {
        val context = parentActivity ?: return
        val token = MaxCallApi.normalizeJoinToken(link)
        if (token == null) {
            android.widget.Toast.makeText(context, "Ссылка на конференцию недоступна", android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        val url = "https://max.ru/joincall/$token"
        AndroidUtilities.addToClipboard(url)
        val share = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, url)
        context.startActivity(Intent.createChooser(share, "Ссылка на конференцию MAX"))
    }

    private fun requestScreenCapture() {
        val context = parentActivity ?: return
        if (Build.VERSION.SDK_INT < 21) return
        val manager = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager ?: return
        startActivityForResult(manager.createScreenCaptureIntent(), REQUEST_SCREEN_CAPTURE)
    }

    override fun onActivityResultFragment(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResultFragment(requestCode, resultCode, data)
        if (requestCode != REQUEST_SCREEN_CAPTURE) return
        val context = parentActivity ?: return
        if (resultCode == android.app.Activity.RESULT_OK && data != null) {
            MaxCallForegroundService.enableScreenProjection(context, callId) {
                if (!destroyed && current?.id == callId) MaxCalls.setScreenSharing(callId, data)
            }
        }
    }

    override fun onBackPressed(invoked: Boolean): Boolean {
        if (current == null || current?.phase in listOf(MaxCalls.Phase.ENDED, MaxCalls.Phase.FAILED)) return true
        if (invoked) parentActivity?.let { context ->
            showDialog(org.telegram.ui.ActionBar.AlertDialog.Builder(context)
                .setTitle("Завершить звонок?")
                .setNegativeButton("Остаться", null)
                .setPositiveButton("Завершить") { _, _ -> MaxCalls.end(callId) }.create())
        }
        return false
    }

    override fun onRequestPermissionsResultFragment(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResultFragment(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_PERMISSION && permissions.firstOrNull() == Manifest.permission.RECORD_AUDIO &&
            grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED && current?.phase == MaxCalls.Phase.RINGING) {
            MaxCalls.accept(callId)
        } else if (requestCode == REQUEST_PERMISSION && permissions.firstOrNull() == Manifest.permission.CAMERA &&
            grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED && current?.phase == MaxCalls.Phase.ACTIVE) {
            MaxCalls.toggleCamera(callId)
        }
    }

    private fun releaseRenderers() {
        val media = renderersMedia
        remoteRenderers.toList().forEach { (mid, renderer) ->
            media?.detachRemoteRenderer(mid, renderer)
            renderer.release()
        }
        remoteRenderers.clear()
        localRenderer?.let { renderer ->
            media?.detachLocalRenderer(renderer)
            renderer.release()
        }
        localRenderer = null
        renderersMedia = null
        renderedVideoMids = null
        if (::videoBox.isInitialized) videoBox.removeAllViews()
    }

    private fun permissionGranted(permission: String): Boolean {
        val activity = parentActivity ?: return false
        return Build.VERSION.SDK_INT < 23 || activity.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    }

    private fun requestCallPermission(permission: String) {
        val activity = parentActivity ?: return
        if (Build.VERSION.SDK_INT >= 23) activity.requestPermissions(arrayOf(permission), REQUEST_PERMISSION)
    }

    private fun dp(value: Int) = AndroidUtilities.dp(value.toFloat())

    override fun onFragmentDestroy() {
        destroyed = true
        if (::incoming.isInitialized) incoming.stopAnimations()
        if (::timer.isInitialized) timer.stop()
        scope.cancel()
        releaseRenderers()
        super.onFragmentDestroy()
    }

    private companion object {
        const val REQUEST_PERMISSION = 8142
        const val REQUEST_SCREEN_CAPTURE = 8143
    }
}
