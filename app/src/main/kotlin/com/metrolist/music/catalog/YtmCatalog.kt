/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.catalog

import com.metrolist.innertube.YouTube
import com.metrolist.innertube.models.AlbumItem
import com.metrolist.innertube.models.ArtistItem
import com.metrolist.innertube.models.PlaylistItem
import com.metrolist.innertube.models.SongItem
import com.metrolist.innertube.pages.ArtistPage
import com.metrolist.innertube.utils.completed
import com.metrolist.innertube.utils.parseCookieString
import com.metrolist.music.ui.utils.resize
import com.metrolist.spotify.ArtistTopTracksResponse
import com.metrolist.spotify.models.SpotifyAlbum
import com.metrolist.spotify.models.SpotifyArtist
import com.metrolist.spotify.models.SpotifyImage
import com.metrolist.spotify.models.SpotifyLibraryEntry
import com.metrolist.spotify.models.SpotifyPaging
import com.metrolist.spotify.models.SpotifyPlaylist
import com.metrolist.spotify.models.SpotifyPlaylistOwner
import com.metrolist.spotify.models.SpotifyPlaylistTrack
import com.metrolist.spotify.models.SpotifyPlaylistTracksRef
import com.metrolist.spotify.models.SpotifySavedTrack
import com.metrolist.spotify.models.SpotifySearchResult
import com.metrolist.spotify.models.SpotifySimpleAlbum
import com.metrolist.spotify.models.SpotifySimpleArtist
import com.metrolist.spotify.models.SpotifyTrack
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * YouTube Music as a catalog, beside Spotify, Yandex Music and VK (asked for on 2026-11-27: "the
 * main account on the level of Spotify"): the same models, so the library, albums, artists,
 * playlists, search and likes work for it as they do for Spotify.
 *
 * Ids:
 *  - a track is its video id itself (11 characters): the id its song row, its history and its
 *    downloads already have, and what plays — no lookup, the audio is that video;
 *  - an album, an artist or a playlist is `ytm_` + YouTube's own id (an album's browse id
 *    `MPREb_…`, an artist's channel `UC…`, a playlist's id without `VL`).
 */
object YtmCatalog {
    const val PREFIX = "ytm_"
    const val LIKED_SONGS_ID = "ytm_liked"

    /** A YouTube video id: 11 characters of [A-Za-z0-9_-]. No other catalog's track id looks so. */
    fun isVideoId(id: String?): Boolean =
        id != null && id.length == 11 && id.all { it.isLetterOrDigit() || it == '_' || it == '-' }

    fun isYtmId(id: String?): Boolean = id != null && (id.startsWith(PREFIX) || isVideoId(id))

    fun entityId(raw: String) = PREFIX + raw.removePrefix("VL")

    fun rawOf(id: String): String = id.removePrefix(PREFIX)

    private fun isAlbumRaw(raw: String) = raw.startsWith("MPREb")

    private fun isArtistRaw(raw: String) = raw.startsWith("UC") && raw.length == 24

    /** Signed in to YouTube (the cookie has the session): the library and writing work. */
    val isAuthenticated: Boolean
        get() = isSignedIn(YouTube.cookie)

    fun isSignedIn(cookie: String?): Boolean =
        !cookie.isNullOrBlank() && runCatching { "SAPISID" in parseCookieString(cookie) }.getOrDefault(false)

    // ── mapping ──

    private fun images(url: String?): List<SpotifyImage> =
        url?.takeIf { it.isNotBlank() }?.let {
            listOf(SpotifyImage(url = runCatching { it.resize(544, 544) }.getOrDefault(it), width = 544, height = 544))
        }.orEmpty()

    private fun artistsOf(list: List<com.metrolist.innertube.models.Artist>?): List<SpotifySimpleArtist> =
        list.orEmpty().filter { it.name.isNotBlank() }.map { a ->
            SpotifySimpleArtist(id = a.id?.takeIf { it.isNotBlank() }?.let(::entityId), name = a.name)
        }

