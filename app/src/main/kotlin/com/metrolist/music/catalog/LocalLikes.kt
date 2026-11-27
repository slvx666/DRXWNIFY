/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.catalog

import android.content.Context
import android.content.SharedPreferences
import com.metrolist.music.constants.MetadataSource
import com.metrolist.music.db.MusicDatabase
import com.metrolist.music.db.entities.Song
import com.metrolist.music.resolver.AudioFallbackEngine
import com.metrolist.music.resolver.AudioProviderId
import com.metrolist.music.resolver.AudioQuery
import com.metrolist.music.resolver.FallbackIds
import com.metrolist.music.resolver.ParallelAudioResolver
import com.metrolist.music.resolver.ProviderMatch
import com.metrolist.music.resolver.SourceSearch
import com.metrolist.spotify.models.SpotifyTrack
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber

/**
 * Likes kept in the app alone (a VK, SoundCloud or Soulseek track, a YouTube video with no catalog
 * track behind it) are looked up once in the main account's catalog. Found: the account's version is
 * liked there and stands for the song in Liked Songs, the local copy stays under "Local" (its twin
 * remembered here; it plays when it sounds better). Not found: remembered too, looked up again after
 * [RETRY_MS] or under another main account (asked for on 2026-11-27).
 *
 * Not onto VK as the main account: its search limit is shared with playback. Nothing is carried
 * between the accounts themselves: a Spotify like is not put on Yandex Music, nor the other way round.
 */
object LocalLikes {
    private const val PREFS = "local_likes"

    /** First pass after start: the home page and the first track come first. */
    private const val START_DELAY_MS = 45_000L

    /** Between two lookups: a few dozen likes take a minute, not a burst of searches. */
    private const val PAUSE_MS = 1_500L

    /** A track the catalog didn't have is looked up again after this long (it may have come out since). */
    private const val RETRY_MS = 30L * 24 * 60 * 60 * 1000

    /** Searches that got no answer in a row before a pass gives up for now (no network, 429). */
    private const val MAX_UNANSWERED = 3

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val passMutex = Mutex()

    private var prefs: SharedPreferences? = null

    @Volatile private var database: MusicDatabase? = null

    @Volatile private var passJob: Job? = null

    private val _twins = MutableStateFlow<Map<String, String>>(emptyMap())

    /** Local song id → the main account's track it was found as, for the main account linked now. */
    val twins: StateFlow<Map<String, String>> = _twins

    @Volatile private var loadedFor: String? = null

    fun init(context: Context, db: MusicDatabase) {
        prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        database = db
        scope.launch {
            Catalog.awaitAccounts()
            load()
            schedulePass(START_DELAY_MS)
        }
    }

    /** The main account's twin of the local song [songId], or null (none found, or not looked up yet). */
    fun twinOf(songId: String): String? = _twins.value[songId]

    /** The local songs whose twin is [catalogId]. */
    fun localCopiesOf(catalogId: String): List<String> = _twins.value.filterValues { it == catalogId }.keys.toList()

    /** Another main account: its own twins, and a pass for it. */
    fun mainChanged() {
        load()
        schedulePass(10_000L)
    }

    /**
     * A local track just liked: looked up at once (once; a known twin is liked again on the account).
     * [song] is the row as it is now.
     */
    fun onLiked(song: Song) {
        if (!isCandidate(song.id, hasCatalogMatch = false)) return
        scope.launch {
            passMutex.withLock {
                val main = mainForTransfer() ?: return@withLock
                val known = record(main, song.id)
                if (known?.first?.isNotEmpty() == true) {
                    Catalog.saveTrack(known.first).onSuccess { likedOnAccount(known.first, song) }
                    return@withLock
                }
                tryOne(main, song)
            }
        }
    }

    private fun mainForTransfer(): MetadataSource? = Catalog.source?.takeIf { it != MetadataSource.VK }

    @Synchronized
    private fun load() {
        val account = Catalog.source?.name
        loadedFor = account
        if (account == null) {
            _twins.value = emptyMap()
            return
        }
        val prefix = "$account|"
        _twins.value = prefs?.all.orEmpty().mapNotNull { (key, value) ->
            if (!key.startsWith(prefix)) return@mapNotNull null
            val twin = (value as? String)?.substringBefore('|')?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            key.removePrefix(prefix) to twin
        }.toMap()
    }

    /** (twin or "" when not found, when) for [songId] under [main], or null when never looked up. */
    private fun record(main: MetadataSource, songId: String): Pair<String, Long>? {
        val raw = prefs?.getString("${main.name}|$songId", null) ?: return null
        return raw.substringBefore('|') to (raw.substringAfter('|', "0").toLongOrNull() ?: 0L)
    }

    @Synchronized
    private fun remember(main: MetadataSource, songId: String, twin: String?) {
        prefs?.edit()?.putString("${main.name}|$songId", "${twin.orEmpty()}|${System.currentTimeMillis()}")?.apply()
        if (loadedFor == main.name) {
            _twins.value = if (twin != null) _twins.value + (songId to twin) else _twins.value - songId
        }
    }

