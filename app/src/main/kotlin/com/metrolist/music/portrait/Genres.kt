/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.portrait

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Genres of an artist, by name. Neither catalog gives useful ones (Spotify's API in the app has
 * none, Yandex only "rock" or "electronics"), so they come from Last.fm's listener tags, then from
 * MusicBrainz; tags that aren't genres ("seen live", "female vocalists", countries, years) are
 * dropped and spellings merged. Kept on disk for a month.
 */
object Genres {
    /** Last.fm API key of the Drxwnify application (public by nature: it is in every APK). */
    /**
     * The Last.fm key for genre tags, genre playlists and the home page's genre rows: the build's own
     * key (local.properties / CI secret) when it has one. The key written here answers 403 since
     * December 2026 (every genre list failed: "подборка жанров не работает"), so it is only the last resort.
     */
    internal val LASTFM_KEY: String
        get() = com.metrolist.music.BuildConfig.LASTFM_API_KEY.takeIf { it.isNotBlank() } ?: OLD_LASTFM_KEY

    private const val OLD_LASTFM_KEY = "710106bd28502d7d62fb5493c67033f9"
    private const val TTL_MS = 30L * 24 * 60 * 60_000
    private const val MISS_TTL_MS = 30L * 60_000
    private const val MAX_TAGS = 5

    private class Entry(val genres: List<String>, val at: Long, val provisional: Boolean = false)

    private val cache = ConcurrentHashMap<String, Entry>()
    private val _version = MutableStateFlow(0)

    /** Bumped when genres arrive, so screens showing them can redraw. */
    val version: StateFlow<Int> = _version

    private val fetchMutex = Mutex()
    private val checkedArtists = ConcurrentHashMap<String, Long>()
    private var file: File? = null
    private var lastMusicBrainzAt = 0L

