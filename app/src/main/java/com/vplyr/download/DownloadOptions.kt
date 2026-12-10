package com.vplyr.download

/**
 * One selectable track in the download options sheet.
 *
 * [groupIndex] is the position of the track group inside the Tracks Media3
 * reported for this stream, and [trackIndex] is the track inside that group, so
 * the choice maps back onto the exact same prepared data - nothing is parsed
 * again between the sheet and the queue.
 */
data class TrackChoice(
    val groupIndex: Int,
    val trackIndex: Int,
    val label: String,
    val detail: String = "",
)

/** Everything the sheet can offer for one stream. */
data class DownloadOptions(
    val video: List<TrackChoice> = emptyList(),
    val audio: List<TrackChoice> = emptyList(),
    val text: List<TrackChoice> = emptyList(),
) {
    /** A direct file has nothing to choose. */
    val isTrivial: Boolean
        get() = video.size <= 1 && audio.size <= 1 && text.isEmpty()
}

/**
 * The user's pick, as positions in [DownloadOptions] lists. -1 means off, which
 * is only meaningful for subtitles.
 */
data class DownloadSelection(
    val video: Int = 0,
    val audio: Int = 0,
    val text: Int = -1,
)
