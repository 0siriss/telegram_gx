package org.telegram.max

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.HorizontalScrollView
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
import org.telegram.ui.ActionBar.Theme
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer

/** MAX-only call screen. */
class MaxCallFragment(private val callId: String, private val autoAccept: Boolean = false) : BaseFragment() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var destroyed = false
    private var current: MaxCalls.Snapshot? = null
    private lateinit var root: LinearLayout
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
        root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(28), dp(24), dp(24))
            setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite))
        }
        title = TextView(context).apply {
            gravity = Gravity.CENTER
            setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText))
            textSize = 25f
            maxLines = 2
        }
        status = TextView(context).apply {
            gravity = Gravity.CENTER
            setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText))
            textSize = 16f
            setPadding(0, dp(12), 0, dp(4))
        }
        detail = TextView(context).apply {
            gravity = Gravity.CENTER
            setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText))
            textSize = 14f
            setPadding(0, dp(6), 0, dp(18))
        }
        root.addView(title, LinearLayout.LayoutParams(-1, -2))
        root.addView(status, LinearLayout.LayoutParams(-1, -2))
        root.addView(detail, LinearLayout.LayoutParams(-1, -2))
        videoBox = FrameLayout(context)
        root.addView(videoBox, LinearLayout.LayoutParams(-1, 0, 1f))
        controls = LinearLayout(context).apply {
            gravity = Gravity.CENTER
            orientation = LinearLayout.HORIZONTAL
        }
        val controlScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            clipToPadding = false
            addView(controls, android.view.ViewGroup.LayoutParams(-2, -2))
        }
        root.addView(controlScroll, LinearLayout.LayoutParams(-1, -2))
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
        current = snapshot
        title.text = snapshot.title.ifBlank { snapshot.peerId.toString() }
        status.text = when (snapshot.phase) {
            MaxCalls.Phase.RINGING -> "Входящий звонок"
            MaxCalls.Phase.DIALING -> "Вызов…"
            MaxCalls.Phase.CONNECTING -> "Соединение…"
            MaxCalls.Phase.ACTIVE -> "Звонок активен"
            MaxCalls.Phase.RECONNECTING -> "Восстанавливаем соединение…"
            MaxCalls.Phase.ENDED -> "Звонок завершён"
            MaxCalls.Phase.FAILED -> "Не удалось соединиться"
        }
        detail.text = if (snapshot.conference) "Участники: ${snapshot.participants.size}"
            else if (snapshot.video) "Видеозвонок" else "Аудиозвонок"
        showVideo(snapshot)
        controls.removeAllViews()
        if (snapshot.phase == MaxCalls.Phase.RINGING) {
            releaseRenderers()
            addControl("Отклонить", Color.rgb(205, 55, 55)) { MaxCalls.end(callId) }
            addControl("Ответить", Color.rgb(40, 160, 90), ::requestAccept)
            return
        }
        if (snapshot.phase == MaxCalls.Phase.ENDED || snapshot.phase == MaxCalls.Phase.FAILED) {
            if (snapshot.problem != null) status.text = snapshot.problem
            AndroidUtilities.runOnUIThread({ if (!destroyed) finishFragment() }, 1000)
            return
        }
        addControl(if (snapshot.microphone) "Микрофон" else "Без звука", null) {
            MaxCalls.toggleMic(callId)
        }
        addControl(if (snapshot.speaker) "Громкая связь" else "Динамик", null) {
            MaxCalls.toggleSpeaker(callId)
        }
        if (snapshot.phase == MaxCalls.Phase.ACTIVE) {
            addControl(if (snapshot.camera) "Выключить камеру" else "Включить камеру", null) {
                if (permissionGranted(Manifest.permission.CAMERA)) MaxCalls.toggleCamera(callId)
                else requestCallPermission(Manifest.permission.CAMERA)
            }
            if (snapshot.camera) addControl("Сменить камеру", null) { MaxCalls.switchCamera(callId) }
        }
        addControl("Завершить", Color.rgb(205, 55, 55)) { MaxCalls.end(callId) }
        if (snapshot.conference && snapshot.phase == MaxCalls.Phase.ACTIVE) {
            if (!snapshot.organizer) addControl("Поднять руку", null) {
                MaxCalls.participantCommand(callId, "raise-hand")
            }
            addControl(if (snapshot.screenSharing) "Остановить показ" else "Показать экран", null) {
                if (snapshot.screenSharing) MaxCalls.setScreenSharing(callId, null)
                else requestScreenCapture()
            }
            if (snapshot.organizer) {
                addControl("Включить зал ожидания", null) { MaxCalls.participantCommand(callId, "enable-waiting-hall") }
                addControl("Выключить зал ожидания", null) { MaxCalls.participantCommand(callId, "disable-waiting-hall") }
                snapshot.joinLink?.takeIf { it.isNotBlank() }?.let { link ->
                    addControl("Поделиться ссылкой", null) { shareJoinLink(link) }
                }
            }
            if (snapshot.video || snapshot.camera || snapshot.screenSharing || snapshot.videoSlots.isNotEmpty()) {
                if (snapshot.participants.isNotEmpty()) {
                    addControl("Участники · ${snapshot.participants.size}", null) {
                        showParticipantsDialog(snapshot)
                    }
                }
            } else showParticipants(snapshot)
        }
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
            }
            localRenderer = local
            renderersMedia = media
            renderedVideoMids = null
            media.attachLocalRenderer(local)
        }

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

    private fun showParticipants(snapshot: MaxCalls.Snapshot) {
        if (!::videoBox.isInitialized) return
        videoBox.removeAllViews()
        if (snapshot.participants.isEmpty()) return
        val context = parentActivity ?: return
        val panel = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        snapshot.participants.forEach { participant ->
            val name = participantName(snapshot, participant)
            panel.addView(TextView(context).apply {
                text = if (snapshot.organizer) "$name · нажмите для управления" else name
                textSize = 14f
                setPadding(dp(12), dp(10), dp(12), dp(10))
                setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText))
                if (snapshot.organizer) setOnClickListener { showParticipantActions(participant, name) }
            })
        }
        videoBox.addView(android.widget.ScrollView(context).apply { addView(panel) },
            FrameLayout.LayoutParams(-1, -1))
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
        if (invoked) MaxCalls.end(callId)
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

    private fun addControl(label: String, color: Int?, action: () -> Unit) {
        val context = parentActivity ?: return
        val button = TextView(context).apply {
            text = label
            gravity = Gravity.CENTER
            textSize = 14f
            setTextColor(Color.WHITE)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(28).toFloat()
                setColor(color ?: Color.rgb(85, 95, 110))
            }
            setOnClickListener { if (!destroyed) action() }
        }
        controls.addView(button, LinearLayout.LayoutParams(-2, dp(52)).apply {
            marginStart = dp(6)
            marginEnd = dp(6)
            topMargin = dp(4)
            bottomMargin = dp(4)
        })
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
        scope.cancel()
        releaseRenderers()
        super.onFragmentDestroy()
    }

    private companion object {
        const val REQUEST_PERMISSION = 8142
        const val REQUEST_SCREEN_CAPTURE = 8143
    }
}
