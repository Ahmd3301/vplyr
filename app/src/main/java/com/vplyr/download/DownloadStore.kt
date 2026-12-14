package com.vplyr.download

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Persists the task list so the queue survives an app kill. */
internal class DownloadStore(context: Context) {
    private val root = File(context.filesDir, "downloads")
    private val file = File(root, "tasks.json")

    fun rootDir(): File = root
    fun taskDir(id: String): File = File(root, id).also { it.mkdirs() }

    fun load(): List<DownloadTask> {
        if (!file.exists()) return emptyList()
        val text = runCatching { file.readText() }.getOrNull().orEmpty()
        if (text.isBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(text)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                DownloadTask(
                    id = o.optString("id"),
                    title = o.optString("title"),
                    url = o.optString("url"),
                    kind = runCatching { DownloadKind.valueOf(o.optString("kind")) }
                        .getOrDefault(DownloadKind.PROGRESSIVE),
                    referer = o.optString("referer"),
                    userAgent = o.optString("userAgent"),
                    origin = o.optString("origin"),
                    extraHeaders = o.optString("extraHeaders"),
                    // Key material is not read back: legacy rows that stored
                    // it keep only the fact that the stream needs a key, so
                    // the DRM download refusal still applies after restore.
                    drmKey = "",
                    drmKid = "",
                    hasDrmKey = o.optBoolean("hasDrmKey") ||
                        o.optString("drmKey").isNotBlank() ||
                        o.optString("drmKid").isNotBlank(),
                    status = runCatching { DownloadStatus.valueOf(o.optString("status")) }
                        .getOrDefault(DownloadStatus.QUEUED),
                    downloadedBytes = o.optLong("downloadedBytes"),
                    totalBytes = o.optLong("totalBytes", -1L),
                    error = if (o.has("error")) o.optString("error") else null,
                    createdAt = o.optLong("createdAt"),
                    startedAt = o.optLong("startedAt"),
                    completedAt = o.optLong("completedAt"),
                    filePath = if (o.has("filePath")) o.optString("filePath") else null,
                )
            }
        }.getOrDefault(emptyList())
    }

    fun save(tasks: List<DownloadTask>) {
        runCatching {
            root.mkdirs()
            val arr = JSONArray()
            tasks.forEach { t ->
                arr.put(
                    JSONObject()
                        .put("id", t.id)
                        .put("title", t.title)
                        .put("url", t.url)
                        .put("kind", t.kind.name)
                        .put("referer", t.referer)
                        .put("userAgent", t.userAgent)
                        .put("origin", t.origin)
                        .put("extraHeaders", t.extraHeaders)
                        .put("hasDrmKey", t.hasDrmKey || t.drmKey.isNotBlank() || t.drmKid.isNotBlank())
                        .put("status", t.status.name)
                        .put("downloadedBytes", t.downloadedBytes)
                        .put("totalBytes", t.totalBytes)
                        .put("error", t.error ?: JSONObject.NULL)
                        .put("createdAt", t.createdAt)
                        .put("startedAt", t.startedAt)
                        .put("completedAt", t.completedAt)
                        .put("filePath", t.filePath ?: JSONObject.NULL),
                )
            }
            val tmp = File(root, "tasks.json.tmp")
            tmp.writeText(arr.toString())
            if (!tmp.renameTo(file)) {
                file.writeText(arr.toString())
                tmp.delete()
            }
        }
    }

    fun deleteTaskFiles(id: String) {
        runCatching { File(root, id).deleteRecursively() }
    }
}
