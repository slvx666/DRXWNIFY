/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.catalog

import com.metrolist.music.constants.MetadataSource
import com.metrolist.music.constants.SongSortType
import com.metrolist.music.db.MusicDatabase
import com.metrolist.music.db.entities.Song
import com.metrolist.music.resolver.FallbackIds
import com.metrolist.music.resolver.SourceSearch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.map

/**
 * What the app's Liked Songs show, out of every liked row in the database: the main account's likes,
 * one row per song (a single and its album version liked on Spotify are one song), and the likes kept
 * in the app alone that the main account has no version of ([LocalLikes]). One list, one number
 * (asked for on 2026-11-27). Left out: a local copy whose song the account has (it is under "Local"),
 * and another account's likes ([LikeOwners]: Spotify's while VK is the main account, VK's while
 * Spotify is), which wait in the database for that account to be the main one again.
 */
object LikedView {
    private enum class Kind { MAIN, LOCAL, OTHER }

    /** The rows of [songs] to show, in their order. Without a main account: all of them. */
    fun visible(database: MusicDatabase, songs: List<Song>): List<Song> {
        val main = Catalog.source ?: return songs
        if (songs.isEmpty()) return songs
        val catalogOf = catalogIds(database, songs)
        val twins = LocalLikes.twins.value
        fun kindOf(song: Song): Kind {
            val catalog = catalogOf[song.id]
            // Another account's like waits for that account to be the main one again (each account
            // keeps its own likes); the app's own likes show under any main account.
            val owner = LikeOwners.ownerOf(song.id, catalog)
            if (owner == LikeOwners.LOCAL) return Kind.LOCAL
            if (owner != main.name) return Kind.OTHER
            return when {
                catalog == null -> Kind.LOCAL
                catalog.startsWith(SourceSearch.CATALOG_PREFIX) ->
                    if (main == MetadataSource.VK && Catalog.isVkId(catalog)) Kind.MAIN else Kind.LOCAL
                Catalog.sourceOf(catalog) == main -> Kind.MAIN
                else -> Kind.OTHER
            }
        }
        val kinds = songs.associate { it.id to kindOf(it) }
        val kept = HashSet<String>()
        val keptCatalog = HashSet<String>()
        // Songs shown so far, by folded title.
        val shown = HashMap<String, MutableList<SongKey.Version>>()
        /** Shows [song] unless its song is shown already. */
        fun show(song: Song): Boolean {
            val title = SongKey.title(song.song.title)
            val version = SongKey.Version(song.id, SongKey.artists(song.artists.map { it.name }), song.song.duration)
            if (title.isNotEmpty()) {
                val same = shown.getOrPut(title) { ArrayList(1) }
                if (same.any { SongKey.sameSong(version.artists, version.durationSec, it) }) return false
                same += version
            }
            kept += song.id
            return true
        }
        // The account's own rows first, so a song is shown as the account's version.
        for (song in songs) {
            if (kinds[song.id] != Kind.MAIN) continue
            if (main == MetadataSource.VK && VkExclusions.contains(catalogOf[song.id] ?: song.id)) continue
            if (show(song)) catalogOf[song.id]?.let { keptCatalog += it }
        }
        for (song in songs) {
            if (kinds[song.id] != Kind.LOCAL) continue
            // Its twin shows (or will, once the account's list is read): this copy is under "Local".
            val twin = twins[song.id]
            if (twin != null && (twin in keptCatalog || com.metrolist.music.playback.SpotifyLikeCache.isLiked(twin))) continue
            show(song)
        }
        return songs.filter { it.id in kept }
    }

    /** The local rows among [songs] that "Local" lists: those kept in the app alone, and copies with a twin. */
    fun localAmong(database: MusicDatabase, songs: List<Song>): Set<String> {
        val local = com.metrolist.music.playback.LikeTarget.localOnlyAmong(database, songs.map { it.id }).toMutableSet()
        val twins = LocalLikes.twins.value
        songs.forEach { if (it.id in twins) local += it.id }
        return local
    }

    /** [visible] of every liked row, kept current with the rows, the twins and the main account. */
    private val observers = mutableMapOf<Triple<MusicDatabase, SongSortType, Boolean>, Flow<List<Song>>>()
    private val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)

    @Synchronized
    fun likedSongs(database: MusicDatabase, sortType: SongSortType, descending: Boolean): Flow<List<Song>> =
        observers.getOrPut(Triple(database, sortType, descending)) {
            combine(
                database.likedSongs(sortType, descending),
                LocalLikes.twins,
                Catalog.state.map { it.source }.distinctUntilChanged(),
                com.metrolist.music.playback.SpotifyLikeCache.liked.map { it.isEmpty() }.distinctUntilChanged(),
                VkExclusions.version,
            ) { songs, _, _, _, _ -> visible(database, songs) }
                .flowOn(Dispatchers.IO)
                .shareIn(scope, kotlinx.coroutines.flow.SharingStarted.WhileSubscribed(60_000, 0), replay = 1)
        }

    // A disconnected VK account may leave local src:VK rows visible in the library.
    // Keep them playable without using them as seeds for another main account.
    fun recommendationLikes(database: MusicDatabase, sortType: SongSortType, descending: Boolean): Flow<List<Song>> =
        likedSongs(database, sortType, descending).map { songs ->
            val main = Catalog.source
            if (main == null || main == MetadataSource.VK) songs
            else songs.filterNot { SourceSearch.providerOf(it.id) == com.metrolist.music.resolver.AudioProviderId.VK }
        }

    /** How many [likedSongs] there are. */
    fun count(database: MusicDatabase): Flow<Int> =
        likedSongs(database, SongSortType.CREATE_DATE, true).map { it.size }.distinctUntilChanged()

    /**
     * The catalog track behind each row: from its own id ("mfb:<id>", "spotify:<id>") or its YouTube
     * video's match. A row may map to several Spotify tracks (a single and its album version): any
     * one of them names the catalog.
     */
    private fun catalogIds(database: MusicDatabase, songs: List<Song>): Map<String, String> {
        val result = HashMap<String, String>()
        val videos = ArrayList<String>()
        val youTubeMain = Catalog.source == MetadataSource.YOUTUBE
        for (song in songs) {
            val id = song.id
            val own = FallbackIds.catalogIdOf(id)
                ?: id.takeIf { it.startsWith("spotify:") }?.substringAfterLast(':')
                ?: com.metrolist.music.playback.SpotifyMetadataRegistry.get(id)?.id?.takeIf { it.isNotBlank() }
            if (own != null) result[id] = own else videos += id
        }
        videos.chunked(400).forEach { chunk ->
            runCatching { database.getSpotifyMatchesByYouTubeIds(chunk) }.getOrElse { emptyList() }
                .forEach { m -> result.putIfAbsent(m.youtubeId, m.spotifyId) }
        }
        // YouTube Music the main account: a video is its own track there — liked on YouTube, or
        // liked in the app alone (sent to YouTube by the sync). One standing for a Spotify like and
        // not liked on YouTube stays Spotify's, out of this list.
        if (youTubeMain) {
            val onYouTube = com.metrolist.music.playback.SpotifyLikeCache.liked.value
            videos.filter { YtmCatalog.isVideoId(it) && result[it] == null }.forEach { v -> result[v] = v }
            songs.forEach { if (YtmCatalog.isVideoId(it.id) && it.id in onYouTube) result[it.id] = it.id }
        }
        return result
    }
}