    internal val client by lazy {
        OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    fun init(context: Context) {
        val f = File(context.filesDir, "artist_genres.json")
        file = f
        runCatching {
            if (!f.exists()) return@runCatching
            val o = JSONObject(f.readText())
            o.keys().forEach { key ->
                val e = o.getJSONObject(key)
                val list = e.optJSONArray("g")?.let { a -> (0 until a.length()).map { a.getString(it) } }.orEmpty()
                // Retain previously useful tags offline, revalidate pre-fix matches on first use.
                cache[key] = Entry(list, if (e.optInt("v") == 3) e.optLong("t") else 0L, e.optBoolean("p"))
            }
        }.onFailure { Timber.w(it, "Genres: cache unreadable") }
    }

    private fun keyOf(artist: String) = artist.trim().lowercase()

    /** What is known now, without the network (empty when not looked up yet or none found). */
    fun cached(artist: String): List<String> = cache[keyOf(artist)]?.genres.orEmpty()

    /** A visible profile must not wait behind the entire home/portrait artist batch. */
    suspend fun of(artist: String): List<String> = withContext(Dispatchers.IO) {
        if (artist.isBlank()) return@withContext emptyList()
        val key = keyOf(artist)
        if (System.currentTimeMillis() - (checkedArtists[key] ?: 0L) >= MISS_TTL_MS) {
            val last = runCatching { fromLastFm(artist) }.getOrNull().orEmpty()
            val tags = if (last.size >= 2) last else runCatching { BandcampGenres.artist(artist) }.getOrNull()
            if (!tags.isNullOrEmpty()) {
                fetchMutex.withLock {
                    val old = cache[key]?.genres.orEmpty()
                    val merged = specificGenres(if (tags.size >= 2) tags else tags + old.filterNot { isBroadGenre(it) })
                    cache[key] = Entry(merged, System.currentTimeMillis())
                    if (old != merged) _version.value++
                    save()
                }
            }
            if (tags != null) checkedArtists[key] = System.currentTimeMillis()
        }
        resolve(artist.trim(), visible = true)
        cached(artist)
    }

    suspend fun ensure(artists: Collection<String>) = withContext(Dispatchers.IO) {
        for (name in artists.map { it.trim() }.filter { it.isNotBlank() }.distinctBy(::keyOf)) {
            resolve(name, visible = false)
        }
    }

    private fun Entry.fresh(visible: Boolean): Boolean {
        if (visible && genres.isEmpty()) return false
        return System.currentTimeMillis() - at < if (genres.isEmpty() || provisional) MISS_TTL_MS else TTL_MS
    }

    private suspend fun resolve(name: String, visible: Boolean) {
        val key = keyOf(name)
        if (cache[key]?.fresh(visible) == true) return
        fetchMutex.withLock {
            val previous = cache[key]
            if (previous?.fresh(visible) == true) return
            val last = runCatching { fromLastFm(name) }.getOrNull()
            val detailed = last?.takeIf { it.isNotEmpty() } ?: try {
                fromMusicBrainz(name)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) { null }
            val fallback = if (visible && detailed.isNullOrEmpty() && (previous?.genres.isNullOrEmpty() || previous?.provisional == true || detailed != null)) {
                runCatching { appleArtistGenres(name) }.getOrNull()
            } else null
            val tags = detailed?.takeIf { it.isNotEmpty() } ?: fallback?.takeIf { it.isNotEmpty() }
                ?: previous?.genres.orEmpty()
            if (tags.isEmpty() && detailed == null) return
            cache[key] = Entry(tags, System.currentTimeMillis(), detailed.isNullOrEmpty())
            if (tags != previous?.genres) _version.value++
            save()
        }
    }

    // Last.fm reports missing Pro access for the entire key, not individual artists.
    @Volatile private var unavailableUntil = 0L

    private fun tagResponse(url: okhttp3.HttpUrl): JSONObject? {
        if (System.currentTimeMillis() < unavailableUntil) return null
        return client.newCall(Request.Builder().url(url).build()).execute().use { r ->
            val root = JSONObject(r.body?.string() ?: return null)
            if (root.optInt("error") == 33) unavailableUntil = System.currentTimeMillis() + MISS_TTL_MS
            root.takeIf { r.isSuccessful && !it.has("error") }
        }
    }

    private fun fromLastFm(artist: String): List<String>? {
        val url = "https://ws.audioscrobbler.com/2.0/".toHttpUrl().newBuilder()
            .addQueryParameter("method", "artist.gettoptags")
            .addQueryParameter("artist", artist)
            .addQueryParameter("autocorrect", "0")
            .addQueryParameter("api_key", LASTFM_KEY)
            .addQueryParameter("format", "json")
            .build()
        val root = tagResponse(url) ?: return null
        val tags = root.optJSONObject("toptags")?.optJSONArray("tag") ?: return emptyList()
        return pick((0 until tags.length()).mapNotNull { i ->
            tags.optJSONObject(i)?.let { it.optString("name") to it.optInt("count") }
        }, artist, minCount = 8)
    }

    private val albumCache = ConcurrentHashMap<String, Entry>()

    /**
     * Genres of an album: its own Last.fm tags (a band's albums can be far apart — a metal band's
     * acoustic record), else the artist's. Kept in memory for the session; the artist's on disk.
     */
    suspend fun ofAlbum(artist: String, album: String, year: String? = null, artistId: String? = null): List<String> = withContext(Dispatchers.IO) {
        val key = keyOf(artist) + "|" + album.trim().lowercase() + "|" + year.orEmpty() + "|" + artistId.orEmpty()
        albumCache[key]?.takeIf { System.currentTimeMillis() - it.at < TTL_MS }?.let { return@withContext it.genres }
        val last = runCatching { albumFromLastFm(artist, album) }.getOrNull().orEmpty()
        val own = if (last.size >= 2) last else {
            val extra = runCatching { BandcampGenres.album(artist, album) }.getOrNull().orEmpty()
            val more = if ((last + extra).distinct().size < 2)
                runCatching { ReleaseGenres.album(artist, album, year) }.getOrNull().orEmpty()
            else emptyList()
            specificGenres(last + extra + more)
        }
        val inherited = if (own.size < 2) confirmedProfile(artist, artistId).ifEmpty { of(artist) } else emptyList()
        var genres = albumTags(own, inherited)
        if (own.size >= 2) albumCache[key] = Entry(genres, System.currentTimeMillis())
        // A specific store tag helps when no listener tags exist. A broad category never replaces them.
        if (own.isEmpty() && (genres.isEmpty() || cache[keyOf(artist)]?.provisional == true)) {
            val store = runCatching { appleAlbumGenre(artist, album) }.getOrNull()
            if (store != null && (!isBroadGenre(store) || genres.isEmpty())) genres = listOf(store)
        }
        if (genres.none { !isBroadGenre(it) } && !artistId.isNullOrBlank()) {
            val confirmed = confirmedProfile(artist, artistId)
            if (confirmed.isNotEmpty()) return@withContext confirmed
            val releases = com.metrolist.music.catalog.Catalog.latestReleases(artistId).getOrNull()
                .orEmpty().map { it.name }.filterNot { it.equals(album, true) }
            val profile = profileTags(artist, releases, artistId)
            if (profile.any { !isBroadGenre(it) } || genres.isEmpty()) return@withContext profile
        }
        genres
    }

    private fun confirmedProfile(name: String, id: String?): List<String> {
        if (id.isNullOrBlank()) return emptyList()
        return cache["profile|$id|"+keyOf(name)]?.takeIf { it.fresh(true) }?.genres.orEmpty()
    }

    suspend fun profileTags(artist: String, releases: List<String>, id: String? = null): List<String> = withContext(Dispatchers.IO) {
        confirmedProfile(artist, id).takeIf { it.isNotEmpty() }?.let { return@withContext it }
        val current = of(artist)
        if (releases.isEmpty() || current.count { !isBroadGenre(it) } >= 2) return@withContext current
        val names = releases.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        val core = if (current.isEmpty() || current.all(::isBroadGenre))
            runCatching { ReleaseGenres.artist(artist, names) }.getOrNull().orEmpty() else emptyList()
        val verified = core.ifEmpty {
            // Search by exact release, not the most popular artist with the same spelling.
            val albumTags = names.take(2).map { title ->
                runCatching { BandcampGenres.album(artist, title) }.getOrNull().orEmpty()
            }
            val ranked = albumTags.flatten().groupingBy { it }.eachCount().entries
                .sortedByDescending { it.value }.map { it.key }
            ranked.ifEmpty { runCatching { appleArtistGenres(artist, names) }.getOrNull().orEmpty() }
                .ifEmpty {
                    if (current.isNotEmpty()) emptyList() else names.take(2).mapNotNull { title ->
                        runCatching { appleAlbumGenre(artist, title) }.getOrNull()
                    }.distinct()
                }
        }
        if (verified.isEmpty()) return@withContext current
        val result = specificGenres(verified + current)
        if (!id.isNullOrBlank()) fetchMutex.withLock {
            cache["profile|$id|"+keyOf(artist)] = Entry(result, System.currentTimeMillis())
            save()
        }
        result
    }

    private fun appleArtistGenres(artist: String, known: List<String> = emptyList()): List<String>? {
        val url = "https://itunes.apple.com/search".toHttpUrl().newBuilder()
            .addQueryParameter("term", artist)
            .addQueryParameter("entity", "musicArtist")
            .addQueryParameter("limit", "20")
            .build()
        return client.newCall(Request.Builder().url(url).build()).execute().use { response ->
            if (!response.isSuccessful) return null
            val rows = JSONObject(response.body?.string() ?: return null).optJSONArray("results") ?: return null
            val exact = (0 until rows.length()).mapNotNull { rows.optJSONObject(it) }
                .filter { it.optString("artistName").trim().equals(artist, true) }
                .filter { it.optString("primaryGenreName").isNotBlank() }
            if (known.isNotEmpty()) {
                val matches = exact.distinctBy { it.optLong("artistId") }.take(3).mapNotNull { candidate ->
                    val id = candidate.optLong("artistId").takeIf { it > 0 } ?: return@mapNotNull null
                    val records = appleRecords(id)
                    val overlap = matchingReleases(known, records.map { it.optString("collectionName") })
                    if (overlap < 2) return@mapNotNull null
                    val tags = records.mapNotNull { storeGenre(it.optString("primaryGenreName")) }
                    recurringGenres(storeGenre(candidate.optString("primaryGenreName")), tags)
                }
                return matches.singleOrNull()
            }
            val match = exact.singleOrNull() ?: return null
            val main = storeGenre(match.optString("primaryGenreName"))
            val id = match.optLong("artistId")
            val releases = if (id > 0) runCatching { appleRecords(id).mapNotNull { storeGenre(it.optString("primaryGenreName")) } }.getOrNull() else null
            recurringGenres(main, releases.orEmpty())
        }
    }

    private fun appleRecords(id: Long): List<JSONObject> {
        val url = "https://itunes.apple.com/lookup?id=$id&entity=album&limit=50"
        return client.newCall(Request.Builder().url(url).build()).execute().use { response ->
            if (!response.isSuccessful) return emptyList()
            val rows = JSONObject(response.body?.string() ?: return emptyList()).optJSONArray("results")
                ?: return emptyList()
            (0 until rows.length()).mapNotNull { rows.optJSONObject(it) }
                .filter { it.optLong("artistId") == id && it.optString("wrapperType") == "collection" }
                .distinctBy { it.optLong("collectionId") }
        }
    }

    private fun appleAlbumGenre(artist: String, album: String): String? =
        appleRelease(artist, album, "album") ?: appleRelease(artist, album, "song")

    private fun appleRelease(artist: String, album: String, entity: String): String? {
        val url = "https://itunes.apple.com/search".toHttpUrl().newBuilder()
            .addQueryParameter("term", "$artist $album")
            .addQueryParameter("entity", entity)
            .addQueryParameter("limit", "20")
            .build()
        return client.newCall(Request.Builder().url(url).build()).execute().use { response ->
            if (!response.isSuccessful) return null
            val rows = JSONObject(response.body?.string() ?: return null).optJSONArray("results") ?: return null
            (0 until rows.length()).firstNotNullOfOrNull { i ->
                val row = rows.optJSONObject(i) ?: return@firstNotNullOfOrNull null
                if (sameRelease(artist, album, row.optString("artistName"), row.optString("collectionName"))) {
                    storeGenre(row.optString("primaryGenreName"))
                } else null
            }
        }
    }

    private fun albumFromLastFm(artist: String, album: String): List<String>? {
        val url = "https://ws.audioscrobbler.com/2.0/".toHttpUrl().newBuilder()
            .addQueryParameter("method", "album.gettoptags")
            .addQueryParameter("artist", artist)
            .addQueryParameter("album", album.substringBefore(" (").substringBefore(" [").trim())
            .addQueryParameter("autocorrect", "0")
            .addQueryParameter("api_key", LASTFM_KEY)
            .addQueryParameter("format", "json")
            .build()
        val root = tagResponse(url) ?: return null
        val tags = root.optJSONObject("toptags")?.optJSONArray("tag") ?: return emptyList()
        return pick((0 until tags.length()).mapNotNull { i ->
            tags.optJSONObject(i)?.let { it.optString("name") to it.optInt("count") }
        }, artist, minCount = 5)
    }

    /** The display form of a Last.fm tag when it is a genre, else null (for lists built from tags). */
    fun displayName(tag: String): String? = normalize(tag, "")

    private suspend fun fromMusicBrainz(artist: String): List<String>? {
        // MusicBrainz asks for at most one request a second.
        val wait = 1_100L - (System.currentTimeMillis() - lastMusicBrainzAt)
        if (wait > 0) delay(wait)
        lastMusicBrainzAt = System.currentTimeMillis()
        val url = "https://musicbrainz.org/ws/2/artist/".toHttpUrl().newBuilder()
            .addQueryParameter("query", "artist:\"${artist.replace("\"", "")}\"")
            .addQueryParameter("limit", "5")
            .addQueryParameter("fmt", "json")
            .build()
        val request = Request.Builder().url(url)
            .header("User-Agent", "Drxwnify/2.0 ( https://drxwnify.pages.dev )")
            .build()
        val body = client.newCall(request).execute().use { r ->
            if (!r.isSuccessful) return null
            r.body?.string()
        } ?: return null
        val rows = JSONObject(body).optJSONArray("artists") ?: return null
        val first = (0 until rows.length()).mapNotNull { rows.optJSONObject(it) }
            .filter { it.optInt("score") >= 90 && it.optString("name").trim().equals(artist, true) }
            .singleOrNull() ?: return emptyList()
        val tags = first.optJSONArray("tags") ?: JSONArray()
        return pick((0 until tags.length()).mapNotNull { i ->
            tags.optJSONObject(i)?.let { it.optString("name") to it.optInt("count") }
        }, artist, minCount = 1)
    }

    /** The genre tags among [tags] (name to weight), merged and in display form, strongest first. */
    private fun pick(tags: List<Pair<String, Int>>, artist: String, minCount: Int): List<String> {
        val own = artist.trim().lowercase()
        return tags
            .filter { (_, count) -> count >= minCount }
            .sortedByDescending { it.second }
            .mapNotNull { (name, _) -> normalize(name, own) }
            .distinct()
            .sortedBy { isBroadGenre(it) }
            .take(MAX_TAGS)
    }

    private val NOT_GENRES = listOf(
        "seen live", "favorite", "favourite", "vocalist", "female", "male", "love", "awesome", "beautiful",
        "best", "my ", "albums i own", "spotify", "under 2000", "check out", "amazing", "cool", "good",
        "sexy", "cover", "soundtrack of my", "listen", "artist", "band", "singer", "songwriter", "russian",
        "american", "british", "german", "japanese", "french", "swedish", "finnish", "norwegian", "polish",
        "ukrainian", "canadian", "australian", "uk", "usa", "russia", "moscow", "london", "tiktok", "meme",
    )

    private val GENRE_WORDS = listOf(
        "rock", "metal", "pop", "core", "wave", "gaze", "hop", "rap", "jazz", "techno", "house", "trance",
        "step", "bass", "punk", "folk", "soul", "funk", "blues", "ambient", "electro", "drum", "dnb",
        "industrial", "noise", "grunge", "emo", "indie", "alternative", "psych", "prog", "post-", "black",
        "death", "doom", "sludge", "stoner", "thrash", "grind", "garage", "disco", "synth", "idm", "glitch",
        "lo-fi", "lofi", "chill", "trip", "breakbeat", "breaks", "jungle", "footwork", "juke", "dub",
        "reggae", "ska", "r&b", "rnb", "classical", "orchestral", "soundtrack", "chanson", "k-pop",
        "j-pop", "phonk", "drill", "trap", "grime", "hyperpop", "plunderphonics", "vapor", "witch house",
        "minimal", "experimental", "avant", "country", "bluegrass", "latin", "salsa", "cumbia",
        "reggaeton", "afro", "bossa", "slowcore", "math", "screamo", "gothic", "goth", "ebm", "hardstyle",
        "gabber", "hardcore", "shoegaze", "dream", "darkwave", "coldwave", "electronic", "dance", "edm",
        "downtempo", "trip-hop", "acoustic", "singer-songwriter", "new age", "world", "gospel", "opera",
        "neoclassical", "art pop", "bedroom", "cloud rap", "emo rap", "jersey club", "bossa nova",
        "nu jazz", "fusion", "swing", "big band", "chiptune", "8-bit", "vgm", "anime", "city pop",
        "krautrock", "zeuhl", "ethereal", "dark ambient", "drone", "musique concrete", "breakcore",
        "speedcore", "digital hardcore", "witch", "horrorcore", "crunk", "g-funk", "boom bap",
    )

    private val ALIASES = mapOf(
        "hip hop" to "hip-hop", "hiphop" to "hip-hop", "rnb" to "r&b", "rhythm and blues" to "r&b",
        "drum n bass" to "drum and bass", "drum & bass" to "drum and bass", "dnb" to "drum and bass",
        "drum'n'bass" to "drum and bass", "lofi" to "lo-fi", "lo fi" to "lo-fi", "electronica" to "electronic", "electronic music" to "electronic",
        "post black metal" to "post-black metal", "post rock" to "post-rock", "post punk" to "post-punk", "post metal" to "post-metal",
        "post hardcore" to "post-hardcore", "trip hop" to "trip-hop", "nu-metal" to "nu metal",
        "alt rock" to "alternative rock", "dream-pop" to "dream pop",
        "synth pop" to "synthpop", "synth-pop" to "synthpop", "edm" to "electronic dance",
        "black-metal" to "black metal", "death-metal" to "death metal", "witchhouse" to "witch house",
        "shoegazer" to "shoegaze", "blackgaze" to "blackgaze",
    )

    private val UPPER = setOf("idm", "ebm", "edm", "r&b", "uk", "dnb", "vgm", "8-bit")

    private fun normalize(raw: String, artist: String): String? {
        var tag = raw.trim().lowercase().replace(Regex("\\s+"), " ")
        if (tag.isBlank() || tag == artist || tag.length > 30) return null
        if (Regex("^\\d{2,4}s?$").matches(tag)) return null
        if (NOT_GENRES.any { it in tag }) return null
        tag = ALIASES[tag] ?: tag
        if (GENRE_WORDS.none { it in tag }) return null
        return tag.split(' ').joinToString(" ") { word ->
            if (word in UPPER) word.uppercase()
            else word.split('-').joinToString("-") { part -> if (part in UPPER) part.uppercase() else part.replaceFirstChar { it.uppercase() } }
        }
    }

    /** Words that make a subgenre of the genre after them ("Symphonic Deathcore" is Deathcore). */
    private val MODIFIERS = setOf(
        "progressive", "symphonic", "technical", "brutal", "blackened", "melodic", "atmospheric", "modern",
        "epic", "slam", "orchestral", "cinematic", "raw", "old", "school", "old-school", "dissonant", "mathy",
        "experimental", "avant-garde",
    )

    /** The genre [tag] belongs to, for shares and profile tags: its leading modifiers dropped. */
    fun family(tag: String): String {
        val words = tag.split(' ')
        var i = 0
        while (i < words.size - 1 && words[i].lowercase() in MODIFIERS) i++
        return words.drop(i).joinToString(" ")
    }

    private fun save() {
        val f = file ?: return
        runCatching {
            val o = JSONObject()
            cache.forEach { (k, e) -> o.put(k, JSONObject().put("g", JSONArray(e.genres)).put("t", e.at).put("v", 3).put("p", e.provisional)) }
            f.writeText(o.toString())
        }
    }
}
