package com.vplyr.download.dash

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Foreground service only. The ClearKey download itself is integrated into
 * the app's Download button and options sheet (quality, then audio, then
 * subtitles); there is no separate ClearKey button or dialog.
 *
 * Foreground service keeping the process alive + showing progress. */
class DashDownloadService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(NotificationChannel(
                CHANNEL, "تنزيل DASH", NotificationManager.IMPORTANCE_LOW))
        }
        fun notification(text: String, progress: Int) =
            NotificationCompat.Builder(this, CHANNEL)
                .setContentTitle("Vplyr — تنزيل ClearKey")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setProgress(100, progress, progress < 0)
                .setOngoing(true)
                .build()
        startForeground(4711, notification("جارٍ التنزيل…", -1))
        scope.launch {
            DashDownloadState.state.collect { s ->
                if (s.running) {
                    manager.notify(4711, notification(
                        "${s.phase} ${s.done}/${s.total}", (s.progress * 100).toInt()))
                } else if (s.finishedPath != null || s.error != null) {
                    manager.notify(4711, NotificationCompat.Builder(this@DashDownloadService, CHANNEL)
                        .setContentTitle("Vplyr — تنزيل ClearKey")
                        .setContentText(s.error ?: "اكتمل التنزيل")
                        .setSmallIcon(android.R.drawable.stat_sys_download_done)
                        .build())
                    stopSelf()
                }
            }
        }
        return START_NOT_STICKY
    }
    companion object {
        private const val CHANNEL = "dash_download"
        fun start(context: Context) {
            val intent = Intent(context, DashDownloadService::class.java)
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent)
            else context.startService(intent)
        }
    }
}

