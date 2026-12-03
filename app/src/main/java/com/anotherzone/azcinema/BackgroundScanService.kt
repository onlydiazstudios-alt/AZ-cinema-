package com.anotherzone.azcinema

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder
import org.json.JSONObject

class BackgroundScanService : Service() {
    private var scanner: TransferServer? = null
    @Volatile private var monitorThread: Thread? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action != ACTION_START_SCAN) return START_NOT_STICKY
        val existing = scanner
        if (existing != null && JSONObject(existing.movieScanStatus()).optBoolean("running")) return START_NOT_STICKY

        startForeground(NOTIFICATION_ID, notification("Preparing your Telegram sources…", true))
        val engine = TransferServer(applicationContext)
        scanner = engine
        activeScanner = engine
        engine.startMovieScan()

        monitorThread = Thread({
            var lastMessage = ""
            while (true) {
                val status = try { JSONObject(engine.movieScanStatus()) } catch (_: Exception) { JSONObject() }
                val running = status.optBoolean("running")
                val message = status.optString("message", "Checking Telegram sources…")
                if (message != lastMessage) {
                    lastMessage = message
                    val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
                    manager.notify(NOTIFICATION_ID, notification(message, running))
                }
                if (!running) {
                    val found = status.optInt("found")
                    val failed = status.has("error")
                    val finished = if (failed) "Movie scan failed: " + status.optString("error")
                        else "Movie scan complete · $found new video(s) found"
                    val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
                    manager.notify(NOTIFICATION_ID, notification(finished, false, true))
                    stopForeground(false)
                    stopSelf(startId)
                    return@Thread
                }
                try { Thread.sleep(1000) } catch (_: InterruptedException) { return@Thread }
            }
        }, "AZ-Cinema-Scan-Notification").apply { isDaemon = false; start() }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun notification(message: String, ongoing: Boolean, completed: Boolean = false): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0)
        )
        val title = if (completed) "AZ CINEMA · Scan finished" else "AZ CINEMA · Background scan"
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL_ID) else Notification.Builder(this)
        return builder
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle(title)
            .setContentText(message)
            .setStyle(Notification.BigTextStyle().bigText(message))
            .setContentIntent(open)
            .setOngoing(ongoing)
            .setAutoCancel(!ongoing)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(CHANNEL_ID, "AZ CINEMA background tasks", NotificationManager.IMPORTANCE_LOW)
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(channel)
        }
    }

    companion object {
        const val ACTION_START_SCAN = "com.anotherzone.azcinema.START_BACKGROUND_SCAN"
        private const val CHANNEL_ID = "az_cinema_background"
        private const val NOTIFICATION_ID = 707
        @Volatile private var activeScanner: TransferServer? = null

        fun statusJson(): String = activeScanner?.movieScanStatus()
            ?: JSONObject().put("running", false).put("message", "No background scan has run yet").put("checked", 0).put("total", 0).put("found", 0).toString()
        fun resultsJson(): String = activeScanner?.movieScanResults() ?: "[]"
    }
}