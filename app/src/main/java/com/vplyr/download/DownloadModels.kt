package com.vplyr.download

/** What kind of source a download task pulls. */
enum class DownloadKind { PROGRESSIVE, HLS, DASH }

/** Lifecycle of a single download. */
enum class DownloadStatus { QUEUED, RUNNING, PAUSED, COMPLETED, FAILED, CANCELED }

/**
 * One queued/running/finished download. This is the only type the UI needs;
 * the transfer details live behind the engine.
 */
data class DownloadTask(
    val id: String,
    val title: String,
    val url: String,
    val kind: DownloadKind,
    val referer: String = "",
    val userAgent: String = "",
    val origin: String = "",
    val extraHeaders: String = "",
    val drmKey: String = "",
    val drmKid: String = "",
    /** True when the stream needs a DRM key; the key itself is never persisted. */
    val hasDrmKey: Boolean = false,
    val status: DownloadStatus = DownloadStatus.QUEUED,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = -1L,
    val speedBps: Long = 0L,
    val error: String? = null,
    val createdAt: Long = 0L,
    val startedAt: Long = 0L,
    val completedAt: Long = 0L,
    val filePath: String? = null,
    val segmentsDone: Int = 0,
    val segmentsTotal: Int = 0,
    /** Media3's own state, verbatim, for debugging on the row. */
    val media3State: String = "",
) {
    val progress: Float
        get() = if (totalBytes > 0) {
            (downloadedBytes.toDouble() / totalBytes.toDouble()).toFloat().coerceIn(0f, 1f)
        } else {
            0f
        }

    val isActive: Boolean
        get() = status == DownloadStatus.QUEUED || status == DownloadStatus.RUNNING

    val isFinished: Boolean
        get() = status == DownloadStatus.COMPLETED

    /** The URI the player should open to watch this item. */
    val playbackUri: String
        get() = filePath ?: url
}
