package com.anotherzone.azcinema

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.util.Log
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

class RemoteCompanionService : Service() {
    private lateinit var engine: TransferServer
    private lateinit var telegram: TelegramManager
    private val running = AtomicBoolean(false)
    @Volatile private var worker: Thread? = null
    private val prefs by lazy { getSharedPreferences("az_remote_relay", MODE_PRIVATE) }

    override fun onCreate() {
        super.onCreate()
        engine = TransferServer(applicationContext)
        telegram = TelegramManager.get(applicationContext)
        createChannel()
        startForeground(NOTIFICATION_ID, notification("Remote control is ready"))
        Thread({ try { telegram.start() } catch (t: Throwable) { Log.e(TAG, "Telegram startup failed", t) } }, "AZ-Remote-Telegram").start()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (running.compareAndSet(false, true)) worker = Thread({ pollLoop() }, "AZ-Remote-Relay").apply { isDaemon = false; start() }
        return START_STICKY
    }

    private fun pollLoop() {
        while (running.get()) {
            try {
                retryPendingReply()
                executePendingCommand()
                val response = apiCall("GET", "/api/poll", null)
                if (!response.optBoolean("empty")) {
                    val message = response.optJSONObject("message") ?: response
                    if (message.optString("requestId").isNotBlank()) {
                        prefs.edit().putString("pending_command", message.toString()).commit()
                        executePendingCommand()
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Remote relay check failed: ${t.message ?: t.javaClass.simpleName}")
            }
            try { Thread.sleep(POLL_INTERVAL_MS) } catch (_: InterruptedException) { if (!running.get()) break }
        }
    }

    private fun executePendingCommand() {
        val raw = prefs.getString("pending_command", null) ?: return
        try {
            val command = JSONObject(raw)
            val requestId = command.optString("requestId")
            val action = command.optString("action")
            if (requestId.isBlank() || action.isBlank()) {
                prefs.edit().remove("pending_command").commit()
                return
            }
            val args = command.optJSONObject("args") ?: JSONObject()
            val result = engine.remoteRpc(action, args)
            val reply = JSONObject().put("requestId", requestId).put("result", result)
            prefs.edit().putString("pending_reply", reply.toString()).remove("pending_command").commit()
        } catch (t: Throwable) {
            val command = runCatching { JSONObject(raw) }.getOrDefault(JSONObject())
            val requestId = command.optString("requestId")
            if (requestId.isNotBlank()) {
                val reply = JSONObject().put("requestId", requestId).put("error", t.message ?: "TV command failed")
                prefs.edit().putString("pending_reply", reply.toString()).remove("pending_command").commit()
            } else prefs.edit().remove("pending_command").commit()
        }
        retryPendingReply()
    }

    private fun retryPendingReply() {
        val raw = prefs.getString("pending_reply", null) ?: return
        try {
            val response = apiCall("POST", "/api/reply", JSONObject(raw))
            if (response.optBoolean("ok")) prefs.edit().remove("pending_reply").commit()
        } catch (t: Throwable) {
            Log.w(TAG, "Remote reply will be retried: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    private fun apiCall(method: String, path: String, body: JSONObject?): JSONObject {
        val connection = (URL(BASE_URL + path).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 6000
            readTimeout = 15000
            setRequestProperty("Authorization", "Bearer " + engine.remoteToken())
            setRequestProperty("Accept", "application/json")
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
        }
        try {
            if (body != null) connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) throw IOException("Relay HTTP $code: ${text.take(180)}")
            return if (text.isBlank()) JSONObject() else JSONObject(text)
        } finally { connection.disconnect() }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        running.set(false)
        worker?.interrupt()
        stopForeground(true)
        super.onDestroy()
    }

    private fun notification(message: String): Notification {
        val open = PendingIntent.getActivity(this, 707, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0))
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL_ID) else Notification.Builder(this)
        return builder.setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("AZ CINEMA · Remote control").setContentText(message)
            .setContentIntent(open).setOngoing(true).build()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(NotificationChannel(CHANNEL_ID, "AZ CINEMA remote control", NotificationManager.IMPORTANCE_LOW))
        }
    }

    companion object {
        private const val TAG = "AZCINEMA_REMOTE"
        private const val BASE_URL = "https://az-cinema-remote.vercel.app"
        private const val POLL_INTERVAL_MS = 8000L
        private const val CHANNEL_ID = "az_cinema_remote"
        private const val NOTIFICATION_ID = 708
    }
}
