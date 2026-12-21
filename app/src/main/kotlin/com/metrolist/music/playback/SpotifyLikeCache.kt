/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.playback

import com.metrolist.music.catalog.Catalog
import com.metrolist.spotify.models.SpotifyTrack
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber

/**
 * Process-wide cache of which Spotify track ids are in the linked account's Liked Songs.
 *
 * The app already mirrors app-side likes to Spotify, but the reverse — tracks liked directly on
 * Spotify — had no way to show a heart in the UI (the local DB `liked` flag was never set for them).
 * This cache is consulted by Spotify-sourced lists (top tracks, albums, search) so those tracks show
 * a filled heart, and is updated optimistically when the user likes/unlikes so every screen stays in
 * sync without a round-trip.
 *
 * Filled from the Liked Songs list the app keeps on disk, then kept current through [com.metrolist.music.catalog.LikedSongsSync]
 * (see [loadInternal]).
 */
object SpotifyLikeCache {
    private val _liked = MutableStateFlow<Set<String>>(emptySet())

    /**
     * The liked tracks themselves, not just their ids: the library search needs titles and artists,
     * and they arrive in the same pages the ids come from, so keeping them costs no extra request.
     */
    private val _likedTracks = MutableStateFlow<List<SpotifyTrack>>(emptyList())
    val likedTracks: StateFlow<List<SpotifyTrack>> = _likedTracks.asStateFlow()

    /** The set of Spotify track ids currently known to be liked. Observe this to render hearts. */
    val liked: StateFlow<Set<String>> = _liked.asStateFlow()

    /** Ids we've already resolved (liked or not), so we don't re-query them. */
    private val known = HashSet<String>()
    private val mutex = Mutex()

    /**
     * Likes / unlikes made in the app, with when. The account's own list lags behind a change by a
     * few seconds, so a library load that finishes right after an unlike still lists the track: those
     * fresh choices win over what the load brought, instead of the heart lighting up again.
     */
    private val recentChoices = java.util.concurrent.ConcurrentHashMap<String, Pair<Boolean, Long>>()
    private const val CHOICE_WINS_MS = 2 * 60 * 1000L

    private fun withRecentChoices(loaded: Set<String>): Set<String> {
        val now = System.currentTimeMillis()
        recentChoices.entries.removeIf { now - it.value.second > CHOICE_WINS_MS }
        if (recentChoices.isEmpty()) return loaded
        val result = loaded.toMutableSet()
        recentChoices.forEach { (id, choice) -> if (choice.first) result += id else result -= id }
        return result
    }

    fun isLiked(spotifyId: String?): Boolean = spotifyId != null && _liked.value.contains(spotifyId)

    /**
     * The liked tracks filed as songs ([com.metrolist.music.catalog.SongKey]): a like on a single
     * lights the same song on its album, and the other way round — one like per song, whichever
     * version it was given to. Set before [_liked] so a heart redrawn for a new set reads this too.
     */
    @Volatile private var songs: com.metrolist.music.catalog.SongKey.Index = com.metrolist.music.catalog.SongKey.Index.EMPTY

    /** Versions liked in the app after the list was read: they light their song until the next read. */
    private val notedSongs = java.util.concurrent.ConcurrentHashMap<String, Pair<String, com.metrolist.music.catalog.SongKey.Version>>()

    private fun versionOf(track: SpotifyTrack): Pair<String, com.metrolist.music.catalog.SongKey.Version> =
        com.metrolist.music.catalog.SongKey.title(track.name) to com.metrolist.music.catalog.SongKey.Version(
            track.id, com.metrolist.music.catalog.SongKey.artists(track.artists.map { it.name }), track.durationMs / 1000,
        )

    private fun rebuildSongs(tracks: List<SpotifyTrack>) {
        songs = com.metrolist.music.catalog.SongKey.Index(tracks.filter { it.id.isNotBlank() }.map(::versionOf) + notedSongs.values)
    }