    private fun schedulePass(delayMs: Long) {
        passJob?.cancel()
        passJob = scope.launch {
            delay(delayMs)
            val db = database ?: return@launch
            runCatching { pass(db) }.onFailure {
                if (it is CancellationException) throw it
                Timber.w(it, "LocalLikes: pass stopped")
            }
        }
    }

    /**
     * Whether a liked row is kept in the app alone and may have a version in a catalog: a source
     * track, or a YouTube video with no catalog track behind it ([hasCatalogMatch]). Not another
     * catalog's track (a Spotify one while Yandex Music is the main account): those stay where they are.
     */
    private fun isCandidate(songId: String, hasCatalogMatch: Boolean): Boolean {
        if (SourceSearch.isSourceTrack(songId)) return true
        return isPlainVideoId(songId) && !hasCatalogMatch &&
            com.metrolist.music.playback.LikeTarget.catalogIdFast(songId) == null
    }

    private fun isPlainVideoId(id: String): Boolean =
        id.length == 11 && id.all { it.isLetterOrDigit() || it == '_' || it == '-' }

    private suspend fun pass(db: MusicDatabase) = passMutex.withLock {
        Catalog.awaitAccounts()
        val main = mainForTransfer() ?: return@withLock
        val liked = db.likedSongs(com.metrolist.music.constants.SongSortType.CREATE_DATE, true).first()
        val videos = liked.map { it.id }.filter(::isPlainVideoId)
        val matched = videos.chunked(400).flatMapTo(HashSet()) { chunk ->
            runCatching { db.getSpotifyMatchesByYouTubeIds(chunk) }.getOrElse { emptyList() }.map { it.youtubeId }
        }
        val now = System.currentTimeMillis()
        val due = liked.filter { song ->
            isCandidate(song.id, song.id in matched) && record(main, song.id).let { r ->
                r == null || (r.first.isEmpty() && now - r.second > RETRY_MS)
            }
        }
        if (due.isEmpty()) return@withLock
        Timber.i("LocalLikes: %d local likes to look up on %s", due.size, main)
        var unanswered = 0
        var found = 0
        for (song in due) {
            if (Catalog.source != main) return@withLock
            when (tryOne(main, song)) {
                Outcome.NO_ANSWER -> if (++unanswered >= MAX_UNANSWERED) {
                    Timber.w("LocalLikes: %s doesn't answer, the rest later", main)
                    // Looked up again on the next start, not in a month.
                    break
                }
                Outcome.FOUND -> { unanswered = 0; found++ }
                Outcome.NOT_FOUND -> unanswered = 0
            }
            delay(PAUSE_MS)
        }
        Timber.i("LocalLikes: %d of %d found on %s", found, due.size, main)
    }

    private enum class Outcome { FOUND, NOT_FOUND, NO_ANSWER }

    private suspend fun tryOne(main: MetadataSource, song: Song): Outcome {
        val wanted = cleaned(song)
        val markers = markersOf(song.song.title + " " + song.song.albumName.orEmpty())
        var answered = false
        for (q in wanted) {
            val result = CrossCatalog.searchTrack(main, q.title, q.artists, song.song.duration, q.album)
            if (result.isFailure) continue
            val id = result.getOrNull()
            answered = true
            if (id == null) continue
            val track = Catalog.getTrack(id).getOrNull() ?: return Outcome.NO_ANSWER
            // A karaoke, cover, remix or live take is not the original, nor the other way round.
            if (markersOf(track.name + " " + track.album?.name.orEmpty()) != markers) {
                Timber.i("LocalLikes: \"%s\" found as \"%s\", another take: kept local", song.song.title, track.name)
                continue
            }
            Catalog.saveTrack(id).getOrElse {
                Timber.w(it, "LocalLikes: \"%s\" not liked on %s", song.song.title, main)
                return Outcome.NO_ANSWER
            }
            remember(main, song.id, id)
            likedOnAccount(id, song, track)
            preferLocalAudio(song, track, q)
            Timber.i("LocalLikes: \"%s\" → %s", song.song.title, id)
            return Outcome.FOUND
        }
        if (!answered) return Outcome.NO_ANSWER
        remember(main, song.id, null)
        return Outcome.NOT_FOUND
    }

    private fun likedOnAccount(id: String, song: Song, track: SpotifyTrack? = null) {
        com.metrolist.music.playback.SpotifyLikeCache.noteSong(
            id,
            track?.name ?: song.song.title,
            track?.artists?.map { it.name } ?: song.artists.map { it.name },
            track?.let { it.durationMs / 1000 } ?: song.song.duration,
        )
        com.metrolist.music.playback.SpotifyLikeCache.setLiked(id, true)
    }

