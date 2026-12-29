package com.walkietalkie.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder

/**
 * Owns the active LAN voice node while the UI is backgrounded.
 * Started only from a visible Activity after microphone permission is granted.
 */
class WalkieTalkieService : Service() {
    companion object {
        private const val CHANNEL_ID = "walkie_active_channel"
        private const val NOTIFICATION_ID = 47890
        @Volatile private var pendingNode: LocalVoiceNode? = null
        @Volatile private var serviceNode: LocalVoiceNode? = null
        fun currentNode(): LocalVoiceNode? = serviceNode ?: pendingNode
        @Volatile var active: Boolean = false
            private set

        fun start(context: Context, node: LocalVoiceNode) {
            pendingNode = node
            val intent = Intent(context, WalkieTalkieService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent)
            else context.startService(intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, WalkieTalkieService::class.java))
        }
    }

    private var node: LocalVoiceNode? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        pendingNode?.let {
            node = it
            serviceNode = it
            pendingNode = null
            active = true
        }
        if (node == null) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        return START_NOT_STICKY
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Walkie-talkie connection",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Shown while your walkie-talkie channel or private call is active."
                setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val openApp = PendingIntent.getActivity(
            this,
            1,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setSmallIcon(R.drawable.ic_stat_walkie)
            .setContentTitle("Walkie-talkie is active")
            .setContentText("Your local channel is running. Tap to return.")
            .setCategory(Notification.CATEGORY_SERVICE)
            .setContentIntent(openApp)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        active = false
        pendingNode = null
        serviceNode = null
        node?.stop()
        node = null
        super.onDestroy()
    }
}
