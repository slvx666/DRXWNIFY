package com.metrolist.music.playback

import com.metrolist.music.models.MediaMetadata
import com.metrolist.music.playback.queues.Queue

internal class ManualQueueEntry(val metadata: MediaMetadata?, var continuation: Queue?)

internal data class ManualQueuePlacement<T>(val manualCount: Int, val lastManual: T)

internal fun <T : Any> manualQueuePlacement(
    upcoming: List<T?>,
    added: List<T>,
    first: Boolean,
): ManualQueuePlacement<T> {
    val manual = upcoming.takeWhile { it != null }.filterNotNull()
    val lastManual = if (first) manual.lastOrNull() ?: added.last() else added.last()
    return ManualQueuePlacement(manual.size, lastManual)
}