    /**
     * Every version of the song [title] by [artists] that is liked now ([id] itself first when it
     * is): what a heart lights for, and what an unlike must take away so the heart goes out.
     */
    fun likedVersionsOf(
        id: String?,
        title: String,
        artists: List<String>,
        durationSec: Int,
        liked: Set<String> = _liked.value,
    ): List<String> {
        val own = id?.takeIf { it in liked }
        val source = id?.let(com.metrolist.music.catalog.Catalog::sourceOf)
        val others = songs.versionsOf(title, artists, durationSec, exceptId = id).map { it.id }.filter {
            it in liked && (source == null || com.metrolist.music.catalog.Catalog.sourceOf(it) == source)
        }
        return listOfNotNull(own) + others.distinct()
    }

    /**
     * The single liked catalog id that an unlike for [id] should target when [id] itself is absent
     * from [liked]: returns [id] if it is liked, or the sole matching liked version of the same song
     * in the same source if exactly one exists. Returns null if none match or multiple versions match
     * (so callers never delete unrelated versions based on fuzzy metadata).
     */
    fun unlikeTargetId(
        id: String?,
        title: String,
        artists: List<String>,
        durationSec: Int,
        liked: Set<String> = _liked.value,
    ): String? {
        if (id.isNullOrBlank()) return null
        if (id in liked) return id
        return likedVersionsOf(id, title, artists, durationSec, liked).singleOrNull()
    }

    /** Whether [track] or another version of its song is liked; pass the collected [liked] set from a composable. */
    fun isSongLiked(track: SpotifyTrack, liked: Set<String> = _liked.value): Boolean =
        track.id in liked || likedVersionsOf(track.id, track.name, track.artists.map { it.name }, track.durationMs / 1000, liked).isNotEmpty()

    /** [isSongLiked] for a track known by its parts (a row of the app's own list, the player). */
    fun isSongLiked(id: String?, title: String, artists: List<String>, durationSec: Int, liked: Set<String> = _liked.value): Boolean =
        (id != null && id in liked) || likedVersionsOf(id, title, artists, durationSec, liked).isNotEmpty()

    /** A version just liked in the app: its song lights up everywhere before the list is read again. */
    fun noteSong(id: String, title: String, artists: List<String>, durationSec: Int) {
        if (id.isBlank()) return
        val entry = com.metrolist.music.catalog.SongKey.title(title) to
            com.metrolist.music.catalog.SongKey.Version(id, com.metrolist.music.catalog.SongKey.artists(artists), durationSec)
        notedSongs[id] = entry
        // Added to the index as it is, not rebuilt from the whole list (up to thousands of tracks) on
        // every like: that rebuild, on the main thread, froze the screen for most of a second.
        songs = songs.plus(entry.first, entry.second)
        // No redraw asked here: the like's own [setLiked], right after, changes the set.
    }

    /**
     * The main account changed: its hearts are another account's. They used to stay lit for up to ten
     * minutes after a switch (until the next read), the old account's likes on the new one's pages.
     */
    fun reset() {
        synchronized(this) {
            generation++
            activeLoadJob?.cancel()
            activeLoadJob = null
            libraryLoadedAt = 0L
            synchronized(known) { known.clear() }
            recentChoices.clear()
            notedSongs.clear()
            songs = com.metrolist.music.catalog.SongKey.Index.EMPTY
            _likedTracks.value = emptyList()
            _liked.value = emptySet()
        }
        Timber.i("SpotifyLikeCache: main account changed, hearts read again")
    }

    /** Reset full state only when VK is the main account; otherwise purge stray VK entries only. */
    fun onVkAccountChanged() {
        if (Catalog.source == com.metrolist.music.constants.MetadataSource.VK) {
            reset()
            return
        }
        synchronized(this) {
            synchronized(known) { known.removeAll { com.metrolist.music.catalog.VkLibraryKey.base(it) != null } }
            recentChoices.keys.removeIf { com.metrolist.music.catalog.VkLibraryKey.base(it) != null }
            val removedNoted = notedSongs.keys.removeIf { com.metrolist.music.catalog.VkLibraryKey.base(it) != null }
            val oldLiked = _liked.value
            val nextLiked = oldLiked.filterNot { com.metrolist.music.catalog.VkLibraryKey.base(it) != null }.toSet()
            if (nextLiked.size != oldLiked.size) _liked.value = nextLiked
            val oldTracks = _likedTracks.value
            val nextTracks = oldTracks.filterNot { com.metrolist.music.catalog.VkLibraryKey.base(it.id) != null }
            if (nextTracks.size != oldTracks.size) _likedTracks.value = nextTracks
            if (removedNoted || nextTracks.size != oldTracks.size) rebuildSongs(nextTracks)
        }
    }