    /**
     * When the local copy sounds better than what the catalog track would play by default (a Soulseek
     * file, VK at 320), it is stored as that track's source: the account's version plays the user's
     * own file. Not a hand pick: a better source found later can still take over.
     */
    private suspend fun preferLocalAudio(song: Song, track: SpotifyTrack, q: Query) {
        val provider = SourceSearch.providerOf(song.id) ?: return
        val trackId = FallbackIds.catalogIdOf(song.id)?.removePrefix(SourceSearch.CATALOG_PREFIX)?.substringAfter(':')
            ?.takeIf { it.isNotBlank() } ?: return
        val kbps = AudioFallbackEngine.knownBitrate(provider, trackId)
            ?: if (song.id.endsWith(".flac", ignoreCase = true)) 1411 else null
        val expected = kbps ?: provider.typicalKbps
        if (expected <= AudioProviderId.YOUTUBE.typicalKbps) return
        runCatching {
            AudioFallbackEngine.storeMatch(
                AudioQuery.from(track),
                ProviderMatch(
                    provider = provider,
                    trackId = trackId,
                    title = q.title,
                    artist = q.artists.firstOrNull().orEmpty(),
                    durationMs = song.song.duration.takeIf { it > 0 }?.let { it * 1000L },
                    confidence = ParallelAudioResolver.STRONG_MATCH,
                    qualityKbps = kbps,
                ),
            )
        }.onFailure { if (it is CancellationException) throw it }
    }

    private data class Query(val title: String, val artists: List<String>, val album: String?)

    /**
     * What to search with, best guess first. Soulseek rows carry file and folder names ("09 - Time
     * Will Tell", "Devilish Trio - Collection II [WEB-V0]"); YouTube uploads put the artist in the
     * title ("ASAVA — Comatose • KARAOKE") under a channel's name.
     */
    private fun cleaned(song: Song): List<Query> {
        var title = song.song.title
        var artists = song.artists.map { it.name }.filter { it.isNotBlank() }
        var album = song.song.albumName?.takeIf { it.isNotBlank() }
        if (SourceSearch.providerOf(song.id) == AudioProviderId.SOULSEEK) {
            val folder = artists.firstOrNull()
            if (folder != null && folder.contains(" - ")) {
                artists = listOf(folder.substringBefore(" - ").trim())
                if (album == null) album = folder.substringAfter(" - ").replace(BRACKETS, " ").trim().ifEmpty { null }
            }
            title = title.substringBeforeLast('.').takeIf { title.matches(FILE_EXT) } ?: title
            title = title.replace(TRACK_NUMBER, "")
        }
        title = title.replace(PRODUCED, " ").substringBefore(" • ").trim().ifEmpty { song.song.title }
        album = album?.replace(BRACKETS, " ")?.trim()?.ifEmpty { null }
        val queries = mutableListOf(Query(title, artists, album))
        // "Artist - Title" in the title itself, the artist field holding a channel or a folder.
        DASH.find(title)?.let { m ->
            val left = title.substring(0, m.range.first).trim()
            val right = title.substring(m.range.last + 1).trim()
            if (left.isNotEmpty() && right.isNotEmpty()) {
                val leftKey = CrossCatalog.normalize(left)
                if (artists.any { CrossCatalog.normalize(it) == leftKey }) {
                    queries[0] = Query(right, artists, album)
                } else {
                    queries += Query(right, listOf(left), album)
                }
            }
        }
        return queries
    }

    private val BRACKETS = Regex("\\[[^\\]]*]|\\((?:\\d{4}|web|flac|mp3|v0|320)[^)]*\\)", RegexOption.IGNORE_CASE)
    private val FILE_EXT = Regex(".*\\.(mp3|flac|m4a|ogg|opus|wav|aac)$", RegexOption.IGNORE_CASE)
    private val TRACK_NUMBER = Regex("^\\s*\\d{1,3}\\s*(?:[-._)]\\s*|\\s+)")
    private val PRODUCED = Regex("[(\\[]\\s*prod\\.?\\s[^)\\]]*[)\\]]", RegexOption.IGNORE_CASE)
    private val DASH = Regex("\\s[-–—]\\s")

    private val MARKERS = listOf(
        "karaoke" to Regex("karaoke|караоке"),
        "instrumental" to Regex("instrumental|инструментал|минусовка|\\bminus\\b"),
        "acapella" to Regex("a ?cappella|acapella"),
        "cover" to Regex("\\bcover\\b|кавер"),
        "remix" to Regex("remix|\\brmx\\b|ремикс"),
        "live" to Regex("\\blive\\b|концерт"),
        "nightcore" to Regex("nightcore"),
        "slowed" to Regex("slowed|sped ?up|speed ?up|reverb|\\b8d\\b"),
    )

    /** The kinds of take a title or album names (karaoke, remix, live…): two versions must agree on them. */
    private fun markersOf(text: String): Set<String> {
        val t = text.lowercase()
        return MARKERS.filter { it.second.containsMatchIn(t) }.mapTo(HashSet()) { it.first }
    }
}