    fun trackOf(s: SongItem, album: SpotifySimpleAlbum? = null): SpotifyTrack = SpotifyTrack(
        id = s.id,
        name = s.title,
        artists = artistsOf(s.artists),
        album = s.album?.let { a ->
            SpotifySimpleAlbum(id = entityId(a.id), name = a.name, images = images(s.thumbnail).ifEmpty { album?.images.orEmpty() }, albumType = "album")
        } ?: album?.let { if (it.images.isEmpty()) it.copy(images = images(s.thumbnail)) else it }
            ?: SpotifySimpleAlbum(id = "", name = "", images = images(s.thumbnail)),
        durationMs = (s.duration ?: 0) * 1000,
        explicit = s.explicit,
        uri = "ytm:track:${s.id}",
    )

    private fun simpleAlbumOf(a: AlbumItem, type: String = "album"): SpotifyAlbum = SpotifyAlbum(
        id = entityId(a.browseId),
        name = a.title,
        albumType = type,
        artists = artistsOf(a.artists),
        images = images(a.thumbnail),
        releaseDate = a.year?.toString(),
        uri = "ytm:album:${a.browseId}",
    )

    private fun artistOf(a: ArtistItem): SpotifyArtist =
        SpotifyArtist(id = entityId(a.id), name = a.title, images = images(a.thumbnail), uri = "ytm:artist:${a.id}")

    private fun playlistOf(p: PlaylistItem): SpotifyPlaylist = SpotifyPlaylist(
        id = entityId(p.id),
        name = p.title,
        images = images(p.thumbnail),
        owner = p.author?.let { SpotifyPlaylistOwner(id = it.id.orEmpty(), displayName = it.name) },
        tracks = SpotifyPlaylistTracksRef(total = p.songCountText?.filter { it.isDigit() }?.toIntOrNull() ?: 0),
        uri = "ytm:playlist:${p.id}",
    )

    // ── entities ──

    suspend fun album(id: String): Result<SpotifyAlbum> = runCatching {
        val raw = rawOf(id)
        val page = YouTube.album(raw).getOrThrow()
        val base = simpleAlbumOf(page.album, if (page.songs.size in 1..3) "single" else if (page.songs.size in 4..6) "ep" else "album")
        val simple = SpotifySimpleAlbum(id = base.id, name = base.name, images = base.images, albumType = base.albumType, artists = base.artists)
        val tracks = page.songs.mapIndexed { i, s ->
            trackOf(s, simple).copy(album = simple, trackNumber = i + 1)
        }
        base.copy(
            id = id,
            totalTracks = tracks.size,
            tracks = SpotifyPaging(items = tracks, total = tracks.size, limit = tracks.size),
        )
    }

    private val artistPages = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, ArtistPage>>()

    private suspend fun artistPage(id: String): ArtistPage {
        artistPages[id]?.takeIf { System.currentTimeMillis() - it.first < PAGE_TTL_MS }?.let { return it.second }
        val page = YouTube.artist(rawOf(id)).getOrThrow()
        artistPages[id] = System.currentTimeMillis() to page
        return page
    }

    suspend fun artist(id: String): Result<SpotifyArtist> = runCatching {
        val page = artistPage(id)
        artistOf(page.artist).copy(id = id)
    }

    suspend fun artistTopTracks(id: String): Result<ArtistTopTracksResponse> = runCatching {
        val page = artistPage(id)
        val section = page.sections.firstOrNull { s -> s.items.any { it is SongItem } }
        val first = section?.items?.filterIsInstance<SongItem>().orEmpty()
        // The songs' own list ("Show all") has more than the five the page shows.
        val more = section?.moreEndpoint?.browseId?.takeIf { it.startsWith("VL") }?.let { browse ->
            runCatching { YouTube.playlist(browse.removePrefix("VL")).getOrThrow().songs }.getOrNull()
        }.orEmpty()
        ArtistTopTracksResponse((first + more).distinctBy { it.id }.take(30).map { trackOf(it) })
    }

    suspend fun artistAlbums(id: String): Result<List<SpotifyAlbum>> = runCatching {
        val page = artistPage(id)
        val sections = page.sections.filter { s -> s.items.any { it is AlbumItem } }
        coroutineScope {
            sections.mapIndexed { index, section ->
                async {
                    val title = section.title.lowercase()
                    val type = when {
                        "single" in title || "сингл" in title || " ep" in title || title.startsWith("ep") -> "single"
                        index == 0 -> "album"
                        else -> "single"
                    }
                    val all = section.moreEndpoint?.let { more ->
                        runCatching { YouTube.artistItems(more).getOrThrow().items.filterIsInstance<AlbumItem>() }.getOrNull()
                    } ?: section.items.filterIsInstance<AlbumItem>()
                    all.map { simpleAlbumOf(it, type) }
                }
            }.flatMap { it.await() }
        }
            .distinctBy { it.id }
            .sortedByDescending { it.releaseDate.orEmpty() }
            .also { if (it.isEmpty()) throw IllegalStateException("No releases for artist $id") }
    }

