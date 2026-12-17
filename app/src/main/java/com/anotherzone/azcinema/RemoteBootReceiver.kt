package com.anotherzone.azcinema

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log

class RemoteBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        try {
            val service = Intent(context, RemoteCompanionService::class.java)
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(service) else context.startService(service)
        } catch (t: Throwable) {
            Log.e("AZCINEMA_REMOTE", "Could not restart remote companion after boot", t)
        }
    }
}
