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
     * Ensures the liked-state of [spotifyIds] is loaded, querying Spotify only for ids not seen
     * before. Safe to call repeatedly (e.g. from a screen's LaunchedEffect); no-op when nothing new.
     */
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

    /** The kept list lights the hearts at once, before any request (only while none are shown). */
    private suspend fun seedFromDisk() {
        if (_liked.value.isNotEmpty()) return
        val account = Catalog.source?.name ?: return
        val kept = com.metrolist.music.catalog.LikedSongsCache.get(account)?.takeIf { it.tracks.isNotEmpty() } ?: return
        mutex.withLock { if (_liked.value.isEmpty()) publishLocked(kept.tracks) }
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
        seedFromDisk()
        val fresh = runCatching { com.metrolist.music.catalog.LikedSongsSync.refresh() }
            .onFailure { if (it is CancellationException) throw it }
            .getOrNull()
        if (fresh == null) {
            // Not read now (no network, 429): what is shown stays, asked again in a minute.
            Timber.w("SpotifyLikeCache: liked songs not read, asked again soon")
            libraryLoadedAt = System.currentTimeMillis() - REFRESH_MS + RETRY_MS
            return
        }
        publish(fresh.tracks)
        libraryLoadedAt = System.currentTimeMillis()
        Timber.i("SpotifyLikeCache: %d liked tracks", _liked.value.size)
    }

    private suspend fun publish(tracks: List<SpotifyTrack>) = mutex.withLock { publishLocked(tracks) }

    private fun publishLocked(tracks: List<SpotifyTrack>) {
        val all = tracks.mapNotNullTo(HashSet()) { it.id.takeIf { id -> id.isNotBlank() } }
        known.clear()
        known.addAll(all)
        // Likes and unlikes just made in the app win over the (lagging) account list.
        _liked.value = withRecentChoices(all)
        _likedTracks.value = if (tracks.size > MAX_KEPT_TRACKS) tracks.take(MAX_KEPT_TRACKS) else tracks
    }

    /**
     * The like or unlike made in the app in the last two minutes for [spotifyId], or null: the
     * account's list lags behind it, so a sync that read the list just before must not undo it.
     */
    fun recentChoice(spotifyId: String): Boolean? {
        val choice = recentChoices[spotifyId] ?: return null
        return choice.first.takeIf { System.currentTimeMillis() - choice.second <= CHOICE_WINS_MS }
    }

    /** Optimistically reflect a like/unlike so all observing screens update immediately. */
    fun setLiked(spotifyId: String?, liked: Boolean) {
        if (spotifyId.isNullOrBlank()) return
        synchronized(known) { known.add(spotifyId) }
        recentChoices[spotifyId] = liked to System.currentTimeMillis()
        _liked.value = if (liked) _liked.value + spotifyId else _liked.value - spotifyId
    }

    /** Seed a batch of ids as liked without a network call (e.g. the Liked Songs list). */
    fun markLiked(spotifyIds: Collection<String>) {
        val current = _liked.value
        val clean = spotifyIds.filter { it.isNotBlank() && it !in current }
        if (clean.isEmpty()) return
        synchronized(known) { known.addAll(clean) }
        _liked.value = current + clean
    }
}