    /** "Fans might also like" of an artist's page. */
    suspend fun relatedArtists(id: String): Result<List<SpotifyArtist>> = runCatching {
        artistPage(id).sections.flatMap { it.items.filterIsInstance<ArtistItem>() }
            .filter { isArtistRaw(it.id) && it.id != rawOf(id) }
            .distinctBy { it.id }
            .map(::artistOf)
    }

    suspend fun getTrack(id: String): Result<SpotifyTrack> = runCatching {
        // The watch queue of the video names its title, artists, album and cover.
        val song = YouTube.queue(videoIds = listOf(id)).getOrThrow().firstOrNull { it.id == id }
            ?: throw IllegalStateException("YouTube track not found: $id")
        trackOf(song)
    }

    private val playlistTracksCache = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, List<SongItem>>>()

    suspend fun playlist(id: String): Result<SpotifyPlaylist> = runCatching {
        if (id == LIKED_SONGS_ID) {
            return@runCatching SpotifyPlaylist(id = id, name = Catalog.likedSongsName, tracks = SpotifyPlaylistTracksRef(total = likedCount()))
        }
        val page = YouTube.playlist(rawOf(id)).getOrThrow()
        playlistOf(page.playlist).copy(id = id)
    }

    private suspend fun playlistSongs(id: String, fresh: Boolean): List<SongItem> {
        playlistTracksCache[id]?.takeIf { !fresh || System.currentTimeMillis() - it.first < PAGE_TTL_MS }?.let { return it.second }
        val songs = YouTube.playlist(rawOf(id)).completed().getOrThrow().songs
        playlistTracksCache[id] = System.currentTimeMillis() to songs
        return songs
    }

    suspend fun playlistTracks(id: String, limit: Int, offset: Int): Result<SpotifyPaging<SpotifyPlaylistTrack>> = runCatching {
        val all = if (id == LIKED_SONGS_ID) likedList() else playlistSongs(id, fresh = offset == 0)
        SpotifyPaging(
            items = all.drop(offset).take(limit).map { SpotifyPlaylistTrack(track = trackOf(it)) },
            total = all.size,
            limit = limit,
            offset = offset,
        )
    }

    // ── the library ──

    private val libraryMutex = Mutex()

    @Volatile
    private var likedCache: Pair<Long, List<SongItem>>? = null

    @Volatile
    private var libraryCache: Pair<Long, Library>? = null

    private data class Library(
        val playlists: List<PlaylistItem>,
        val albums: List<AlbumItem>,
        val artists: List<ArtistItem>,
    )

    private fun likedCount(): Int = likedCache?.second?.size ?: 0

    /** "Liked music", the whole list (followed to its end). */
    private suspend fun likedList(force: Boolean = false): List<SongItem> = libraryMutex.withLock {
        likedCache?.takeIf { !force && System.currentTimeMillis() - it.first < LIBRARY_TTL_MS }?.let { return it.second }
        check(isAuthenticated) { "YouTube account not linked" }
        val songs = YouTube.playlist("LM").completed().getOrThrow().songs
        likedCache = System.currentTimeMillis() to songs
        songs
    }

    private suspend fun library(): Library {
        libraryCache?.takeIf { System.currentTimeMillis() - it.first < LIBRARY_TTL_MS }?.let { return it.second }
        check(isAuthenticated) { "YouTube account not linked" }
        val lib = coroutineScope {
            val playlists = async {
                YouTube.library("FEmusic_liked_playlists").completed().getOrNull()?.items.orEmpty()
                    .filterIsInstance<PlaylistItem>()
                    // "Liked music" is the liked songs entry; "Episodes for later" is podcasts'.
                    .filter { it.id != "LM" && it.id != "SE" && !it.isPodcast }
            }
            val albums = async {
                YouTube.library("FEmusic_liked_albums").completed().getOrNull()?.items.orEmpty().filterIsInstance<AlbumItem>()
            }
            val artists = async {
                YouTube.library("FEmusic_library_corporate_artists").completed().getOrNull()?.items.orEmpty()
                    .filterIsInstance<ArtistItem>()
                    .ifEmpty {
                        YouTube.library("FEmusic_library_corpus_artists").completed().getOrNull()?.items.orEmpty().filterIsInstance<ArtistItem>()
                    }
            }
            Library(playlists.await(), albums.await(), artists.await())
        }
        libraryCache = System.currentTimeMillis() to lib
        return lib
    }