    /**
     * Ensures the liked-state of [spotifyIds] is loaded, querying Spotify only for ids not seen
     * before. Safe to call repeatedly (e.g. from a screen's LaunchedEffect); no-op when nothing new.
     */
    @Volatile private var generation = 0L
    @Volatile private var libraryLoadedAt = 0L
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val loadMutex = Mutex()
    @Volatile private var activeLoadJob: Job? = null
    private const val REFRESH_MS = 10 * 60 * 1000L
    private const val RETRY_MS = 60_000L

    /** Titles are only kept for as many tracks as a search can sensibly look through. */
    private const val MAX_KEPT_TRACKS = 5_000

    suspend fun ensureLoaded(@Suppress("UNUSED_PARAMETER") spotifyIds: List<String>) {
        if (!Catalog.isActive) return
        if (System.currentTimeMillis() - libraryLoadedAt < REFRESH_MS) return
        val job = synchronized(this) {
            if (System.currentTimeMillis() - libraryLoadedAt < REFRESH_MS) return
            activeLoadJob?.takeIf { it.isActive } ?: scope.launch {
                loadInternal()
            }.also { activeLoadJob = it }
        }
        // With hearts to show already (the kept list), nobody waits for the account: a full read
        // takes half a minute, and the notification waits on this when the track changes.
        if (_liked.value.isEmpty()) {
            kotlinx.coroutines.withContext(Dispatchers.IO) { seedFromDisk() }
        }
        if (_liked.value.isEmpty()) job.join()
    }

    private fun isCurrentLoad(account: String, gen: Long, vkSession: Long?): Boolean =
        generation == gen &&
            Catalog.source?.name == account &&
            (vkSession == null || vkSession == com.metrolist.music.catalog.VkExclusions.session)

    /** The kept list lights the hearts at once, before any request (only while none are shown). */
    private suspend fun seedFromDisk() {
        if (_liked.value.isNotEmpty()) return
        val account = Catalog.source?.name ?: return
        val gen = generation
        val vkSession = if (account == "VK") com.metrolist.music.catalog.VkExclusions.session else null
        val req = com.metrolist.music.catalog.LikedSongsCache.request(account)
        val kept = com.metrolist.music.catalog.LikedSongsCache.get(req)?.takeIf { it.tracks.isNotEmpty() } ?: return
        mutex.withLock {
            synchronized(this) {
                if (_liked.value.isEmpty() && isCurrentLoad(account, gen, vkSession) && req.current()) {
                    publishLocked(kept.tracks)
                }
            }
        }
    }

    /**
     * The hearts come from the whole Liked Songs list the app keeps on disk ([LikedSongsCache]), kept
     * current by [LikedSongsSync] (one page asked when only new likes came on top). This used to page
     * the whole account again by itself, 40 requests with no pause right while the likes sync and the
     * background read did the same: Spotify answered 429 part-way, a page Spotify sent short (a
     * track it has no data for) was taken for the end, and the hearts then knew only the latest few
     * hundred likes for ten minutes — older likes showed no heart in albums (2026-11-26).
     */
    private suspend fun loadInternal() = loadMutex.withLock {
        if (System.currentTimeMillis() - libraryLoadedAt < REFRESH_MS) return
        // Later the hearts already shown are newer than the copy on disk: it only fills an empty set.
        val account = Catalog.source?.name ?: return
        val gen = generation
        val vkSession = if (account == "VK") com.metrolist.music.catalog.VkExclusions.session else null
        seedFromDisk()
        val fresh = runCatching { com.metrolist.music.catalog.LikedSongsSync.refresh() }
            .onFailure { if (it is CancellationException) throw it }
            .getOrNull()
        if (fresh == null) {
            // Not read now (no network, 429): what is shown stays, asked again in a minute.
            synchronized(this) {
                if (isCurrentLoad(account, gen, vkSession)) {
                    Timber.w("SpotifyLikeCache: liked songs not read, asked again soon")
                    libraryLoadedAt = System.currentTimeMillis() - REFRESH_MS + RETRY_MS
                }
            }
            return
        }
        // Switched to another account while reading: this list is the old one's.
        if (!publish(fresh.tracks, account, gen, vkSession)) return
        Timber.i("SpotifyLikeCache: %d liked tracks (the account counts %d)", _liked.value.size, fresh.total)
    }

