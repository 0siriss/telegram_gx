package org.telegram.max

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import org.telegram.messenger.MaxSection
import org.telegram.ui.LaunchActivity

/** Visible foreground owner while an accepted MAX call uses the microphone or screen. */
class MaxCallForegroundService : Service() {
    private var foregroundId: Int = 0
    private var notification: android.app.Notification? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val callId = intent?.getStringExtra(MaxSection.EXTRA_CALL_ID)
        if (intent?.action == ACTION_STOP || callId.isNullOrBlank()) {
            stopForeground(true)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        foregroundId = callId.hashCode()
        if (intent.action == ACTION_ENABLE_SCREEN) {
            val ready = screenReadyCallbacks.remove(callId)
            val promoted = runCatching {
                if (Build.VERSION.SDK_INT >= 29) {
                    startCallForeground(foregroundId, checkNotNull(notification), includeProjection = true)
                }
            }.isSuccess
            if (promoted) ready?.invoke()
            return START_NOT_STICKY
        }
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(NotificationChannel(
                CHANNEL, "Активный звонок MAX", NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Микрофон звонка MAX активен"
                setShowBadge(false)
                lockscreenVisibility = android.app.Notification.VISIBILITY_PRIVATE
            })
        }
        val launch = Intent(this, LaunchActivity::class.java)
            .setAction(ACTION_OPEN)
            .putExtra(MaxSection.EXTRA_CALL_ID, callId)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val pending = PendingIntent.getActivity(
            this,
            callId.hashCode(),
            launch,
            PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0,
        )
        notification = if (Build.VERSION.SDK_INT >= 26) {
            android.app.Notification.Builder(this, CHANNEL)
        } else {
            @Suppress("DEPRECATION")
            android.app.Notification.Builder(this)
        }.setSmallIcon(org.telegram.messenger.R.drawable.notification)
            .setContentTitle("Звонок MAX")
            .setContentText("Идёт разговор")
            .setCategory(android.app.Notification.CATEGORY_CALL)
            .setOngoing(true)
            .setContentIntent(pending)
            .build()
        startCallForeground(foregroundId, notification!!, includeProjection = false)
        return START_NOT_STICKY
    }

    private fun startCallForeground(id: Int, notification: android.app.Notification, includeProjection: Boolean) {
        if (Build.VERSION.SDK_INT >= 29) {
            val types = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
                if (includeProjection) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0
            startForeground(id, notification, types)
        } else startForeground(id, notification)
    }

    companion object {
        private const val CHANNEL = "max_call_foreground"
        private const val ACTION_START = "org.telegram.max.CALL_FOREGROUND_START"
        private const val ACTION_STOP = "org.telegram.max.CALL_FOREGROUND_STOP"
        private const val ACTION_ENABLE_SCREEN = "org.telegram.max.CALL_FOREGROUND_ENABLE_SCREEN"
        private const val ACTION_OPEN = "org.telegram.max.CALL_OPEN"
        private val screenReadyCallbacks = HashMap<String, () -> Unit>()

        fun start(context: Context, callId: String) {
            val intent = Intent(context, MaxCallForegroundService::class.java)
                .setAction(ACTION_START)
                .putExtra(MaxSection.EXTRA_CALL_ID, callId)
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent)
            else context.startService(intent)
        }

        fun stop(context: Context, callId: String) {
            screenReadyCallbacks.remove(callId)
            context.stopService(Intent(context, MaxCallForegroundService::class.java)
                .setAction(ACTION_STOP)
                .putExtra(MaxSection.EXTRA_CALL_ID, callId))
        }

        fun enableScreenProjection(context: Context, callId: String, onReady: () -> Unit) {
            screenReadyCallbacks[callId] = onReady
            val intent = Intent(context, MaxCallForegroundService::class.java)
                .setAction(ACTION_ENABLE_SCREEN)
                .putExtra(MaxSection.EXTRA_CALL_ID, callId)
            if (runCatching { context.startService(intent) }.isFailure) screenReadyCallbacks.remove(callId)
        }
    }
}