    fun invalidate() {
        likedCache = null
        libraryCache = null
        playlistTracksCache.clear()
        artistPages.clear()
    }

    suspend fun likedSongs(limit: Int, offset: Int): Result<SpotifyPaging<SpotifySavedTrack>> = runCatching {
        val all = likedList()
        SpotifyPaging(
            items = all.drop(offset).take(limit).map { SpotifySavedTrack(track = trackOf(it)) },
            total = all.size,
            limit = limit,
            offset = offset,
        )
    }

    /** The whole YouTube Music library as library entries: liked music, playlists, albums, artists. */
    suspend fun library(likedSongsName: String): Result<List<SpotifyLibraryEntry>> = runCatching {
        val lib = library()
        val count = runCatching { likedList().size }.getOrDefault(likedCount())
        val liked = SpotifyLibraryEntry(
            kind = SpotifyLibraryEntry.Kind.LIKED_SONGS,
            id = LIKED_SONGS_ID,
            uri = "ytm:collection",
            name = likedSongsName,
            totalCount = count,
            pinned = true,
        )
        listOf(liked) +
            lib.playlists.map { p ->
                SpotifyLibraryEntry(
                    kind = SpotifyLibraryEntry.Kind.PLAYLIST,
                    id = entityId(p.id),
                    uri = "ytm:playlist:${p.id}",
                    name = p.title,
                    creator = p.author?.name,
                    imageUrl = images(p.thumbnail).firstOrNull()?.url,
                    totalCount = p.songCountText?.filter { it.isDigit() }?.toIntOrNull() ?: 0,
                )
            } +
            lib.albums.map { a ->
                SpotifyLibraryEntry(
                    kind = SpotifyLibraryEntry.Kind.ALBUM,
                    id = entityId(a.browseId),
                    uri = "ytm:album:${a.browseId}",
                    name = a.title,
                    creator = a.artists.orEmpty().joinToString(", ") { it.name }.ifBlank { null },
                    imageUrl = images(a.thumbnail).firstOrNull()?.url,
                    albumType = "album",
                    year = a.year,
                )
            } +
            lib.artists.map { a ->
                SpotifyLibraryEntry(
                    kind = SpotifyLibraryEntry.Kind.ARTIST,
                    id = entityId(a.id),
                    uri = "ytm:artist:${a.id}",
                    name = a.title,
                    imageUrl = images(a.thumbnail).firstOrNull()?.url,
                )
            }
    }

    // ── likes, saved albums and playlists, follows ──

    suspend fun saveTrack(id: String): Result<Unit> = setLiked(id, true)

    suspend fun removeTrack(id: String): Result<Unit> = setLiked(id, false)

    private suspend fun setLiked(id: String, liked: Boolean): Result<Unit> {
        if (!isVideoId(id)) return Result.failure(IllegalArgumentException("Not a YouTube track: $id"))
        if (!isAuthenticated) return Result.failure(IllegalStateException("YouTube account not linked"))
        return YouTube.likeVideo(id, liked).map { }.onSuccess { likedCache = null }
    }

    suspend fun isAlbumSaved(id: String): Result<Boolean> = runCatching {
        val raw = rawOf(id)
        library().albums.any { it.browseId == raw }
    }

    private suspend fun albumPlaylistId(id: String): String {
        val raw = rawOf(id)
        library().albums.firstOrNull { it.browseId == raw }?.playlistId?.let { return it }
        return YouTube.album(raw, withSongs = false).getOrThrow().album.playlistId
    }

    suspend fun saveAlbum(id: String): Result<Unit> = runCatching {
        check(isAuthenticated) { "YouTube account not linked" }
        YouTube.likePlaylist(albumPlaylistId(id), true).getOrThrow()
        libraryCache = null
    }