    private suspend fun publish(tracks: List<SpotifyTrack>, account: String, gen: Long, vkSession: Long?): Boolean =
        mutex.withLock {
            synchronized(this) {
                if (!isCurrentLoad(account, gen, vkSession)) return@synchronized false
                publishLocked(tracks)
                libraryLoadedAt = System.currentTimeMillis()
                true
            }
        }

    private fun publishLocked(tracks: List<SpotifyTrack>) {
        val all = tracks.mapNotNullTo(HashSet()) { it.id.takeIf { id -> id.isNotBlank() } }
        synchronized(known) {
            known.clear()
            known.addAll(all)
        }
        // The list now has what was noted since the last read, and anything recently unliked must not linger.
        val now = System.currentTimeMillis()
        notedSongs.keys.removeAll { id ->
            id in all || recentChoices[id]?.let { !it.first && now - it.second <= CHOICE_WINS_MS } == true
        }
        rebuildSongs(tracks)
        // Likes and unlikes just made in the app win over the (lagging) account list.
        _liked.value = withRecentChoices(all)
        _likedTracks.value = if (tracks.size > MAX_KEPT_TRACKS) tracks.take(MAX_KEPT_TRACKS) else tracks
    }

    /**
     * The like or unlike made in the app in the last two minutes for [spotifyId], or null: the
     * account's list lags behind it, so a sync that read the list just before must not undo it.
     */
    fun allowVkSync(released: Set<String>) {
        recentChoices.entries.removeIf { (id, value) ->
            !value.first && com.metrolist.music.catalog.VkLibraryKey.base(id)?.let { it in released } == true
        }
        if (Catalog.source == com.metrolist.music.constants.MetadataSource.VK) {
            libraryLoadedAt = 0L
        }
    }

    fun recentChoice(spotifyId: String): Boolean? {
        val choice = recentChoices[spotifyId] ?: return null
        return choice.first.takeIf { System.currentTimeMillis() - choice.second <= CHOICE_WINS_MS }
    }

    /** Optimistically reflect a like/unlike so all observing screens update immediately. */
    fun setLiked(spotifyId: String?, liked: Boolean) {
        if (spotifyId.isNullOrBlank()) return
        setLikedMany(listOf(spotifyId), liked)
    }

    /**
     * Optimistically reflect a like/unlike for one or more versions of the same song in a single
     * state emission so screens never flicker or keep another version lit after an unlike.
     */
    @Synchronized
    fun setLikedMany(spotifyIds: Collection<String>, liked: Boolean) {
        val clean = spotifyIds.filter { it.isNotBlank() }.distinct()
        if (clean.isEmpty()) return
        val now = System.currentTimeMillis()
        synchronized(known) { known.addAll(clean) }
        clean.forEach { id ->
            recentChoices[id] = liked to now
            if (!liked) notedSongs.remove(id)
        }
        val current = _liked.value
        _liked.value = if (liked) current + clean else current - clean.toSet()
    }

    /** Seed a batch of ids as liked without a network call (e.g. the Liked Songs list). */
    @Synchronized
    fun markLiked(spotifyIds: Collection<String>) {
        val current = _liked.value
        val clean = spotifyIds.filter { it.isNotBlank() && it !in current && recentChoice(it) != false }
        if (clean.isEmpty()) return
        synchronized(known) { known.addAll(clean) }
        _liked.value = current + clean
    }
}
