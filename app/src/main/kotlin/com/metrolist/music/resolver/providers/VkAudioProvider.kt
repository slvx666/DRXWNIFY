/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.resolver.providers

import com.metrolist.music.resolver.AudioProvider
import com.metrolist.music.resolver.AudioProviderId
import com.metrolist.music.resolver.AudioQuery
import com.metrolist.music.resolver.AudioStream
import com.metrolist.music.resolver.ProviderMatch
import com.metrolist.music.playback.datasource.CdnHosts
import com.metrolist.music.playback.datasource.HlsConcatDataSource
import com.metrolist.music.playback.datasource.HlsPlaylist
import com.metrolist.spotify.SpotifyMapper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.async
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.withLock
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import timber.log.Timber
import java.util.concurrent.TimeUnit

/**
 * VK Music: strong coverage of Russian-language music and part of the underground scene, 320 kbps MP3
 * for most licensed tracks. Limitations: needs the user's VK login (the audio API is not public), and
 * some tracks are region- or rights-restricted (they come back without a URL and are skipped).
 */
class VkAudioProvider(
    private val token: () -> String?,
    /** Asked before a track is streamed (by its id); false = the shared account's daily tracks are used up. */
    private val allowTrack: (String) -> Boolean = { true },
    /** Whether streaming is possible today at all; when not, VK stays out of the race. */
    private val hasTracksLeft: () -> Boolean = { true },
    private val userId: () -> String? = { null },
) : AudioProvider {
    override val id = AudioProviderId.VK
    override val searchTimeoutMs = 15_000L

    private val http = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(14, TimeUnit.SECONDS)
        .callTimeout(15, TimeUnit.SECONDS)
        .dns(com.metrolist.music.utils.FallbackDns)
        .build()

    /** The track's address when it is about to play: VK answers it in well under a second, a minute of silence is not worth it. */
    private val quickHttp = http.newBuilder()
        .readTimeout(7, TimeUnit.SECONDS)
        .callTimeout(8, TimeUnit.SECONDS)
        .build()

    // Out of the race once the shared account's tracks for today are used up: VK still "found"
    // every track, then couldn't stream it, and the whole search ran again without it.
    override fun isReady(): Boolean = hasToken() && hasTracksLeft() && !VkTokenHealth.isRevoked(token())

    /** Signed in (or the shared account offered): browsing, albums and the library work regardless of the day's tracks. */
    private fun hasToken(): Boolean = !token().isNullOrBlank()

    private class VkApiException(val code: Int, message: String) : Exception(message)

    /**
     * After VK's "Flood control" (error 9) on search, searching pauses: it was asked again for every
     * track, every one failed in 50 ms, and the limit only dragged on. Playing VK tracks already
     * found, albums and the rest keep working meanwhile.
     */
    @Volatile
    private var searchPausedUntil = 0L

    @Volatile
    private var searchBackoffMs = 0L

    private fun searchFlooded() {
        searchBackoffMs = if (searchBackoffMs == 0L) FLOOD_PAUSE_FIRST_MS else (searchBackoffMs * 2).coerceAtMost(FLOOD_PAUSE_MAX_MS)
        searchPausedUntil = System.currentTimeMillis() + searchBackoffMs
        com.metrolist.music.resolver.SourceTrouble.vkSearchPausedUntil = searchPausedUntil
        com.metrolist.music.resolver.AudioDiagnostics.warn("VK search paused for ${searchBackoffMs / 60_000} min after flood control")
    }

    private fun checkSearchPause() {
        val left = searchPausedUntil - System.currentTimeMillis()
        if (left > 0) throw VkApiException(FLOOD_CONTROL, "VK search paused (flood control), ${left / 60_000 + 1} min left")
    }

    // VK allows ~3 API calls per second per token; queues resolve many tracks at once.
    private val throttle = kotlinx.coroutines.sync.Mutex()
    private var lastCallAtMs = 0L

    /** Calls for what the user waits on (a track to play, a page on screen) waiting for their turn. */
    private val foregroundWaiting = java.util.concurrent.atomic.AtomicInteger(0)

    /**
     * Background work (a library read, a transfer, a playlist being written) goes after everything
     * the user waits on: it shares VK's per-account limit with playback, and a long transfer must
     * never hold up the next track.
     */
    private suspend fun <T> background(block: () -> T): T {
        while (foregroundWaiting.get() > 0) kotlinx.coroutines.delay(150)
        return throttled(block)
    }

    private suspend fun <T> throttled(block: () -> T): T {
        foregroundWaiting.incrementAndGet()
        try {
            throttle.withLock {
                val wait = lastCallAtMs + MIN_CALL_SPACING_MS - System.currentTimeMillis()
                if (wait > 0) kotlinx.coroutines.delay(wait)
                lastCallAtMs = System.currentTimeMillis()
            }
        } finally {
            foregroundWaiting.decrementAndGet()
        }
        return try {
            runInterruptible(Dispatchers.IO) { block() }
        } catch (e: VkApiException) {
            if (e.code != TOO_MANY_REQUESTS) throw e
            kotlinx.coroutines.delay(1_000)
            runInterruptible(Dispatchers.IO) { block() }
        }
    }

    private fun call(method: String, params: Map<String, String>, client: OkHttpClient = http): JSONObject? {
        val accessToken = token()?.takeIf { it.isNotBlank() } ?: return null
        val body = FormBody.Builder().apply {
            params.forEach { (k, v) -> add(k, v) }
            add("access_token", accessToken)
            add("v", API_VERSION)
        }.build()
        val request = Request.Builder()
            .url("https://api.vk.com/method/$method")
            .header("User-Agent", CLIENT_USER_AGENT)
            .post(body)
            .build()
        Timber.tag("VkAuth").i("%s → sending %s", method, params)
        client.newCall(request).execute().use { response ->
            val text = response.body?.string()
            Timber.tag("VkAuth").i("%s → HTTP %d in %dms: %s", method, response.code, response.receivedResponseAtMillis - response.sentRequestAtMillis, text?.take(600))
            if (!response.isSuccessful) return null
            val root = JSONObject(text ?: return null)
            root.optJSONObject("error")?.let { err ->
                val code = err.optInt("error_code")
                if (code == FLOOD_CONTROL && method == "audio.search") searchFlooded()
                if (code == AUTH_FAILED) VkTokenHealth.revoked(accessToken, err.optString("error_msg"))
                throw VkApiException(code, "VK error $code: ${err.optString("error_msg")}")
            }
            if (method == "audio.search") searchBackoffMs = 0L
            return root
        }
    }

    private data class VkAudio(
        val fullId: String,
        val title: String,
        val artist: String,
        val durationSec: Int,
        val url: String?,
        val thumb: String?,
        val artists: List<VkArtistRef> = emptyList(),
        val album: VkAlbumRef? = null,
        /** Unix seconds; in the user's own list, when the track was added to it (0 = unknown). */
        val date: Long = 0L,
    ) {
        fun toTrack() = VkTrack(
            fullId, title,
            artists.ifEmpty { artist.takeIf(String::isNotBlank)?.let { listOf(VkArtistRef(null, it)) }.orEmpty() },
            durationSec, thumb ?: album?.cover, album, date,
        )
    }

    private fun JSONObject.optionalText(key: String): String? =
        optString(key).trim().takeUnless { it.isEmpty() || it.equals("null", ignoreCase = true) }

    private fun parse(o: JSONObject): VkAudio? {
        val id = o.optLong("id", 0L).takeIf { it != 0L } ?: return null
        val owner = o.optLong("owner_id", 0L).takeIf { it != 0L } ?: return null
        val accessKey = o.optionalText("access_key")
        val subtitle = o.optionalText("subtitle")
        val rawTitle = o.optString("title").trim()
        val mainArtists = o.optJSONArray("main_artists")?.let { arr ->
            (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.optionalText("name") }
        }.orEmpty()
        // Official releases name their artists (with VK's artist ids) and their album; an upload
        // by a user has neither, only the "artist" text.
        val artistRefs = listOf("main_artists", "featured_artists").flatMap { key ->
            o.optJSONArray(key)?.let { arr ->
                (0 until arr.length()).mapNotNull { i ->
                    val a = arr.optJSONObject(i) ?: return@mapNotNull null
                    val name = a.optionalText("name") ?: return@mapNotNull null
                    VkArtistRef(a.optionalText("id")?.takeUnless { it == "0" }, name)
                }
            }.orEmpty()
        }.distinctBy { it.name.lowercase() }
        val rawArtist = o.optString("artist").trim().takeUnless {
            it.isBlank() || it.equals("null", true) || it.equals("unknown artist", true) ||
                it.equals("неизвестный исполнитель", true)
        }.orEmpty()
        val fromTitle = if (artistRefs.isEmpty() && rawArtist.isEmpty()) {
            rawTitle.split(Regex("""\s+[–—-]\s+""")).takeIf { it.size == 2 && it.none(String::isBlank) }
        } else null
        val title = (fromTitle?.get(1) ?: rawTitle).let { t ->
            if (subtitle != null && !t.contains(subtitle, true)) "$t ($subtitle)" else t
        }
        val albumObj = o.optJSONObject("album")
        val albumRef = albumObj?.let { a ->
            val albumOwner = a.optLong("owner_id", 0L)
            val albumId = a.optLong("id", 0L)
            if (albumOwner == 0L || albumId == 0L) return@let null
            val thumb = a.optJSONObject("thumb")
            VkAlbumRef(
                ownerId = albumOwner,
                id = albumId,
                accessKey = a.optionalText("access_key"),
                title = a.optString("title"),
                cover = thumb?.let { t -> t.optString("photo_600").ifBlank { t.optString("photo_300") } }?.takeIf { it.isNotBlank() },
            )
        }
        return VkAudio(
            fullId = listOfNotNull("${owner}_$id", accessKey).joinToString("_"),
            title = title,
            artist = mainArtists.joinToString(", ").ifBlank { rawArtist.ifBlank { fromTitle?.first().orEmpty() } },
            durationSec = o.optInt("duration", 0),
            url = o.optionalText("url")?.let(::toMp3Url),
            thumb = albumObj?.optJSONObject("thumb")?.optString("photo_300")?.takeIf { it.isNotBlank() },
            artists = artistRefs,
            album = albumRef,
            date = o.optLong("date", 0L),
        ).also { VkTrackStore.put(it.toTrack()) }
    }

    override suspend fun searchFree(text: String, limit: Int): List<ProviderMatch> {
        if (!hasToken() || text.isBlank()) return emptyList()
        if (System.currentTimeMillis() < searchPausedUntil) return emptyList()
        // Unlike the gated search this keeps tracks that came back without a stream URL: VK leaves
        // it out of search results for many accounts and hands it over on audio.getById instead,
        // which is exactly what stream() does. Dropping them here meant "VK found nothing at all".
        val items = runCatching { fetch(text, limit.coerceIn(1, 500), requireUrl = false) }
            .onFailure {
                Timber.tag("VkAuth").w(it, "search '%s' failed", text)
                com.metrolist.music.resolver.AudioDiagnostics.warn(
                    "source search VK ✘ '$text': ${it.message ?: it.javaClass.simpleName}",
                )
            }
            .getOrDefault(emptyList())
        val now = System.currentTimeMillis()
        return items.take(limit).map { audio ->
            audio.url?.let { recentUrls[audio.fullId] = it to now }
            ProviderMatch(
                provider = id,
                trackId = audio.fullId,
                title = audio.title,
                artist = audio.artist,
                durationMs = audio.durationSec * 1000L,
                confidence = 0.0,
                thumbnailUrl = audio.thumb,
            )
        }
    }

    /**
     * Raw search results. VK leaves stream URLs out of search results for many accounts,
     * so [requireUrl] is false by default: the actual URL is fetched via audio.getById
     * when [stream] is called.
     */
    private suspend fun fetch(text: String, count: Int, requireUrl: Boolean = false): List<VkAudio> {
        // VK answers at most a few hundred per request and often fewer, so the results are paged
        // until [count] is reached or VK runs out (one page was why a search stopped at ~120).
        val raw = mutableListOf<VkAudio>()
        var offset = 0
        while (raw.size < count) {
            val pageSize = (count - raw.size).coerceAtMost(SEARCH_PAGE)
            val (page, total) = throttled {
                val root = call(
                    "audio.search",
                    mapOf(
                        "q" to text,
                        "count" to pageSize.toString(),
                        "offset" to offset.toString(),
                        "auto_complete" to "1",
                        "sort" to "2",
                    ),
                ) ?: throw IllegalStateException("VK API HTTP error")
                val response = root.optJSONObject("response")
                val arr = response?.optJSONArray("items")
                (0 until (arr?.length() ?: 0)).mapNotNull { arr?.optJSONObject(it)?.let(::parse) } to
                    (response?.optInt("count", 0) ?: 0)
            }
            raw += page
            offset += pageSize
            if (page.isEmpty() || offset >= total) break
        }
        // HLS (.m3u8) results are kept: that is how VK serves nearly every track to its official
        // client, and stream() plays them. Dropping them was why VK "found nothing at all".
        return if (requireUrl) raw.filter { it.url != null } else raw
    }

    override suspend fun search(query: AudioQuery): ProviderMatch? = uploads(query, 1).firstOrNull()

    /**
     * The uploads of the track VK has, best match first (up to [limit]). A track is uploaded many
     * times at different bitrates; a download measures them and keeps the best-sounding one.
     */
    suspend fun uploads(query: AudioQuery, limit: Int = 5): List<ProviderMatch> {
        if (!isReady()) return emptyList()
        checkSearchPause()
        val text = ProviderGate.searchText(query)
        if (text.isBlank()) return emptyList()
        // Errors (bad token, API refused) propagate so the audio search log shows the real reason.
        // VK leaves URLs out of search results for most accounts; stream() fetches them via audio.getById.
        var items = fetch(text, 30, requireUrl = false)

        fun rank(found: List<VkAudio>) = ProviderGate.ranked(
            query,
            found.map { SpotifyMapper.Candidate(it.fullId, it.title, it.artist, it.durationSec.takeIf { d -> d > 0 }, thumbnailUrl = it.thumb) },
            limit = 5,
        )

        // The best upload whose server isn't known to be out of reach: VK keeps the same track on
        // many servers, and one cut off by the network only played after a minute of retries.
        // When every upload sits on such a server the best one is still the answer — "down" is a
        // guess that lasts 10 minutes (a whole /24 at a time), and dropping the only upload of a
        // track made a downloaded album miss it as "not found anywhere"; stream() probes it.
        var ranked = rank(items)
        // A band that changed its name: its older records are uploaded under the old one, and the
        // new name finds only re-uploads of whole albums ("Electric Callboy – Cstrp" vs "Eskimo Callboy").
        if (ranked.isEmpty()) {
            for (alias in ProviderGate.artistVariants(query.primaryArtist)) {
                val again = fetch(ProviderGate.searchText(query.copy(artists = listOf(alias))), 30, requireUrl = false)
                ranked = rank(again)
                if (ranked.isNotEmpty()) {
                    items = again
                    break
                }
            }
        }
        if (ranked.isEmpty()) {
            // What VK did answer, so a "no match" can be told apart from "VK doesn't have it".
            val wantedS = query.durationMs / 1000
            val seen = items.take(3).joinToString("; ") { "${it.artist} – ${it.title} ${it.durationSec}s" }
            com.metrolist.music.resolver.AudioDiagnostics.info(
                "VK: nothing fits '$text' (${wantedS}s); first answers: ${seen.ifEmpty { "none" }}",
            )
            return emptyList()
        }
        val reachableFirst = ranked.sortedBy { c ->
            com.metrolist.music.playback.datasource.CdnHosts.likelyDown(
                com.metrolist.music.playback.datasource.CdnHosts.hostOf(items.first { it.fullId == c.id }.url),
            )
        }
        return reachableFirst.take(limit).map { chosen ->
            val audio = items.first { it.fullId == chosen.id }
            audio.url?.let { recentUrls[audio.fullId] = it to System.currentTimeMillis() }
            ProviderMatch(
                provider = id,
                trackId = audio.fullId,
                title = audio.title,
                artist = audio.artist,
                durationMs = audio.durationSec * 1000L,
                confidence = chosen.score,
                thumbnailUrl = audio.thumb,
            )
        }
    }

    // ── Albums & playlists ───────────────────────────────────────────────────────────────────────

    /** Albums and playlists matching [text] (VK's own "albums" search). */
    suspend fun searchPlaylists(text: String, count: Int = 60): List<VkPlaylist> {
        if (!hasToken() || text.isBlank()) return emptyList()
        return throttled {
            val root = call("audio.searchPlaylists", mapOf("q" to text, "count" to count.toString()))
                ?: throw IllegalStateException("VK API HTTP error")
            parsePlaylists(root.optJSONObject("response")?.optJSONArray("items"))
        }
    }

    /**
     * The account's own playlists — including every album the user added in VK itself; those
     * point at the original, which is where their tracks are read from.
     */
    suspend fun myPlaylists(): List<VkPlaylist> {
        if (!hasToken()) return emptyList()
        val owner = ownerId() ?: return emptyList()
        val all = mutableListOf<VkPlaylist>()
        var offset = 0
        while (all.size < MAX_PLAYLISTS) {
            val (page, total) = throttled {
                val root = call(
                    "audio.getPlaylists",
                    mapOf("owner_id" to owner, "count" to PLAYLIST_PAGE.toString(), "offset" to offset.toString()),
                ) ?: throw IllegalStateException("VK API HTTP error")
                val response = root.optJSONObject("response")
                parsePlaylists(response?.optJSONArray("items")) to (response?.optInt("count", 0) ?: 0)
            }
            all += page
            offset += PLAYLIST_PAGE
            if (page.isEmpty() || offset >= total) break
        }
        return all
    }

    /** The account's own tracks ("My music"), newest first. */
    suspend fun myTracks(): List<ProviderMatch> {
        if (!hasToken()) return emptyList()
        val owner = ownerId() ?: return emptyList()
        val all = mutableListOf<VkAudio>()
        var offset = 0
        while (all.size < MAX_MY_TRACKS) {
            val (page, total) = throttled {
                val root = call(
                    "audio.get",
                    mapOf("owner_id" to owner, "count" to TRACKS_PAGE.toString(), "offset" to offset.toString()),
                ) ?: throw IllegalStateException("VK API HTTP error")
                val response = root.optJSONObject("response")
                val arr = response?.optJSONArray("items")
                (0 until (arr?.length() ?: 0)).mapNotNull { arr?.optJSONObject(it)?.let(::parse) } to
                    (response?.optInt("count", 0) ?: 0)
            }
            all += page
            offset += TRACKS_PAGE
            if (page.isEmpty() || offset >= total) break
        }
        val now = System.currentTimeMillis()
        return all.distinctBy { it.fullId }.map { audio ->
            audio.url?.let { recentUrls[audio.fullId] = it to now }
            ProviderMatch(
                provider = id,
                trackId = audio.fullId,
                title = audio.title,
                artist = audio.artist,
                durationMs = audio.durationSec * 1000L,
                confidence = 0.0,
                thumbnailUrl = audio.thumb,
            )
        }
    }

    /**
     * Album or playlist, decided by its tracks: an album is one artist's — someone who is on every
     * track, as the main artist or as a guest ("feat."). Two or more different main artists and it
     * is a playlist. VK's own flags can't be trusted for this (they call collections albums).
     */
    suspend fun isAlbumByTracks(playlist: VkPlaylist): Boolean? {
        if (!hasToken()) return null
        val items = throttled {
            val params = buildMap {
                put("owner_id", playlist.ownerId.toString())
                put("album_id", playlist.id.toString())
                put("count", "100")
                playlist.accessKey?.let { put("access_key", it) }
            }
            call("audio.get", params)?.optJSONObject("response")?.optJSONArray("items")
        } ?: return null
        val perTrack = (0 until items.length()).mapNotNull { i ->
            val o = items.optJSONObject(i) ?: return@mapNotNull null
            val names = HashSet<String>()
            fun addAll(key: String) = o.optJSONArray(key)?.let { arr ->
                for (j in 0 until arr.length()) arr.optJSONObject(j)?.optString("name")?.let { names += norm(it) }
            }
            addAll("main_artists")
            addAll("featured_artists")
            o.optString("artist").split(ARTIST_SEPARATORS).forEach { names += norm(it) }
            names.filter { it.isNotBlank() }.toSet().takeIf { it.isNotEmpty() }
        }
        if (perTrack.isEmpty()) return null
        return perTrack.reduce { common, next -> common intersect next }.isNotEmpty()
    }

    private fun norm(name: String) = name.trim().lowercase()

    /** Every track of [playlist], as playable matches (a missing stream URL is fetched on play). */
    suspend fun playlistTracks(playlist: VkPlaylist): List<ProviderMatch> {
        if (!hasToken()) return emptyList()
        val items = throttled {
            val params = buildMap {
                put("owner_id", playlist.ownerId.toString())
                put("album_id", playlist.id.toString())
                put("count", MAX_PLAYLIST_TRACKS.toString())
                playlist.accessKey?.let { put("access_key", it) }
            }
            val root = call("audio.get", params) ?: throw IllegalStateException("VK API HTTP error")
            val arr = root.optJSONObject("response")?.optJSONArray("items")
            (0 until (arr?.length() ?: 0)).mapNotNull { arr?.optJSONObject(it)?.let(::parse) }
        }
        val now = System.currentTimeMillis()
        return items.distinctBy { it.fullId }.map { audio ->
            audio.url?.let { recentUrls[audio.fullId] = it to now }
            ProviderMatch(
                provider = id,
                trackId = audio.fullId,
                title = audio.title,
                artist = audio.artist,
                durationMs = audio.durationSec * 1000L,
                confidence = 0.0,
                // A track inside an album often has no cover of its own; the album's is the right one.
                thumbnailUrl = audio.thumb ?: playlist.coverUrl,
            )
        }
    }

    /**
     * Adds [playlist] to the user's VK music (what "Add to my music" does in VK). Returns the
     * address of the copy in the user's list, which is what removing it again needs.
     */
    suspend fun follow(playlist: VkPlaylist): Pair<Long, Long> {
        val me = myId() ?: 0L
        return throttled {
        val params = buildMap {
            put("owner_id", playlist.ownerId.toString())
            put("playlist_id", playlist.id.toString())
            playlist.accessKey?.let { put("access_key", it) }
        }
        val root = call("audio.followPlaylist", params) ?: throw IllegalStateException("VK API HTTP error")
        // The answer names the copy in the user's list: {playlist_id, owner_id} or a playlist object.
        val response = root.optJSONObject("response")
        val copyOwner = response?.optLong("owner_id", 0L)?.takeIf { it != 0L } ?: me
        val copyId = response?.optLong("playlist_id", 0L)?.takeIf { it != 0L }
            ?: response?.optLong("id", 0L)?.takeIf { it != 0L }
            ?: 0L
        copyOwner to copyId
        }
    }

    /**
     * Adds a track to the user's VK music ("My music"), as the "+" in VK does. [fullId] is
     * "owner_audio[_accessKey]"; returns the address (owner, id) of the added copy.
     */
    suspend fun addTrack(fullId: String): Pair<Long, Long> {
        val parts = fullId.split('_')
        require(parts.size >= 2) { "bad VK track id" }
        val me = myId() ?: 0L
        return throttled {
            val params = buildMap {
                put("owner_id", parts[0])
                put("audio_id", parts[1])
                parts.getOrNull(2)?.let { put("access_key", it) }
            }
            val root = call("audio.add", params) ?: throw IllegalStateException("VK API HTTP error")
            me to root.optLong("response", 0L)
        }
    }

    /** Removes a track from the user's VK music by the address of the user's copy. */
    suspend fun deleteTrack(ownerId: Long, audioId: Long) {
        throttled {
            call("audio.delete", mapOf("owner_id" to ownerId.toString(), "audio_id" to audioId.toString()))
                ?: throw IllegalStateException("VK API HTTP error")
        }
    }

    /** Removes the user's copy of an added album/playlist. */
    suspend fun unfollow(libraryOwnerId: Long, libraryId: Long) {
        throttled {
            call(
                "audio.deletePlaylist",
                mapOf("owner_id" to libraryOwnerId.toString(), "playlist_id" to libraryId.toString()),
            ) ?: throw IllegalStateException("VK API HTTP error")
        }
    }

    // ── The catalog side (VK as the main account) ────────────────────────────────────────────────

    private fun items(root: JSONObject?): List<VkAudio> {
        val response = root?.opt("response")
        val arr = when (response) {
            is org.json.JSONArray -> response
            is JSONObject -> response.optJSONArray("items")
            else -> null
        }
        return (0 until (arr?.length() ?: 0)).mapNotNull { arr?.optJSONObject(it)?.let(::parse) }
    }

    private fun rememberUrls(list: List<VkAudio>) {
        val now = System.currentTimeMillis()
        list.forEach { audio -> audio.url?.let { recentUrls[audio.fullId] = it to now } }
    }

    /** The user's own tracks ("My music") with their albums and artists, newest first. */
    suspend fun myTrackList(max: Int = MAX_MY_TRACKS): Pair<Int, List<VkTrack>> {
        check(hasToken()) { "VK account unavailable" }
        val owner = checkNotNull(ownerId()) { "VK account owner unavailable" }
        val all = mutableListOf<VkAudio>()
        var offset = 0
        var reportedTotal = 0
        while (all.size < max) {
            val (page, total) = background {
                val root = call("audio.get", mapOf("owner_id" to owner, "count" to TRACKS_PAGE.toString(), "offset" to offset.toString()))
                    ?: throw IllegalStateException("VK API HTTP error")
                items(root) to (root.optJSONObject("response")?.optInt("count", 0) ?: 0)
            }
            reportedTotal = maxOf(reportedTotal, total)
            all += page
            offset += TRACKS_PAGE
            if (page.isEmpty() || offset >= total) break
        }
        rememberUrls(all)
        return reportedTotal to all.distinctBy { it.fullId }.map { it.toTrack() }
    }

    /** Every track of an album or playlist, with their albums and artists. */
    suspend fun playlistTrackList(ownerId: Long, playlistId: Long, accessKey: String?): List<VkTrack> {
        if (!hasToken()) return emptyList()
        val list = throttled {
            val params = buildMap {
                put("owner_id", ownerId.toString())
                put("album_id", playlistId.toString())
                put("count", MAX_PLAYLIST_TRACKS.toString())
                accessKey?.let { put("access_key", it) }
            }
            items(call("audio.get", params) ?: throw IllegalStateException("VK API HTTP error"))
        }
        rememberUrls(list)
        return list.distinctBy { it.fullId }.map { it.toTrack() }
    }

    /** One album or playlist by its address. */
    suspend fun playlistById(ownerId: Long, playlistId: Long, accessKey: String?): VkPlaylist? {
        if (!hasToken()) return null
        return throttled {
            val params = buildMap {
                put("owner_id", ownerId.toString())
                put("playlist_id", playlistId.toString())
                accessKey?.let { put("access_key", it) }
            }
            val response = call("audio.getPlaylistById", params)?.optJSONObject("response") ?: return@throttled null
            parsePlaylists(org.json.JSONArray().put(response)).firstOrNull()
        }
    }

    /** Tracks by their full ids ("owner_audio[_key]"), with their albums and artists. */
    suspend fun tracksById(fullIds: List<String>): List<VkTrack> {
        if (!hasToken() || fullIds.isEmpty()) return emptyList()
        return fullIds.chunked(100).flatMap { chunk ->
            val list = throttled {
                items(call("audio.getById", mapOf("audios" to chunk.joinToString(","))))
            }
            rememberUrls(list)
            list.map { it.toTrack() }
        }
    }

    /** An artist's card: name and photo. */
    suspend fun artist(artistId: String): VkArtist? {
        if (!hasToken()) return null
        return throttled {
            val r = call("audio.getArtistById", mapOf("artist_id" to artistId))?.optJSONObject("response") ?: return@throttled null
            val name = r.optString("name").takeIf { it.isNotBlank() } ?: return@throttled null
            VkArtist(artistId, name, photoOf(r))
        }
    }

    /** The biggest photo up to ~1000 px from VK's photo lists (several shapes exist). */
    private fun photoOf(o: JSONObject): String? {
        val arrays = listOfNotNull(o.optJSONArray("photo"), o.optJSONArray("photos")?.optJSONObject(0)?.optJSONArray("photo"))
        for (arr in arrays) {
            val sizes = (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
                .mapNotNull { s -> s.optString("url").takeIf { it.isNotBlank() }?.let { it to s.optInt("width", 0) } }
            sizes.filter { it.second <= 1000 }.maxByOrNull { it.second }?.first?.let { return it }
            sizes.firstOrNull()?.first?.let { return it }
        }
        return o.optJSONObject("photo")?.let { p -> p.optString("photo_600").ifBlank { p.optString("photo_300") } }?.takeIf { it.isNotBlank() }
    }

    /** An artist's tracks, the popular ones first. */
    suspend fun artistTracks(artistId: String, count: Int = 50): List<VkTrack> {
        if (!hasToken()) return emptyList()
        val list = throttled {
            items(call("audio.getAudiosByArtist", mapOf("artist_id" to artistId, "count" to count.toString())))
        }
        rememberUrls(list)
        return list.distinctBy { it.fullId }.map { it.toTrack() }
    }

    /** An artist's albums, singles and EPs. */
    suspend fun artistAlbums(artistId: String, count: Int = 100): List<VkPlaylist> {
        if (!hasToken()) return emptyList()
        return throttled {
            parsePlaylists(call("audio.getAlbumsByArtist", mapOf("artist_id" to artistId, "count" to count.toString()))?.optJSONObject("response")?.optJSONArray("items"))
        }
    }

    /** VK's own recommendations for the user (what its "For you" plays). */
    suspend fun recommendations(count: Int = 100): List<VkTrack> {
        if (!hasToken()) return emptyList()
        val list = background {
            items(call("audio.getRecommendations", mapOf("count" to count.toString(), "shuffle" to "0")))
        }
        rememberUrls(list)
        return list.distinctBy { it.fullId }.map { it.toTrack() }
    }

    /** VK's track search, as catalog tracks (VK's search has a strict limit: never for bulk work). */
    suspend fun searchTracks(text: String, count: Int): List<VkTrack> {
        if (!hasToken() || text.isBlank()) return emptyList()
        checkSearchPause()
        val list = fetch(text, count.coerceIn(1, 200), requireUrl = false)
        rememberUrls(list)
        return list.map { it.toTrack() }
    }

    /** A new playlist in the user's VK music; null when VK refuses. */
    suspend fun createPlaylist(title: String, description: String = ""): VkPlaylist? {
        val owner = ownerId() ?: return null
        return background {
            val response = call("audio.createPlaylist", mapOf("owner_id" to owner, "title" to title, "description" to description))
                ?.optJSONObject("response") ?: return@background null
            parsePlaylists(org.json.JSONArray().put(response)).firstOrNull()
        }
    }

    /** Puts tracks ("owner_audio" ids) at the end of one of the user's playlists. */
    suspend fun addToPlaylist(ownerId: Long, playlistId: Long, audioIds: List<String>) {
        if (audioIds.isEmpty()) return
        background {
            call(
                "audio.addToPlaylist",
                mapOf("owner_id" to ownerId.toString(), "playlist_id" to playlistId.toString(), "audio_ids" to audioIds.joinToString(",")),
            ) ?: throw IllegalStateException("VK API HTTP error")
        }
    }

    /** The signed-in user's VK id, or null when unknown. */
    suspend fun myId(): Long? = ownerId()?.toLongOrNull()

    private suspend fun ownerId(): String? {
        val currentToken = token()?.takeIf { it.isNotBlank() } ?: return null
        val owner = userId()?.toLongOrNull()?.takeIf { it > 0 }
            ?: lookupOwnerId(currentToken)
        return owner?.takeIf { token() == currentToken }?.toString()
    }

    private fun parsePlaylists(arr: org.json.JSONArray?): List<VkPlaylist> =
        (0 until (arr?.length() ?: 0)).mapNotNull { index ->
            val o = arr?.optJSONObject(index) ?: return@mapNotNull null
            // An album added to "my music" is a reference: its tracks live in the original.
            val original = o.optJSONObject("original")
            val ownerId = original?.optLong("owner_id", 0L)?.takeIf { it != 0L } ?: o.optLong("owner_id", 0L)
            val playlistId = original?.optLong("playlist_id", 0L)?.takeIf { it != 0L } ?: o.optLong("id", 0L)
            if (ownerId == 0L || playlistId == 0L) return@mapNotNull null
            val accessKey = (original?.optString("access_key") ?: o.optString("access_key")).takeIf { !it.isNullOrBlank() }
            val artists = o.optJSONArray("main_artists")?.let { a ->
                (0 until a.length()).mapNotNull { a.optJSONObject(it)?.optString("name")?.takeIf { n -> n.isNotBlank() } }
            }.orEmpty()
            val cover = o.optJSONObject("photo")?.optString("photo_600")?.takeIf { it.isNotBlank() }
                ?: o.optJSONObject("photo")?.optString("photo_300")?.takeIf { it.isNotBlank() }
                ?: o.optJSONArray("thumbs")?.optJSONObject(0)?.let { t ->
                    t.optString("photo_600").ifBlank { t.optString("photo_300") }
                }?.takeIf { it.isNotBlank() }
            VkPlaylist(
                ownerId = ownerId,
                id = playlistId,
                accessKey = accessKey,
                title = o.optString("title"),
                artist = artists.joinToString(", "),
                count = o.optInt("count", 0),
                coverUrl = cover,
                year = o.optInt("year", 0).takeIf { it > 0 },
                isAlbum = isAlbum(o, ownerId, artists),
                libraryOwnerId = if (original != null) o.optLong("owner_id", 0L).takeIf { it != 0L } else null,
                libraryId = if (original != null) o.optLong("id", 0L).takeIf { it != 0L } else null,
            )
        }
            // VK repeats an album in its results now and then; one entry per album (a repeat also
            // crashed the list, whose rows are keyed by album).
            .distinctBy { it.key }

    /**
     * Album or playlist. VK marks albums with `album_type` (or `type` 1). A reference in the
     * user's list may lack both, so the owner decides: releases belong to VK's music catalog (a
     * negative, community owner) and carry artists and a year; playlists — the user's own or anyone
     * else's — are owned by people. An editorial VK playlist has a community owner but no year.
     */
    private fun isAlbum(o: JSONObject, ownerId: Long, artists: List<String>): Boolean {
        // Made by a person (the user or anyone else): a playlist, whatever else the answer says.
        if (ownerId > 0) return false
        val albumType = o.optString("album_type")
        if (albumType.isNotBlank() && !albumType.equals("playlist", ignoreCase = true)) return true
        if (o.optInt("type", 0) == 1) return true
        return artists.isNotEmpty() && o.optInt("year", 0) > 0
    }

    private val recentUrls = java.util.concurrent.ConcurrentHashMap<String, Pair<String, Long>>()

    /**
     * The upload's real average bitrate, kbps, from its size — nothing of the audio is downloaded:
     * an MP3 address is asked only for its length; VK's HLS is a list of encrypted pieces, each
     * asked only for its length, summed and set against the pieces' durations (less the MPEG-TS
     * packaging, ~8 %: 336 by size against 322 measured in the file). Null when VK doesn't state the sizes. A guess from the start of a stream
     * said 255 kbps for uploads whose files turned out 128.
     */
    suspend fun exactKbps(match: ProviderMatch): Int? = runCatching {
        val url = recentUrls[match.trackId]?.takeIf { System.currentTimeMillis() - it.second < URL_TTL_MS }?.first
            ?: throttled {
                call("audio.getById", mapOf("audios" to match.trackId), quickHttp)
                    ?.optJSONArray("response")?.optJSONObject(0)?.let(::parse)?.url
            }?.also { recentUrls[match.trackId] = it to System.currentTimeMillis() }
            ?: return null
        fun lengthOf(u: String): Long? = quickHttp.newCall(
            Request.Builder().url(u).head().header("User-Agent", CLIENT_USER_AGENT).build(),
        ).execute().use { r -> if (r.isSuccessful) r.header("Content-Length")?.toLongOrNull()?.takeIf { it > 0 } else null }
        if (!url.contains(".m3u8")) {
            val seconds = (match.durationMs ?: return null) / 1000.0
            val length = runInterruptible(Dispatchers.IO) { lengthOf(url) } ?: return null
            return (length * 8 / seconds / 1000).toInt()
        }
        val text = runInterruptible(Dispatchers.IO) {
            quickHttp.newCall(Request.Builder().url(url).header("User-Agent", CLIENT_USER_AGENT).build()).execute()
                .use { r -> if (r.isSuccessful) r.body?.string() else null }
        } ?: return null
        val playlist = HlsPlaylist.parse(url, text, allowAes128 = true) ?: return null
        val seconds = playlist.durations.sum().takeIf { it > 0 } ?: return null
        if (playlist.segments.isEmpty()) return null
        val sizes = kotlinx.coroutines.coroutineScope {
            playlist.segments.chunked((playlist.segments.size + 5) / 6).map { part ->
                async(Dispatchers.IO) { part.map { u -> runCatching { lengthOf(u) }.getOrNull() } }
            }.awaitAll().flatten()
        }
        if (sizes.any { it == null }) return null
        val total = sizes.sumOf { it!! }
        (total * 8 * TS_PAYLOAD_SHARE / seconds / 1000).toInt()
    }.onFailure { Timber.tag("AudioRace").d("vk size ✘ %s: %s", match.trackId, it.message) }.getOrNull()

    override suspend fun stream(query: AudioQuery, match: ProviderMatch): AudioStream? {
        if (!allowTrack(match.trackId)) {
            Timber.tag("AudioRace").i("vk: the shared account's tracks for today are used up")
            return null
        }
        val now = System.currentTimeMillis()
        suspend fun fetchUrl(): String? = runCatching {
            throttled {
                val root = call("audio.getById", mapOf("audios" to match.trackId), quickHttp)
                val arr = root?.optJSONArray("response")
                arr?.optJSONObject(0)?.let(::parse)?.url
            }
        }.onFailure {
            Timber.tag("AudioRace").d("vk stream ✘ %s: %s", match.trackId, it.message)
            throw it
        }
            .getOrNull()
            ?.also { recentUrls[match.trackId] = it to now }
        val cached = recentUrls[match.trackId]?.takeIf { now - it.second < URL_TTL_MS }?.first
        var url = cached ?: fetchUrl() ?: return null
        // Asked of the stream itself before a track is played or downloaded from it: a server out of
        // reach is found out in seconds, an upload VK deleted (its address answers 404) is not used.
        suspend fun check(u: String) = runInterruptible(Dispatchers.IO) { CdnHosts.check(u) }
        var verdict = check(url)
        if (verdict == CdnHosts.Check.GONE && cached != null) {
            // The address from the search may be the stale one: VK's own answer for the track decides.
            recentUrls.remove(match.trackId)
            url = fetchUrl() ?: return null
            verdict = check(url)
        }
        when (verdict) {
            CdnHosts.Check.OK -> Unit
            CdnHosts.Check.UNREACHABLE -> {
                com.metrolist.music.resolver.AudioDiagnostics.warn(
                    "VK upload ${match.trackId} is on ${CdnHosts.hostOf(url)}, which can't be reached",
                )
                return null
            }
            CdnHosts.Check.GONE -> {
                recentUrls.remove(match.trackId)
                com.metrolist.music.resolver.AudioDiagnostics.warn("VK upload ${match.trackId} is gone from VK's servers (404)")
                return null
            }
        }
        return AudioStream(
            // VK's HLS is AES-128 encrypted MPEG-TS: fetched whole, decrypted and demuxed to plain MP3.
            uri = if (url.contains(".m3u8")) HlsConcatDataSource.wrap(url, whole = true) else url,
            mimeType = "audio/mpeg",
            codecs = "mp3",
            // Not assumed: VK doesn't say it. Measured from the audio once it is assembled
            // (MeasuredAudio); until then it is unknown.
            bitrate = 0,
            sampleRate = null,
            expiresAtMs = now + URL_TTL_MS,
        )
    }

    companion object {
        private val ownerHttp by lazy {
            OkHttpClient.Builder()
                .callTimeout(5, TimeUnit.SECONDS)
                .dns(com.metrolist.music.utils.FallbackDns)
                .build()
        }

        // Keep profile responses out of diagnostics and avoid changing token health during login.
        suspend fun lookupOwnerId(token: String): Long? = runInterruptible(Dispatchers.IO) {
            if (token.isBlank()) return@runInterruptible null
            runCatching {
                val body = FormBody.Builder()
                    .add("access_token", token)
                    .add("v", API_VERSION)
                    .build()
                val request = Request.Builder()
                    .url("https://api.vk.com/method/users.get")
                    .header("User-Agent", CLIENT_USER_AGENT)
                    .post(body)
                    .build()
                ownerHttp.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@use null
                    JSONObject(response.body?.string() ?: return@use null)
                        .optJSONArray("response")?.optJSONObject(0)
                        ?.optLong("id", 0L)?.takeIf { it > 0 }
                }
            }.getOrNull()
        }

        /**
         * Asks VK for one track with [token], so "VK finds nothing" stops being a guess.
         *
         * The usual cause is the token itself: VK only serves the audio API to the Kate Mobile
         * client, and only to a token from the login+password flow — the one taken from VK's own
         * web page (implicit grant) can read the profile but is refused by audio.* with error 15.
         */
        suspend fun checkAudioAccess(token: String): VkAudioAccess = withContext(Dispatchers.IO) {
            if (token.isBlank()) return@withContext VkAudioAccess.NoToken
            val http = OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.SECONDS)
                .dns(com.metrolist.music.utils.FallbackDns)
                .build()
            val body = FormBody.Builder()
                .add("q", "test")
                .add("count", "1")
                .add("access_token", token)
                .add("v", API_VERSION)
                .build()
            val request = Request.Builder()
                .url("https://api.vk.com/method/audio.search")
                .header("User-Agent", CLIENT_USER_AGENT)
                .post(body)
                .build()
            runCatching {
                http.newCall(request).execute().use { response ->
                    val text = response.body?.string().orEmpty()
                    if (!response.isSuccessful && text.isBlank()) {
                        return@use VkAudioAccess.Failed(null, "HTTP ${response.code}")
                    }
                    val root = JSONObject(text)
                    root.optJSONObject("error")?.let { err ->
                        return@use VkAudioAccess.Failed(
                            err.optInt("error_code"),
                            err.optString("error_msg").ifBlank { "unknown error" },
                        )
                    }
                    VkAudioAccess.Ok(root.optJSONObject("response")?.optInt("count", 0) ?: 0)
                }
            }.getOrElse { VkAudioAccess.Failed(null, it.message ?: it.javaClass.simpleName) }
                .also { Timber.tag("VkAuth").i("audio access check: %s", it) }
        }

        /** The API version the official Android client speaks; its token and its version go together. */
        const val API_VERSION = "5.116"

        /**
         * VK's official Android client. Kate Mobile no longer gets a music token (VK hands its
         * "refreshed" token back unchanged, and every audio method answers error 3); a token issued
         * to the official client is served the audio API directly, with no extra exchange.
         */
        const val OAUTH_CLIENT_ID = "2274003"
        const val OAUTH_REDIRECT = "https://oauth.vk.com/blank.html"
        const val OAUTH_URL = "https://oauth.vk.com/authorize?client_id=$OAUTH_CLIENT_ID" +
            "&display=mobile&redirect_uri=$OAUTH_REDIRECT&scope=all&response_type=token&v=$API_VERSION"

        /** Requests must look like the client the token belongs to, or VK refuses them. */
        const val CLIENT_USER_AGENT =
            "VKAndroidApp/5.52-4543 (Android 5.1.1; SDK 22; x86_64; unknown Android SDK built for x86_64; en; 320x240)"

        private const val URL_TTL_MS = 60 * 60 * 1000L
        private const val SEARCH_PAGE = 200

        private val ARTIST_SEPARATORS = Regex(""",|&| feat\.? | ft\.? | x """, RegexOption.IGNORE_CASE)
        private const val PLAYLIST_PAGE = 100
        private const val MAX_PLAYLISTS = 1000
        private const val MAX_PLAYLIST_TRACKS = 1000
        private const val TRACKS_PAGE = 500
        private const val MAX_MY_TRACKS = 5000
        private const val MIN_CALL_SPACING_MS = 350L
        private const val TOO_MANY_REQUESTS = 6

        /** Share of an audio MPEG-TS stream that is the audio itself (the rest is packet headers). */
        private const val TS_PAYLOAD_SHARE = 0.92

        /** "User authorization failed": the token was revoked (password changed, sessions ended). */
        private const val AUTH_FAILED = 5
        private const val FLOOD_CONTROL = 9
        private const val FLOOD_PAUSE_FIRST_MS = 10 * 60_000L
        private const val FLOOD_PAUSE_MAX_MS = 2 * 60 * 60_000L

        private val M3U8_TO_MP3 = Regex("/[0-9a-f]+(/audios)?/([0-9a-f]+)/index\\.m3u8")

        /** VK hands out HLS playlists for most tracks; the same file exists as a plain MP3 next to it. */
        fun toMp3Url(url: String): String =
            if (url.contains("index.m3u8")) M3U8_TO_MP3.replace(url) { m -> "${m.groupValues[1]}/${m.groupValues[2]}.mp3" } else url
    }
}

