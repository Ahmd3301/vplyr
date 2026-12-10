package com.vplyr.history

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * One recorded playback. Everything needed to replay it: the URL, the request
 * headers it was opened with, the DRM material, and where the user stopped.
 */
data class HistoryEntry(
    val id: String,
    val title: String,
    val url: String,
    val referer: String = "",
    val userAgent: String = "",
    val origin: String = "",
    val extraHeaders: String = "",
    val drmKind: String = "none",
    val drmKey: String = "",
    val drmKid: String = "",
    val licenseUrl: String = "",
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val updatedAt: Long = 0L,
)

/**
 * Local playback history, persisted as JSON in the app's private files dir so it
 * survives restarts. Bounded to [MAX_ENTRIES]; newest first.
 */
class HistoryStore(context: Context) {
    private val file = File(context.filesDir, "history.json")
    private val lock = Any()

    private val _entries = MutableStateFlow<List<HistoryEntry>>(emptyList())
    val entries: StateFlow<List<HistoryEntry>> = _entries.asStateFlow()

    init {
        _entries.value = runCatching { readFile() }.getOrDefault(emptyList())
    }

    /** Insert or refresh an entry, keyed by URL. Returns the stored entry. */
    fun record(entry: HistoryEntry): HistoryEntry {
        val now = System.currentTimeMillis()
        val stamped = entry.copy(updatedAt = now)
        synchronized(lock) {
            val current = _entries.value
            val existing = current.firstOrNull { it.url == stamped.url }
            val merged = if (existing != null) {
                stamped.copy(
                    id = existing.id,
                    positionMs = if (stamped.positionMs > 0) stamped.positionMs else existing.positionMs,
                    durationMs = if (stamped.durationMs > 0) stamped.durationMs else existing.durationMs,
                )
            } else {
                stamped.copy(id = if (stamped.id.isNotBlank()) stamped.id else "h" + now)
            }
            val next = (listOf(merged) + current.filter { it.url != merged.url })
                .sortedByDescending { it.updatedAt }
                .take(MAX_ENTRIES)
            _entries.value = next
            writeFile(next)
            return merged
        }
    }

    /** Update the resume position of the entry for [url], if it exists. */
    fun updateProgress(url: String, positionMs: Long, durationMs: Long) {
        if (url.isBlank()) return
        synchronized(lock) {
            val current = _entries.value
            val idx = current.indexOfFirst { it.url == url }
            if (idx < 0) return
            val old = current[idx]
            if (old.positionMs == positionMs && old.durationMs == durationMs) return
            val updated = old.copy(
                positionMs = positionMs,
                durationMs = if (durationMs > 0) durationMs else old.durationMs,
                updatedAt = System.currentTimeMillis(),
            )
            val next = current.toMutableList().also { it[idx] = updated }
            _entries.value = next
            writeFile(next)
        }
    }

    fun remove(id: String) {
        synchronized(lock) {
            val next = _entries.value.filterNot { it.id == id }
            _entries.value = next
            writeFile(next)
        }
    }

    fun clear() {
        synchronized(lock) {
            _entries.value = emptyList()
            writeFile(emptyList())
        }
    }

    fun find(url: String): HistoryEntry? = _entries.value.firstOrNull { it.url == url }

    private fun readFile(): List<HistoryEntry> {
        if (!file.exists()) return emptyList()
        val text = file.readText()
        if (text.isBlank()) return emptyList()
        val arr = JSONArray(text)
        val out = ArrayList<HistoryEntry>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out.add(
                HistoryEntry(
                    id = o.optString("id"),
                    title = o.optString("title"),
                    url = o.optString("url"),
                    referer = o.optString("referer"),
                    userAgent = o.optString("userAgent"),
                    origin = o.optString("origin"),
                    extraHeaders = o.optString("extraHeaders"),
                    drmKind = o.optString("drmKind", "none"),
                    drmKey = o.optString("drmKey"),
                    drmKid = o.optString("drmKid"),
                    licenseUrl = o.optString("licenseUrl"),
                    positionMs = o.optLong("positionMs"),
                    durationMs = o.optLong("durationMs"),
                    updatedAt = o.optLong("updatedAt"),
                ),
            )
        }
        return out.sortedByDescending { it.updatedAt }
    }

    private fun writeFile(list: List<HistoryEntry>) {
        runCatching {
            val arr = JSONArray()
            list.forEach { e ->
                arr.put(
                    JSONObject()
                        .put("id", e.id)
                        .put("title", e.title)
                        .put("url", e.url)
                        .put("referer", e.referer)
                        .put("userAgent", e.userAgent)
                        .put("origin", e.origin)
                        .put("extraHeaders", e.extraHeaders)
                        .put("drmKind", e.drmKind)
                        .put("drmKey", e.drmKey)
                        .put("drmKid", e.drmKid)
                        .put("licenseUrl", e.licenseUrl)
                        .put("positionMs", e.positionMs)
                        .put("durationMs", e.durationMs)
                        .put("updatedAt", e.updatedAt),
                )
            }
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(arr.toString())
            if (!tmp.renameTo(file)) {
                file.writeText(arr.toString())
                tmp.delete()
            }
        }
    }

    companion object {
        const val MAX_ENTRIES = 200
    }
}
