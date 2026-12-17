package com.vplyr.download.dash

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** Foreground service keeping the process alive + showing progress. */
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

@Composable
fun DashDownloadCard() {
    var open by remember { mutableStateOf(false) }
    val state by DashDownloadState.state.collectAsState()
    Column(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 6.dp)) {
        Button(onClick = { open = true }, modifier = Modifier.fillMaxWidth()) {
            Text("تنزيل ClearKey DASH كملف MP4")
        }
        if (state.running || state.finishedPath != null || state.error != null) {
            Spacer(Modifier.height(6.dp))
            if (state.running) LinearProgressIndicator(
                progress = { state.progress }, modifier = Modifier.fillMaxWidth())
            Text(
                state.error ?: state.message.ifBlank { "${state.phase} ${state.done}/${state.total}" },
                modifier = Modifier.padding(top = 4.dp),
            )
        }
    }
    if (open) DashDownloadDialog(onDismiss = { open = false })
}

@Composable
private fun DashDownloadDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var url by remember { mutableStateOf("") }
    var kidKey by remember { mutableStateOf("") }
    var fileName by remember { mutableStateOf("vplyr-download") }
    var manifest by remember { mutableStateOf<DashManifest?>(null) }
    var status by remember { mutableStateOf("") }
    var videoId by remember { mutableStateOf<String?>(null) }
    var audioIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var subIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var threads by remember { mutableStateOf(8) }
    val state by DashDownloadState.state.collectAsState()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("تنزيل ClearKey DASH") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()).heightIn(max = 560.dp)) {
                OutlinedTextField(url, { url = it }, label = { Text("رابط MPD") },
                    modifier = Modifier.fillMaxWidth(), singleLine = false)
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(kidKey, { kidKey = it }, label = { Text("kid:key (اختياري مع Laurl)") },
                    modifier = Modifier.fillMaxWidth(), singleLine = false)
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(fileName, { fileName = it }, label = { Text("اسم الملف") },
                    modifier = Modifier.fillMaxWidth(), singleLine = true)
                if (status.isNotBlank()) Text(status, Modifier.padding(top = 8.dp))
                manifest?.let { m ->
                    if (m.isLive) Text("بث مباشر: سيتم تنزيل المقاطع المتاحة في النافذة الحالية")
                    Text("الجودة", Modifier.padding(top = 12.dp))
                    m.video.forEach { track ->
                        Row(Modifier.fillMaxWidth().clickable { videoId = track.id },
                            verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(videoId == track.id, { videoId = track.id })
                            Text("${track.label} · ${track.segmentUrls.size} مقطع")
                        }
                    }
                    if (m.audio.isNotEmpty()) Text("الصوت", Modifier.padding(top = 12.dp))
                    m.audio.forEach { track ->
                        Row(Modifier.fillMaxWidth().clickable {
                            audioIds = if (track.id in audioIds) audioIds - track.id else audioIds + track.id
                        }, verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(track.id in audioIds, {
                                audioIds = if (it) audioIds + track.id else audioIds - track.id
                            })
                            Text(track.label)
                        }
                    }
                    if (m.subtitles.isNotEmpty()) Text("الترجمة (SRT منفصل)", Modifier.padding(top = 12.dp))
                    m.subtitles.forEach { track ->
                        Row(Modifier.fillMaxWidth().clickable {
                            subIds = if (track.id in subIds) subIds - track.id else subIds + track.id
                        }, verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(track.id in subIds, {
                                subIds = if (it) subIds + track.id else subIds - track.id
                            })
                            Text(track.label)
                        }
                    }
                    Text("الاتصالات المتوازية", Modifier.padding(top = 12.dp))
                    Row {
                        listOf(8, 16).forEach { n ->
                            Row(Modifier.clickable { threads = n },
                                verticalAlignment = Alignment.CenterVertically) {
                                RadioButton(threads == n, { threads = n }); Text("$n")
                            }
                        }
                    }
                }
                if (state.running) {
                    Spacer(Modifier.height(10.dp))
                    LinearProgressIndicator(progress = { state.progress },
                        modifier = Modifier.fillMaxWidth())
                    Text("${state.phase} ${state.done}/${state.total}" +
                        if (state.swappedKeys) " · تم تبديل المفاتيح تلقائيًا" else "")
                }
                state.error?.let { Text(it, Modifier.padding(top = 8.dp)) }
                if (state.finishedPath != null) Text("اكتمل: ${state.message}",
                    Modifier.padding(top = 8.dp))
            }
        },
        confirmButton = {
            if (manifest == null) {
                Button(onClick = {
                    status = "جارٍ فحص المانيفست…"
                    scope.launch {
                        runCatching { DashDownloader(context).fetchManifest(url.trim()) }
                            .onSuccess { m ->
                                manifest = m
                                videoId = m.video.firstOrNull()?.id
                                audioIds = m.audio.map { it.id }.toSet()
                                subIds = m.subtitles.map { it.id }.toSet()
                                status = "وجدنا ${m.video.size} جودة، ${m.audio.size} صوت، ${m.subtitles.size} ترجمة"
                            }
                            .onFailure { status = "فشل الفحص: ${it.message}" }
                    }
                }) { Text("فحص") }
            } else {
                Button(enabled = !state.running, onClick = {
                    val m = manifest!!
                    DashDownloadService.start(context)
                    CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                        runCatching {
                            DashDownloader(context).download(
                                manifestUrl = url.trim(), manifest = m,
                                video = m.video.firstOrNull { it.id == videoId },
                                audios = m.audio.filter { it.id in audioIds },
                                subtitles = m.subtitles.filter { it.id in subIds },
                                kidKey = kidKey.trim(), fileName = fileName.trim(),
                                threads = threads,
                            )
                        }
                    }
                }) { Text("بدء التنزيل") }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("إغلاق") } },
    )
}