/** Outcome of [VkAudioProvider.checkAudioAccess]. */
sealed interface VkAudioAccess {
    /** VK answered; [total] is how many tracks it says it has for the test query. */
    data class Ok(val total: Int) : VkAudioAccess
    data class Failed(val code: Int?, val message: String) : VkAudioAccess
    data object NoToken : VkAudioAccess
}

/** A VK album or playlist; [ownerId]/[id]/[accessKey] address its tracks. */
/** A track's artist as VK names it; [id] only for an artist VK has a page for. */
data class VkArtistRef(val id: String?, val name: String)

/** The album a track belongs to (official releases only). */
data class VkAlbumRef(val ownerId: Long, val id: Long, val accessKey: String?, val title: String, val cover: String?)

/** A VK track with what the catalog needs: its artists and album, when VK knows them. */
data class VkTrack(
    /** "owner_audio[_accessKey]". */
    val fullId: String,
    val title: String,
    val artists: List<VkArtistRef>,
    val durationSec: Int,
    val thumb: String?,
    val album: VkAlbumRef?,
    /** Unix seconds: in "My music", when it was added there (VK's own stats are closed; the wrap-up counts these). */
    val addedAt: Long = 0L,
) {
    /** "owner_audio", the same track whatever access key came with it. */
    val baseId: String get() = fullId.split('_').take(2).joinToString("_")
}

