/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.playback.queues

import androidx.media3.common.MediaItem
import com.metrolist.music.extensions.metadata
import com.metrolist.music.models.MediaMetadata

interface Queue {
    val preloadItem: MediaMetadata?

    suspend fun getInitialStatus(): Status

    /**
     * Returns the full list of items for the whole source (e.g. entire playlist)
     * with [Status.mediaItemIndex] set to the desired start position.
     * Use this when shuffle is enabled so the player can shuffle all items, not just a window.
     * Default returns null (queue does not support full-list shuffle).
     */
    suspend fun getFullStatus(): Status? = null

    fun hasNextPage(): Boolean

    /**
     * More of the list itself (the album's or playlist's next pages), not counting the radio an
     * album goes on with. Shuffle plays the list alone, so it loads only this.
     */
    fun hasNextListPage(): Boolean = hasNextPage()

    /** The queue is recommendations (a radio, "For you"): shuffle mixes what is already queued. */
    val isRecommendations: Boolean get() = false

    /**
     * When the list is over (and repeat is off) the music goes on with recommendations from the
     * last track queued: radios, search results, what the user queued by hand.
     */
    val endsWithRadio: Boolean get() = isRecommendations

    suspend fun nextPage(): List<MediaItem>

    /**
     * Shuffle all tracks that haven't been resolved yet.
     * For queues backed by a paginated API, this fetches all remaining
     * pages first so the shuffle covers the entire source list.
     * Default no-op for queues that don't support source-level shuffle.
     */
    suspend fun shuffleRemainingTracks() {}

    data class Status(
        val title: String?,
        val items: List<MediaItem>,
        val mediaItemIndex: Int,
        val position: Long = 0L,
    ) {
        private fun filtered(keep: (MediaItem) -> Boolean): Status {
            val result = filterQueue(items, mediaItemIndex, keep)
            return copy(
                items = result.items,
                mediaItemIndex = result.selectedIndex,
                position = if (result.keptSelection) position else 0L,
            )
        }

        fun filterExplicit(enabled: Boolean = true) =
            if (enabled) {
                filtered { it.metadata?.explicit != true }
            } else {
                this
            }

        fun filterVideoSongs(disableVideos: Boolean = false) =
            if (disableVideos) {
                filtered { it.metadata?.isVideoSong != true }
            } else {
                this
            }
    }
}

fun List<MediaItem>.filterExplicit(enabled: Boolean = true) =
    if (enabled) {
        filterNot {
            it.metadata?.explicit == true
        }
    } else {
        this
    }

fun List<MediaItem>.filterVideoSongs(disableVideos: Boolean = false) =
    if (disableVideos) {
        filterNot { it.metadata?.isVideoSong == true }
    } else {
        this
    }
