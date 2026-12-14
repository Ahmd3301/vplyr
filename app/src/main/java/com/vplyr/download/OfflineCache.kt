package com.vplyr.download

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.cache.Cache
import com.vplyr.player.UrlShape
import java.util.concurrent.ConcurrentHashMap

/**
 * Hands the player the cache that Media3's DownloadManager filled, so a
 * finished HLS/DASH download plays from the device with no network at all.
 *
 * Offline reading is scoped to the directories of the offline items in the
 * current playlist ([registerOfflineUris]): a mixed playlist must not force
 * its online items cache-only. [active] remains as the legacy global switch
 * for callers that do not register URIs.
 */
@OptIn(UnstableApi::class)
object OfflineCache {
    @Volatile var cache: Cache? = null
    @Volatile var active: Boolean = false

    private val offlinePrefixes = ConcurrentHashMap.newKeySet<String>()
    private val offlineUris = ConcurrentHashMap.newKeySet<String>()

    /** Replaces the offline scope with [uris] (the offline items' sources). */
    fun registerOfflineUris(uris: List<String>) {
        offlinePrefixes.clear()
        offlineUris.clear()
        uris.forEach { uri ->
            if (uri.isBlank()) return@forEach
            offlineUris += uri.substringBefore("###")
            offlineUris += uri.substringBefore('?')
            UrlShape.directoryPrefix(uri)?.let { offlinePrefixes += it }
        }
        active = offlineUris.isNotEmpty()
    }

    fun clearOfflineScope() {
        offlinePrefixes.clear()
        offlineUris.clear()
        active = false
    }

    fun isOfflineUri(url: String): Boolean {
        if (offlineUris.isEmpty() && offlinePrefixes.isEmpty()) return active
        val clean = url.substringBefore("###")
        if (clean in offlineUris || clean.substringBefore('?') in offlineUris) return true
        return offlinePrefixes.any { UrlShape.isUnderDirectory(clean, it) }
    }
}
