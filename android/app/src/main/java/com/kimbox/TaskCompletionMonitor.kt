package com.kimbox

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.net.Uri

/** A service-owned connection survives putting the WebView in the background. */
class TaskCompletionMonitor(
    private val context: Context,
    private val port: Int,
    private val shouldNotify: (sessionId: String) -> Boolean = { true },
    private val onActiveMainTurnsChanged: (activeIds: Set<String>) -> Unit = {},
    private val onWsConnectionChanged: (connected: Boolean) -> Unit = {},
    private val onRestSnapshotApplied: (itemCount: Int, totalCount: Int) -> Unit = { _, _ -> },
) {
    private val client = TaskNotificationClient(
        wsUrl = "ws://127.0.0.1:$port/api/v1/ws",
        sessionsUrl = "http://127.0.0.1:$port/api/v1/sessions?page_size=100",
        tokenProvider = { EngineApi(context, port).token() },
        isEngineAlive = { KimiState.running && KimiState.port == port },
        isAppVisible = { AppVisibility.isVisible(context) },
        onFinished = { id, reason -> notifyFinished(id, reason) },
        onDiagnostic = { msg -> android.util.Log.i("kimbox", "notify-monitor $msg") },
        onActiveMainTurnsChanged = onActiveMainTurnsChanged,
        onWsConnectionChanged = onWsConnectionChanged,
        onRestSnapshotApplied = onRestSnapshotApplied,
    )

    fun start() {
        ensureChannel(context)
        client.start()
    }

    private fun notifyFinished(id: String, reason: String) {
        if (!shouldNotify(id)) return
        if (AppVisibility.isVisible(context)) return
        val nm = context.getSystemService(NotificationManager::class.java)
        ensureChannel(context)
        val intent = Intent(context, MainActivity::class.java)
            .setAction(ACTION_OPEN_SESSION)
            .setData(Uri.parse("kimbox://session/$id"))
            .putExtra(EXTRA_SESSION, id)
        val pending = PendingIntent.getActivity(context, 0, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notification = Notification.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_dialog_email)
            .setContentTitle(if (reason == "completed") "Kimi 任务已完成" else "Kimi 任务未能完成")
            .setContentText("点此返回对应会话查看结果")
            .setContentIntent(pending).setAutoCancel(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE).setCategory(Notification.CATEGORY_MESSAGE).build()
        // Stable tag prevents hash collisions between sessions and keeps one result per conversation.
        nm.notify(id, 2, notification)
    }

    fun close() = client.close()

    companion object {
        // Android cannot raise an existing channel's importance. Migrate the old DEFAULT
        // task-results channel once; later user changes to this new channel remain respected.
        const val CHANNEL = "kimi_task_messages"
        const val ACTION_OPEN_SESSION = "com.kimbox.action.OPEN_SESSION"
        const val EXTRA_SESSION = "session_id"

        fun ensureChannel(context: Context) {
            val channel = NotificationChannel(CHANNEL, "任务消息", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "任务完成或失败时提醒；声音、振动和悬浮通知可在此单独设置"
                enableVibration(true)
                setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION),
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_NOTIFICATION_COMMUNICATION_INSTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            }
            context.getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }
}
