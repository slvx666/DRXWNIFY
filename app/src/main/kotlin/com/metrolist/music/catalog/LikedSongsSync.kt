/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.catalog

import com.metrolist.music.catalog.LikedSongsCache.Request
import com.metrolist.spotify.models.SpotifySavedTrack
import com.metrolist.spotify.models.SpotifyTrack
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import timber.log.Timber

/**
 * The main account's whole Liked Songs, read in the background, page after page with a pause
 * between them, into [LikedSongsCache] — for those who never open the list: the dice and the
 * "For you" covers draw from every like, not only the latest few hundred, and the list opens at once
 * when it is opened. Once read, a later run asks only for the first page to see what changed.
 */
object LikedSongsSync {
    private const val PAGE = 50
    private const val PAGE_PAUSE_MS = 700L
    private const val RETRIES = 3

    /** After the app starts: the home page and the first track come first. */
    private const val START_DELAY_MS = 20_000L

    /** Not more often than this per account in one run. */
    private const val CHECK_EVERY_MS = 3 * 60 * 60_000L

    /** Far past any real library: a safety stop. */
    private const val MAX_TRACKS = 20_000

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile private var job: Job? = null

    @Volatile private var lastDone: Pair<Request, Long>? = null

    /** One reader at a time: the hearts' cache and this background read used to page the list at once (429). */
    private val readMutex = kotlinx.coroutines.sync.Mutex()

    /** A restored exclusion must be able to reappear on the next read, even within the cache TTL. */
    fun vkChoicesChanged() {
        if (lastDone?.first?.account == "VK") lastDone = null
        val request = LikedSongsCache.request("VK")
        scope.launch { LikedSongsCache.markVkStale(request) }
    }

    /** Reads the list in the background unless it is being read or was checked lately. */
    fun start(delayMs: Long = START_DELAY_MS) {
        if (job?.isActive == true) return
        job = scope.launch {
            delay(delayMs)
            Catalog.awaitAccounts()
            val request = LikedSongsCache.request(Catalog.source?.name ?: return@launch)
            lastDone?.takeIf { it.first == request && System.currentTimeMillis() - it.second < CHECK_EVERY_MS }
                ?.let { return@launch }
            refresh()
        }
    }

    /**
     * Brings the kept list up to date now (nothing asked when it is fresh, one page when only new
     * likes came on top, every page otherwise) and returns it; null when the account can't be read.
     * What [com.metrolist.music.playback.SpotifyLikeCache] lights the hearts from.
     */
    suspend fun refresh(): LikedSongsCache.Cached? {
        Catalog.awaitAccounts()
        val request = LikedSongsCache.request(Catalog.source?.name ?: return null)
        val ok = readMutex.withLock {
            if (!Catalog.ensureAuthenticated()) return@withLock false
            try {
                sync(request)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e, "LikedSongsSync: stopped")
                false
            }
        }
        if (!ok || !request.current()) return null
        lastDone = request to System.currentTimeMillis()
        return LikedSongsCache.get(request)
    }

    private suspend fun sync(request: Request): Boolean {
        val cached = LikedSongsCache.get(request)?.takeIf { it.tracks.isNotEmpty() }
        if (cached != null) {
            if (cached.ageMs < LikedSongsCache.FRESH_MS) return true
            if (upToDate(request, cached)) return true
        }
        return readAll(request)
    }

    /**
     * Compares the first page with the kept list (as the Liked Songs screen does): unchanged, or
     * only new likes on top, needs nothing more. False when the whole list must be read again.
     */
    private suspend fun upToDate(request: Request, cached: LikedSongsCache.Cached): Boolean {
        val page = page(request, 0) ?: return true // no network: asked again next time
        val first = page.items.map { it.track }.filter { !it.isLocal }
        val firstIds = first.map { it.id }
        val keptIds = cached.tracks.map { it.id }
        val added = page.total - cached.total
        return when {
            added == 0 && keptIds.take(firstIds.size) == firstIds -> {
                LikedSongsCache.touch(request)
                true
            }
            added in 1..firstIds.size && keptIds.take(firstIds.size - added) == firstIds.drop(added) -> {
                LikedSongsCache.put(request, first.take(added) + cached.tracks, page.total, LikedSongsCache.addedAt(request) + addedOf(page.items))
                com.metrolist.music.playback.ForYouRecommender.likesChanged()
                true
            }
            else -> false
        }
    }

    /** Every page, one at a time; kept only when complete (the screen trusts a kept list as whole). */
    private suspend fun readAll(request: Request): Boolean {
        val tracks = ArrayList<SpotifyTrack>()
        val added = HashMap<String, Long>()
        var offset = 0
        var total = 0
        do {
            // The main account changed meanwhile: this list is not its.
            if (Catalog.source?.name != request.account || !request.current()) return false
            val page = page(request, offset) ?: return false
            total = page.total
            tracks += page.items.map { it.track }.filter { !it.isLocal }
            added += addedOf(page.items)
            offset += PAGE
            if (page.items.isEmpty()) break
            if (offset < total) delay(PAGE_PAUSE_MS)
        } while (offset < total && offset < MAX_TRACKS)
        if (!request.current()) return false
        LikedSongsCache.put(request, tracks, total, LikedSongsCache.addedAt(request) + added)
        // Spotify leaves a track out of a page when it has no data for it (not available where the
        // listener is, VPN included): the account still counts it.
        Timber.i("LikedSongsSync: %d liked songs kept for %s, the account counts %d", tracks.size, request.account, total)
        com.metrolist.music.playback.ForYouRecommender.likesChanged()
        return true
    }

    private suspend fun page(request: Request, offset: Int): com.metrolist.spotify.models.SpotifyPaging<SpotifySavedTrack>? {
        repeat(RETRIES) { attempt ->
            if (!request.current()) return null
            val source = com.metrolist.music.constants.MetadataSource.valueOf(request.account)
            val page = Catalog.likedSongsOf(source, limit = PAGE, offset = offset).getOrNull()
            if (!request.current()) return null
            if (page != null) return page
            delay(2_000L shl attempt)
        }
        return null
    }

    private fun addedOf(items: List<SpotifySavedTrack>): Map<String, Long> =
        items.mapNotNull { saved ->
            com.metrolist.music.portrait.PortraitBuilder.parseTime(saved.addedAt)?.let { saved.track.id to it }
        }.toMap()
}
