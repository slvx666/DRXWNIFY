/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.catalog

/**
 * "The same song" across its versions: a single and the same track on its album, a remaster, a
 * re-release under a new id. Same title (notes like "feat." and "Remastered" left out), an artist in
 * common and a length within [LENGTH_SLACK_SEC]. A radio edit or a live take is another song: its
 * length or its title differs.
 */
object SongKey {
    const val LENGTH_SLACK_SEC = 2

    /** What a version is filed under: its folded title. Empty for a title that folds to nothing. */
    fun title(title: String): String = CrossCatalog.normalize(title)

    fun artists(artists: List<String>): Set<String> =
        artists.mapNotNullTo(HashSet()) { CrossCatalog.normalize(it).ifEmpty { null } }

    /** A version as [SongKey] compares it. */
    data class Version(val id: String, val artists: Set<String>, val durationSec: Int)

    fun sameSong(artists: Set<String>, durationSec: Int, other: Version): Boolean {
        if (artists.isEmpty() || other.artists.isEmpty() || artists.none { it in other.artists }) return false
        // A length unknown on one side (0) can't tell versions apart: the title and artist decide.
        if (durationSec <= 0 || other.durationSec <= 0) return true
        return kotlin.math.abs(durationSec - other.durationSec) <= LENGTH_SLACK_SEC
    }

    /** Versions filed by [title], for looking a song up among many. */
    class Index private constructor(private val byTitle: Map<String, List<Version>>) {
        constructor(versions: Iterable<Pair<String, Version>>) :
            this(versions.filter { it.first.isNotEmpty() }.groupBy({ it.first }, { it.second }))

        val isEmpty: Boolean get() = byTitle.isEmpty()

        /**
         * This index with one more version (an existing one with the same id replaced). Nothing is
         * normalised again: a like made in the app must not redo thousands of titles on the main thread.
         */
        fun plus(title: String, version: Version): Index {
            if (title.isEmpty()) return this
            val same = byTitle[title].orEmpty().filter { it.id != version.id }
            return Index(byTitle + (title to (same + version)))
        }

        /** The versions here of the song [title] by [artists], [durationSec] long ([exceptId] left out). */
        fun versionsOf(title: String, artists: List<String>, durationSec: Int, exceptId: String? = null): List<Version> {
            val key = SongKey.title(title).ifEmpty { return emptyList() }
            val wanted = SongKey.artists(artists)
            return byTitle[key].orEmpty().filter { it.id != exceptId && sameSong(wanted, durationSec, it) }
        }

        companion object {
            val EMPTY = Index(emptyList())
        }
    }
}