    suspend fun removeAlbum(id: String): Result<Unit> = runCatching {
        check(isAuthenticated) { "YouTube account not linked" }
        YouTube.likePlaylist(albumPlaylistId(id), false).getOrThrow()
        libraryCache = null
    }

    suspend fun isPlaylistSaved(id: String): Result<Boolean> = runCatching {
        val raw = rawOf(id)
        library().playlists.any { it.id == raw }
    }

    suspend fun setPlaylistSaved(id: String, save: Boolean): Result<Unit> = runCatching {
        check(isAuthenticated) { "YouTube account not linked" }
        YouTube.likePlaylist(rawOf(id), save).getOrThrow()
        libraryCache = null
    }

    suspend fun isFollowingArtist(id: String): Result<Boolean> = runCatching {
        val raw = rawOf(id)
        library().artists.any { it.id == raw } || artistPage(id).isSubscribed
    }

    suspend fun setFollowingArtist(id: String, follow: Boolean): Result<Unit> = runCatching {
        check(isAuthenticated) { "YouTube account not linked" }
        val channel = runCatching { artistPage(id).artist.channelId }.getOrNull() ?: rawOf(id)
        YouTube.subscribeChannel(channel, follow).getOrThrow()
        libraryCache = null
        artistPages.remove(id)
    }

    // ── search ──

    suspend fun search(query: String, types: List<String>, limit: Int, offset: Int): Result<SpotifySearchResult> = runCatching {
        coroutineScope {
            fun <T> page(items: List<T>) = SpotifyPaging(items = items.drop(offset).take(limit), total = items.size, limit = limit, offset = offset)
            val songs = async {
                if ("track" in types) YouTube.search(query, YouTube.SearchFilter.FILTER_SONG).getOrNull()?.items.orEmpty().filterIsInstance<SongItem>() else emptyList()
            }
            val albums = async {
                if ("album" in types) YouTube.search(query, YouTube.SearchFilter.FILTER_ALBUM).getOrNull()?.items.orEmpty().filterIsInstance<AlbumItem>() else emptyList()
            }
            val artists = async {
                if ("artist" in types) YouTube.search(query, YouTube.SearchFilter.FILTER_ARTIST).getOrNull()?.items.orEmpty().filterIsInstance<ArtistItem>() else emptyList()
            }
            val playlists = async {
                if ("playlist" in types) YouTube.search(query, YouTube.SearchFilter.FILTER_FEATURED_PLAYLIST).getOrNull()?.items.orEmpty().filterIsInstance<PlaylistItem>() else emptyList()
            }
            SpotifySearchResult(
                tracks = page(songs.await().map { trackOf(it) }),
                albums = page(albums.await().map { simpleAlbumOf(it) }),
                artists = page(artists.await().filter { isArtistRaw(it.id) }.map(::artistOf)),
                playlists = page(playlists.await().map(::playlistOf)),
            )
        }
    }

    // ── writing playlists ──

    /** Creates a playlist in the user's YouTube Music; returns its catalog id. */
    suspend fun createPlaylist(title: String): Result<String> = runCatching {
        check(isAuthenticated) { "YouTube account not linked" }
        val raw = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { YouTube.createPlaylist(title) }
            ?: throw IllegalStateException("YouTube refused to create the playlist")
        libraryCache = null
        entityId(raw)
    }

    /** Adds YouTube tracks (video ids) to one of the user's playlists. */
    suspend fun addToPlaylist(playlistId: String, trackIds: List<String>): Result<Unit> = runCatching {
        check(isAuthenticated) { "YouTube account not linked" }
        val raw = rawOf(playlistId)
        trackIds.filter(::isVideoId).forEach { YouTube.addToPlaylist(raw, it).getOrThrow() }
        playlistTracksCache.remove(playlistId)
    }

    fun kindOf(id: String): String {
        val raw = rawOf(id)
        return when {
            isVideoId(id) -> "track"
            isAlbumRaw(raw) -> "album"
            isArtistRaw(raw) -> "artist"
            else -> "playlist"
        }
    }

    private const val LIBRARY_TTL_MS = 5 * 60_000L
    private const val PAGE_TTL_MS = 10 * 60_000L
}
