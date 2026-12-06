package org.telegram.max

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.MaxSection

/** Call notifications kept separate from message alerts. */
internal object MaxCallNotifications {
    private const val CHANNEL_INCOMING = "max_calls_incoming"
    private const val CHANNEL_ACTIVE = "max_calls_active"
    const val ACTION_ACCEPT = "org.telegram.max.CALL_ACCEPT"
    const val ACTION_DECLINE = "org.telegram.max.CALL_DECLINE"
    private const val ACTION_OPEN = "org.telegram.max.CALL_OPEN"

    fun start(snapshot: MaxCalls.Snapshot) {
        runCatching {
            val context = ApplicationLoader.applicationContext ?: return
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            ensureChannels(manager)
            val incoming = snapshot.phase == MaxCalls.Phase.RINGING
            val launch = Intent(context, org.telegram.ui.LaunchActivity::class.java)
                .setAction(ACTION_OPEN)
                .putExtra(MaxSection.EXTRA_CALL_ID, snapshot.id)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            val content = PendingIntent.getActivity(context, requestCode(snapshot.id, 0), launch, pendingFlags())
            val builder = if (Build.VERSION.SDK_INT >= 26) {
                android.app.Notification.Builder(context, if (incoming) CHANNEL_INCOMING else CHANNEL_ACTIVE)
            } else {
                @Suppress("DEPRECATION")
                android.app.Notification.Builder(context)
            }
            builder.setSmallIcon(org.telegram.messenger.R.drawable.notification)
                .setContentTitle(if (incoming) "Входящий звонок MAX" else "Звонок MAX")
                .setContentText(snapshot.title.ifBlank { snapshot.peerId.toString() })
                .setContentIntent(content)
                .setCategory(android.app.Notification.CATEGORY_CALL)
                .setOngoing(!incoming)
                .setAutoCancel(incoming)
            if (incoming) {
                val accept = Intent(context, org.telegram.ui.LaunchActivity::class.java)
                    .setAction(ACTION_ACCEPT)
                    .putExtra(MaxSection.EXTRA_CALL_ID, snapshot.id)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                val decline = Intent(context, DeclineReceiver::class.java)
                    .setAction(ACTION_DECLINE)
                    .putExtra(MaxSection.EXTRA_CALL_ID, snapshot.id)
                builder.addAction(0, "Ответить", PendingIntent.getActivity(
                    context, requestCode(snapshot.id, 1), accept, pendingFlags()
                ))
                builder.addAction(0, "Отклонить", PendingIntent.getBroadcast(
                    context, requestCode(snapshot.id, 2), decline, pendingFlags()
                ))
            }
            manager.notify(notificationTag(snapshot.id), 0, builder.build())
        }.onFailure { MaxLog.e("не удалось показать уведомление звонка MAX", it) }
    }

    fun stop(callId: String) {
        runCatching {
            val context = ApplicationLoader.applicationContext ?: return
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.cancel(notificationTag(callId), 0)
        }
    }

    /** Handles notification launch actions after LaunchActivity has restored MAX. */
    fun handleIntent(intent: Intent?): Boolean {
        if (intent?.action != ACTION_ACCEPT && intent?.action != ACTION_OPEN) return false
        val id = intent.getStringExtra(MaxSection.EXTRA_CALL_ID) ?: return false
        if (intent.action == ACTION_ACCEPT) MaxCalls.accept(id)
        return true
    }

    class DeclineReceiver : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != ACTION_DECLINE) return
            intent.getStringExtra(MaxSection.EXTRA_CALL_ID)?.let(MaxCalls::end)
        }
    }

    private fun ensureChannels(manager: NotificationManager) {
        if (Build.VERSION.SDK_INT < 26) return
        manager.createNotificationChannel(NotificationChannel(
            CHANNEL_INCOMING, "Входящие звонки MAX", NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Уведомления о входящих звонках MAX"
            lockscreenVisibility = android.app.Notification.VISIBILITY_PRIVATE
        })
        manager.createNotificationChannel(NotificationChannel(
            CHANNEL_ACTIVE, "Активные звонки MAX", NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Состояние активного звонка MAX"
            lockscreenVisibility = android.app.Notification.VISIBILITY_PRIVATE
        })
    }

    private fun pendingFlags() = PendingIntent.FLAG_UPDATE_CURRENT or
        (if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0)

    private fun notificationTag(id: String) = "max_call_$id"
    private fun requestCode(id: String, action: Int) = 31 * id.hashCode() + action
}
