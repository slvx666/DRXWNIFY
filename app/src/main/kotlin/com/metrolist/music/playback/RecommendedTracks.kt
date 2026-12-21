/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.playback

import androidx.media3.common.MediaItem

/**
 * Queue items the app picked by itself (radio after an album, "For you", similar artists) rather
 * than the user. Kept separately so queue and listening history can treat recommendations as such.
 */
object RecommendedTracks {
    /** Bitrate threshold used by the quality badge, not a condition for playback. */
    const val MIN_KBPS = 120

    private const val MAX_REMEMBERED = 4_000

    private val ids: MutableSet<String> = java.util.Collections.newSetFromMap(
        object : java.util.LinkedHashMap<String, Boolean>(256, 0.75f, false) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?) = size > MAX_REMEMBERED
        },
    )

    fun mark(item: MediaItem) = synchronized(ids) { ids.add(item.mediaId) }

    fun mark(items: List<MediaItem>) = synchronized(ids) { items.forEach { ids.add(it.mediaId) } }

    /** A new queue chosen by the user: what the old radio recommended is the user's choice now. */
    fun clear() = synchronized(ids) { ids.clear() }

    /** The user picked these by hand (queued them): no longer the app's picks. */
    fun unmark(items: List<MediaItem>) = synchronized(ids) { items.forEach { ids.remove(it.mediaId) } }

    fun isRecommended(mediaId: String): Boolean = synchronized(ids) { mediaId in ids }

}