data class VkArtist(val id: String, val name: String, val photo: String?)

/**
 * Every VK track seen this session (search, library, albums), by id: "go to album / artist" for a
 * track on screen or in the player needs no second request.
 */
object VkTrackStore {
    private val byId = java.util.concurrent.ConcurrentHashMap<String, VkTrack>()

    fun put(track: VkTrack) {
        if (byId.size > 20_000) byId.clear()
        byId[track.baseId] = track
    }

    fun get(fullId: String): VkTrack? = byId[fullId.split('_').take(2).joinToString("_")]
}

data class VkPlaylist(
    val ownerId: Long,
    val id: Long,
    val accessKey: String?,
    val title: String,
    val artist: String,
    val count: Int,
    val coverUrl: String?,
    val year: Int?,
    val isAlbum: Boolean,
    /** Where this album sits in the user's own list when it was added there (its copy, not the original). */
    val libraryOwnerId: Long? = null,
    val libraryId: Long? = null,
) {
    /** Stable key used in navigation and caches. */
    val key: String get() = "${ownerId}_$id"
}

/**
 * VK tokens VK has refused ("User authorization failed", error 5). Such a token never works again:
 * VK leaves the race at once instead of failing every search (each such miss counted as "VK didn't
 * answer", so tracks were searched over and over), and the user is told once to sign in again.
 * A new login is a new token, so it is ready again by itself.
 */
object VkTokenHealth {
    private val revokedTokens = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** Set when the user's own login stopped working (the app shows "sign in to VK again"). */
    val ownLoginRevoked = kotlinx.coroutines.flow.MutableStateFlow(false)

    /** Says whether [token] belongs to the user (vs the shared demo account). */
    @Volatile
    var isOwnToken: (String) -> Boolean = { false }

    /** Called once when the user's own login is found revoked. */
    @Volatile
    var onOwnLoginRevoked: () -> Unit = {}

    fun isRevoked(token: String?): Boolean = token != null && token in revokedTokens

    fun revoked(token: String, message: String) {
        if (!revokedTokens.add(token)) return
        val own = isOwnToken(token)
        com.metrolist.music.resolver.AudioDiagnostics.warn(
            if (own) "VK: your login no longer works ($message) — VK is left out until you sign in to VK again (Settings → Integrations → VK)"
            else "VK: the shared demo account was refused ($message) — VK is left out; sign in with your own VK",
        )
        if (own) {
            ownLoginRevoked.value = true
            onOwnLoginRevoked()
        }
    }
}

