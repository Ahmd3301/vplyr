package com.vplyr.download

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.cache.Cache

/**
 * Hands the player the cache that Media3's DownloadManager filled, so a
 * finished HLS/DASH download plays from the device with no network at all.
 * [active] is true only while the current playlist is a saved download.
 */
@OptIn(UnstableApi::class)
object OfflineCache {
    @Volatile var cache: Cache? = null
    @Volatile var active: Boolean = false
}
