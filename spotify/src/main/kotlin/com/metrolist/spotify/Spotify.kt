package com.metrolist.spotify

import com.metrolist.spotify.models.SpotifyAlbum
import com.metrolist.spotify.models.SpotifyArtist
import com.metrolist.spotify.models.SpotifyImage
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
import com.metrolist.spotify.models.SpotifyUser
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * Spotify API client that uses the internal GraphQL API (api-partner.spotify.com)
 * for most operations, falling back to the public REST API (api.spotify.com/v1/)
 * only for endpoints without a GraphQL equivalent (top tracks/artists).
 *
 * GraphQL persisted-query hashes sourced from:
 * https://github.com/sonic-liberation/hetu_spotify_gql_client
 */
object Spotify {
    /**
     * When the catalog last answered, last failed on its side (5xx), last refused for too many
     * requests (429) and last could not be reached at all (no connection, timeout — often a VPN):
     * the app tells the listener why the music waits instead of standing silent.
     */
    object Health {
        @Volatile var lastOk = 0L
        @Volatile var lastServerError = 0L
        @Volatile var lastRateLimited = 0L
        @Volatile var lastUnreachable = 0L
    }

    @Volatile
    var accessToken: String? = null

    /**
     * Hands out the token each request should use — the account's when one is linked, otherwise an
     * anonymous one — refreshing it when it has expired or when [forceRefresh] (the server has just
     * answered 401). Set by the app. Without it every screen had to remember to refresh the token
     * first, and one that didn't failed with "token expired" until Retry was pressed a few times.
     */
    @Volatile
    var tokenSupplier: (suspend (forceRefresh: Boolean) -> String?)? = null

    private suspend fun currentToken(forceRefresh: Boolean = false): String? =
        tokenSupplier?.let { supply -> runCatching { supply(forceRefresh) }.getOrNull() } ?: accessToken

    private const val GQL_URL = "https://api-partner.spotify.com/pathfinder/v2/query"

    private fun randomUserAgent(): String {
        val osOptions = arrayOf(
            "Windows NT 10.0; Win64; x64",
            "Macintosh; Intel Mac OS X 10_15_7",
            "X11; Linux x86_64",
        )
        val chromeBase = 140
        val chromeMajor = chromeBase - (0..4).random()
        val chromePatch = (0..499).random()
        val os = osOptions.random()
        return "Mozilla/5.0 ($os) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/$chromeMajor.0.$chromePatch.0 Safari/537.36"
    }

    private val json =
        Json {
            isLenient = true
            ignoreUnknownKeys = true
            coerceInputValues = true
        }

    private val restClient by lazy {
        HttpClient(OkHttp) {
            install(ContentNegotiation) {
                json(json)
            }
            defaultRequest {
                url("https://api.spotify.com/v1/")
                header("User-Agent", randomUserAgent())
                header("app-platform", "WebPlayer")
                header("Origin", "https://open.spotify.com")
                header("Referer", "https://open.spotify.com/")
            }
            expectSuccess = false
        }
    }

    /** Plain pages of the web player (no API defaults): where a renamed query's id is read from. */
    private val webClient by lazy { HttpClient(OkHttp) }

    private val gqlClient by lazy {
        HttpClient(OkHttp) {
            engine {
                config {
                    connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
                    readTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
                    writeTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
                }
            }
            defaultRequest {
                header("User-Agent", randomUserAgent())
                header("app-platform", "WebPlayer")
                header("Origin", "https://open.spotify.com")
                header("Referer", "https://open.spotify.com/")
                header("Accept", "application/json")
            }
            expectSuccess = false
        }
    }

    class SpotifyException(
        val statusCode: Int,
        override val message: String,
        val retryAfterSec: Long = 0,
    ) : Exception(message)

    @Volatile
    var logger: ((level: String, message: String) -> Unit)? = null

    private fun log(
        level: String,
        message: String,
    ) {
        logger?.invoke(level, message)
    }

    // ── JSON navigation helpers ──────────────────────────────────────────

    private fun JsonObject.obj(key: String): JsonObject? =
        try {
            this[key]?.takeIf { it !is JsonNull }?.jsonObject
        } catch (_: Exception) {
            null
        }

    private fun JsonObject.str(key: String): String? =
        try {
            this[key]?.takeIf { it !is JsonNull }?.jsonPrimitive?.contentOrNull
        } catch (_: Exception) {
            null
        }

    private fun JsonObject.int(key: String): Int? =
        try {
            this[key]?.takeIf { it !is JsonNull }?.jsonPrimitive?.intOrNull
        } catch (_: Exception) {
            null
        }

    private fun JsonObject.arr(key: String): JsonArray? =
        try {
            this[key]?.takeIf { it !is JsonNull }?.jsonArray
        } catch (_: Exception) {
            null
        }

    // ── GraphQL core ─────────────────────────────────────────────────────

    /**
     * Callback invoked when a GQL hash is rejected (PersistedQueryNotFound).
     * The app module sets this to trigger a remote hash refresh.
     */
    @Volatile
    var onHashExpired: ((operationName: String) -> Unit)? = null

    private suspend fun graphqlPost(
        operationName: String,
        variables: JsonObject = buildJsonObject {},
        /** Accept-Language for this request (section titles of the home feed come in it). */
        language: String? = null,
    ): JsonObject {
        var token =
            currentToken() ?: throw SpotifyException(401, "Not authenticated").also {
                log("E", "GQL $operationName — no token")
            }

        val primaryHash = SpotifyHashProvider.getHash(operationName)
        val hashCandidates = buildList {
            add(primaryHash)
            SpotifyHashProvider.getPreviousHash(operationName)?.let { prev ->
                if (prev != primaryHash) add(prev)
            }
        }

        for ((hashIdx, sha256Hash) in hashCandidates.withIndex()) {
            val body = buildGqlBody(operationName, sha256Hash, variables)
            val result = try {
                executeGqlWithRetries(operationName, token, body, language)
            } catch (e: SpotifyException) {
                // Expired or revoked early: one fresh token, one more try.
                if (e.statusCode != 401) throw e
                val fresh = currentToken(forceRefresh = true)?.takeIf { it != token } ?: throw e
                log("W", "GQL $operationName -> 401, retrying with a refreshed token")
                token = fresh
                executeGqlWithRetries(operationName, token, body, language)
            }

            if (result.isPersistedQueryNotFound) {
                if (hashIdx < hashCandidates.lastIndex) {
                    log("W", "GQL $operationName hash rejected, trying previous_hash")
                    continue
                }
                log("E", "GQL $operationName all known hashes rejected, triggering remote refresh")
                onHashExpired?.invoke(operationName)
                throw SpotifyException(412, "PersistedQueryNotFound for $operationName — hash may have rotated")
            }

            return result.json!!
        }

        throw SpotifyException(412, "No valid hash found for $operationName")
    }

    private fun buildGqlBody(
        operationName: String,
        sha256Hash: String,
        variables: JsonObject,
    ): JsonObject =
        buildJsonObject {
            put("variables", variables)
            put("operationName", operationName)
            putJsonObject("extensions") {
                putJsonObject("persistedQuery") {
                    put("version", 1)
                    put("sha256Hash", sha256Hash)
                }
            }
        }

    private class GqlResult(
        val json: JsonObject?,
        val isPersistedQueryNotFound: Boolean,
    )

    private suspend fun executeGqlWithRetries(
        operationName: String,
        token: String,
        body: JsonObject,
        language: String? = null,
    ): GqlResult {
        val maxRetries = 3
        for (attempt in 0 until maxRetries) {
            log(
                "D",
                "GQL POST $operationName (token: ${token.take(8)}...)" +
                    if (attempt > 0) " [retry $attempt]" else "",
            )

            val response =
                try {
                    gqlClient.post(GQL_URL) {
                        header("Authorization", "Bearer $token")
                        language?.let { header("Accept-Language", it) }
                        setBody(
                            TextContent(
                                body.toString(),
                                ContentType.Application.Json.withParameter("charset", "UTF-8"),
                            ),
                        )
                    }
                } catch (e: java.io.IOException) {
                    Health.lastUnreachable = System.currentTimeMillis()
                    throw e
                }

            log("D", "GQL POST $operationName -> ${response.status.value}")

            if (response.status == HttpStatusCode.Unauthorized) {
                throw SpotifyException(401, "Token expired or invalid")
            }
            if (response.status == HttpStatusCode.TooManyRequests) {
                val retryAfter = response.headers["Retry-After"]?.toLongOrNull() ?: (2L * (attempt + 1))
                if (attempt < maxRetries - 1) {
                    Health.lastRateLimited = System.currentTimeMillis()
                    log("W", "GQL $operationName -> 429, waiting ${retryAfter}s (attempt ${attempt + 1}/$maxRetries)")
                    delay(retryAfter * 1000)
                    continue
                }
                throw SpotifyException(429, "Rate limited", retryAfterSec = retryAfter)
            }
            if (response.status == HttpStatusCode.PreconditionFailed) {
                return GqlResult(json = null, isPersistedQueryNotFound = true)
            }
            if (response.status.value !in 200..299) {
                val bodyText = response.bodyAsText()
                if (response.status.value >= 500) Health.lastServerError = System.currentTimeMillis()
                log("E", "GQL $operationName FAILED: ${response.status.value} — ${bodyText.take(200)}")
                throw SpotifyException(response.status.value, "GraphQL error ${response.status.value}: $bodyText")
            }

            val responseJson = json.parseToJsonElement(response.bodyAsText()).jsonObject

            val errors = responseJson.arr("errors")
            if (errors != null && errors.isNotEmpty()) {
                val errorMsg = errors[0].jsonObject.str("message") ?: "Unknown GraphQL error"
                if (errorMsg.contains("PersistedQueryNotFound", ignoreCase = true)) {
                    return GqlResult(json = null, isPersistedQueryNotFound = true)
                }
                if (usablePartialOverview(operationName, responseJson)) {
                    log("W", "GQL $operationName: optional popular releases missing")
                    Health.lastOk = System.currentTimeMillis()
                    return GqlResult(json = responseJson, isPersistedQueryNotFound = false)
                }
                log("E", "GQL $operationName returned error: $errorMsg")
                throw SpotifyException(400, "GraphQL: $errorMsg")
            }

            Health.lastOk = System.currentTimeMillis()
            return GqlResult(json = responseJson, isPersistedQueryNotFound = false)
        }

        throw SpotifyException(429, "Rate limited after $maxRetries retries")
    }

    // ── REST core (fallback for endpoints without GQL equivalent) ────────

    private suspend inline fun <reified T> authenticatedGet(
        endpoint: String,
        failFastOn429: Boolean = false,
        crossinline block: io.ktor.client.request.HttpRequestBuilder.() -> Unit = {},
    ): T {
        var token =
            currentToken() ?: throw SpotifyException(401, "Not authenticated").also {
                log("E", "REST $endpoint — no token")
            }
        var refreshedAfter401 = false

        val maxRetries = if (failFastOn429) 1 else 3
        val maxRetryDelaySec = 3L
        for (attempt in 0 until maxRetries) {
            log(
                "D",
                "REST GET $endpoint (token: ${token.take(8)}...)" +
                    if (attempt > 0) " [retry $attempt]" else "",
            )
            val response =
                restClient.get(endpoint) {
                    header("Authorization", "Bearer $token")
                    block()
                }
            log("D", "REST GET $endpoint -> ${response.status.value}")

            if (response.status == HttpStatusCode.Unauthorized) {
                // Expired or revoked early: one fresh token, one more try.
                val fresh = if (refreshedAfter401) null else currentToken(forceRefresh = true)?.takeIf { it != token }
                if (fresh == null) throw SpotifyException(401, "Token expired or invalid")
                log("W", "REST $endpoint -> 401, retrying with a refreshed token")
                refreshedAfter401 = true
                token = fresh
                val retried = restClient.get(endpoint) {
                    header("Authorization", "Bearer $token")
                    block()
                }
                if (retried.status.value in 200..299) return retried.body()
                if (retried.status == HttpStatusCode.Unauthorized) throw SpotifyException(401, "Token expired or invalid")
                throw SpotifyException(retried.status.value, "Spotify API error ${retried.status.value}")
            }
            if (response.status == HttpStatusCode.TooManyRequests) {
                val retryAfter = response.headers["Retry-After"]?.toLongOrNull() ?: (2L * (attempt + 1))
                if (failFastOn429 || retryAfter > maxRetryDelaySec) {
                    log("W", "REST $endpoint -> 429, failing fast (retryAfter=${retryAfter}s)")
                    throw SpotifyException(429, "Rate limited", retryAfterSec = retryAfter)
                }
                if (attempt < maxRetries - 1) {
                    log("W", "REST $endpoint -> 429, waiting ${retryAfter}s (attempt ${attempt + 1}/$maxRetries)")
                    delay(retryAfter * 1000)
                    continue
                }
                throw SpotifyException(429, "Rate limited", retryAfterSec = retryAfter)
            }
            if (response.status.value !in 200..299) {
                val bodyText = response.bodyAsText()
                log("E", "REST $endpoint FAILED: ${response.status.value} — ${bodyText.take(200)}")
                throw SpotifyException(response.status.value, "Spotify API error ${response.status.value}: $bodyText")
            }
            return response.body()
        }

        throw SpotifyException(429, "Rate limited after $maxRetries retries")
    }

    // ── GQL response converters ──────────────────────────────────────────

    private fun parseGqlImage(source: JsonObject): SpotifyImage? {
        val url = source.str("url") ?: return null
        return SpotifyImage(url = url, height = source.int("height"), width = source.int("width"))
    }

    private fun parseGqlImages(sources: JsonArray?): List<SpotifyImage> =
        sources?.mapNotNull { parseGqlImage(it.jsonObject) } ?: emptyList()

    private fun parseGqlSimpleArtist(artistObj: JsonObject): SpotifySimpleArtist? {
        val uri = artistObj.str("uri") ?: return null
        return SpotifySimpleArtist(
            id = uri.substringAfterLast(":"),
            name = artistObj.obj("profile")?.str("name") ?: "",
            uri = uri,
        )
    }

    /**
     * Parses the common track data structure shared across multiple GQL
     * operations (fetchPlaylist, fetchLibraryTracks, queryArtistOverview, etc.).
     *
     * @param albumOverride When non-null, used instead of the `albumOfTrack`
     *   field (needed for album-track responses where no albumOfTrack is present).
     * @param uriOverride When non-null, used as the track URI instead of
     *   reading it from [trackData]. Needed when the URI lives on a wrapper
     *   object (e.g. `track._uri`) rather than inside `track.data`.
     */
    private fun parseGqlTrack(
        trackData: JsonObject,
        albumOverride: SpotifySimpleAlbum? = null,
        uriOverride: String? = null,
    ): SpotifyTrack {
        val uri = uriOverride
            ?: trackData.str("uri")
            ?: trackData.str("_uri")
            ?: ""
        val trackId = uri.substringAfterLast(":")

        val artists =
            trackData.obj("artists")?.arr("items")?.mapNotNull { elem ->
                parseGqlSimpleArtist(elem.jsonObject)
            } ?: emptyList()

        val album =
            albumOverride ?: run {
                val albumData = trackData.obj("albumOfTrack")
                val albumUri = albumData?.str("uri") ?: ""
                val albumId = albumUri.substringAfterLast(":")
                SpotifySimpleAlbum(
                    id = albumId,
                    name = albumData?.str("name") ?: "",
                    images = parseGqlImages(albumData?.obj("coverArt")?.arr("sources")),
                    uri = albumUri.ifEmpty { null },
                )
            }

        val playCount = trackData.str("playcount")?.toLongOrNull()
            ?: trackData.str("playCount")?.toLongOrNull()
        if (playCount != null && trackId.isNotEmpty()) com.metrolist.spotify.models.SpotifyPlayCounts.put(trackId, playCount)

        return SpotifyTrack(
            id = trackId,
            name = trackData.str("name") ?: "",
            artists = artists,
            album = album,
            durationMs = parseGqlTrackDurationMs(trackData),
            uri = uri.ifEmpty { null },
            playCount = playCount,
        )
    }

    /**
     * Extracts track duration in ms from GQL track payload.
     * Tries multiple keys because different operations may return duration
     * as nested (duration.totalMilliseconds) or flat (durationMs / duration_ms).
     */
    private fun parseGqlTrackDurationMs(trackData: JsonObject): Int {
        trackData.obj("duration")?.int("totalMilliseconds")?.let { if (it > 0) return it }
        trackData.int("durationMs")?.let { if (it > 0) return it }
        trackData.int("duration_ms")?.let { if (it > 0) return it }
        // Some APIs return duration in seconds
        trackData.int("duration")?.let { sec -> if (sec > 0) return sec * 1000 }
        return 0
    }

    /**
     * Parses one release object from a queryArtistOverview discography group into a [SpotifyAlbum].
     * [type] is the group it came from ("album" / "single" / "compilation"), used as album_type so the
     * UI can split real albums from singles/EPs. Reads uri, name, release year, cover art and track
     * count defensively (any may be absent).
     */
    private fun parseGqlRelease(release: JsonObject, type: String): SpotifyAlbum? {
        val uri = release.str("uri")
            ?: release.str("id")?.let { "spotify:album:$it" }
            ?: return null
        val id = uri.substringAfterLast(":").ifBlank { return null }
        val name = release.str("name") ?: return null
        val year = gqlReleaseDate(release.obj("date"))
        val images = parseGqlImages(release.obj("coverArt")?.arr("sources"))
        val totalTracks = release.obj("tracks")?.int("totalCount") ?: 0
        return SpotifyAlbum(
            id = id,
            name = name,
            albumType = type,
            images = images,
            releaseDate = year,
            totalTracks = totalTracks,
            uri = uri,
        )
    }

    /**
     * A release date as precise as Spotify knows it: "2025-03-14" when the day is known (what "new
     * releases" are sorted and dated by), else the year. Readers that want the year take 4 chars.
     */
    private fun gqlReleaseDate(date: JsonObject?): String? {
        date ?: return null
        val year = date.int("year") ?: return date.str("isoString")?.take(4)
        val precision = date.str("precision")
        if (precision == null || precision == "DAY") {
            date.str("isoString")?.take(10)?.takeIf { it.length == 10 && it.startsWith(year.toString()) }?.let { return it }
            val month = date.int("month")
            val day = date.int("day")
            if (month != null && day != null) return "%04d-%02d-%02d".format(year, month, day)
        }
        return year.toString()
    }

    /**
     * Flattens the nested `images.items[].sources[]` structure used by
     * playlists in the GQL response.
     */
    private fun parseGqlPlaylistImages(imagesObj: JsonObject?): List<SpotifyImage> =
        imagesObj?.arr("items")?.flatMap { imageGroup ->
            parseGqlImages(imageGroup.jsonObject.arr("sources"))
        } ?: emptyList()

    // ── User Profile (GQL with REST fallback) ──────────────────────────

    /**
     * Full metadata for a single track via REST (/v1/tracks/{id}). Unlike the search GraphQL
     * payload, this includes `duration_ms` AND `external_ids.isrc` — which the resolver's duration
     * hard-reject and the Qobuz ISRC match depend on. Used to upgrade a lossy search-result stub
     * into a complete track before resolving, so tapping a search result matches as well as playing
     * from an album does.
     */
    suspend fun getTrack(trackId: String): Result<SpotifyTrack> =
        runCatching { authenticatedGet<SpotifyTrack>("tracks/$trackId") }

    /**
     * Batch check whether tracks are in the linked account's Liked Songs (GET /me/tracks/contains).
     * Returns a map trackId → saved. Chunks into groups of 50 (the API limit). Ids not returned map
     * to false. Used to show the heart on tracks liked directly on Spotify.
     */
    suspend fun tracksSaved(trackIds: List<String>): Result<Map<String, Boolean>> =
        runCatching {
            if (trackIds.isEmpty()) return@runCatching emptyMap()
            val result = HashMap<String, Boolean>(trackIds.size)
            trackIds.distinct().chunked(50).forEach { chunk ->
                val flags = authenticatedGet<List<Boolean>>(
                    "me/tracks/contains?ids=${chunk.joinToString(",")}",
                )
                chunk.forEachIndexed { i, id -> result[id] = flags.getOrNull(i) ?: false }
            }
            result
        }

    /** Adds a track to the linked account's "Liked Songs" (PUT /me/tracks). Requires a user token. */
    // The web-player token is refused by the public REST /me/tracks for writes on many accounts, so
    // the like goes through the web player's own library mutation first, REST only as a fallback.
    suspend fun saveTrack(trackId: String): Result<Unit> =
        addToLibrary(listOf("spotify:track:$trackId"))
            .recoverCatching { writeSavedTracks(trackId, save = true).getOrThrow() }

    /** Removes a track from the linked account's "Liked Songs" (DELETE /me/tracks). */
    suspend fun removeTrack(trackId: String): Result<Unit> =
        removeFromLibrary(listOf("spotify:track:$trackId"))
            .recoverCatching { writeSavedTracks(trackId, save = false).getOrThrow() }

    /** True if the linked account already follows this artist (GET /me/following/contains). */
    suspend fun isFollowingArtist(artistId: String): Result<Boolean> =
        runCatching {
            authenticatedGet<List<Boolean>>("me/following/contains?type=artist&ids=$artistId")
                .firstOrNull() ?: false
        }

    /** Follows or unfollows an artist on the linked account (PUT/DELETE /me/following). */
    suspend fun setFollowingArtist(artistId: String, follow: Boolean): Result<Unit> =
        runCatching {
            val token = currentToken() ?: throw SpotifyException(401, "Not authenticated")
            val response =
                if (follow) {
                    restClient.put("me/following") {
                        header("Authorization", "Bearer $token")
                        parameter("type", "artist")
                        parameter("ids", artistId)
                    }
                } else {
                    restClient.delete("me/following") {
                        header("Authorization", "Bearer $token")
                        parameter("type", "artist")
                        parameter("ids", artistId)
                    }
                }
            if (response.status.value !in 200..299) {
                throw SpotifyException(response.status.value, "Failed to ${if (follow) "follow" else "unfollow"} artist")
            }
        }

    /** True if the album is already saved in the linked account's library (GET /me/albums/contains). */
    suspend fun isAlbumSaved(albumId: String): Result<Boolean> =
        runCatching {
            authenticatedGet<List<Boolean>>("me/albums/contains?ids=$albumId")
                .firstOrNull() ?: false
        }

    /** Adds an album to the linked account's library (PUT /me/albums). Requires a user token. */
    suspend fun saveAlbum(albumId: String): Result<Unit> = writeSavedAlbums(albumId, save = true)

    /** Removes an album from the linked account's library (DELETE /me/albums). */
    suspend fun removeAlbum(albumId: String): Result<Unit> = writeSavedAlbums(albumId, save = false)

    private suspend fun writeSavedAlbums(albumId: String, save: Boolean): Result<Unit> =
        runCatching {
            val token = currentToken() ?: throw SpotifyException(401, "Not authenticated")
            val response =
                if (save) {
                    restClient.put("me/albums") {
                        header("Authorization", "Bearer $token")
                        parameter("ids", albumId)
                    }
                } else {
                    restClient.delete("me/albums") {
                        header("Authorization", "Bearer $token")
                        parameter("ids", albumId)
                    }
                }
            if (response.status.value !in 200..299) {
                throw SpotifyException(response.status.value, "Failed to ${if (save) "save" else "remove"} album $albumId")
            }
        }

    private suspend fun writeSavedTracks(trackId: String, save: Boolean): Result<Unit> =
        runCatching {
            val token = currentToken() ?: throw SpotifyException(401, "Not authenticated")
            val response =
                if (save) {
                    restClient.put("me/tracks") {
                        header("Authorization", "Bearer $token")
                        parameter("ids", trackId)
                    }
                } else {
                    restClient.delete("me/tracks") {
                        header("Authorization", "Bearer $token")
                        parameter("ids", trackId)
                    }
                }
            if (response.status.value !in 200..299) {
                throw SpotifyException(response.status.value, "Failed to ${if (save) "save" else "remove"} track $trackId")
            }
        }

    suspend fun me(): Result<SpotifyUser> =
        runCatching {
            try {
                val response =
                    graphqlPost(
                        operationName = "profileAttributes",
                    )
                val profile =
                    response.obj("data")?.obj("me")?.obj("profile")
                        ?: throw SpotifyException(500, "Invalid profileAttributes response")

                val uri = profile.str("uri") ?: ""
                SpotifyUser(
                    id = uri.substringAfterLast(":"),
                    displayName = profile.str("name"),
                    email = null,
                    images = parseGqlImages(profile.obj("avatar")?.arr("sources")),
                )
            } catch (e: Exception) {
                log("W", "GQL me() failed, falling back to REST: ${e.message}")
                authenticatedGet<SpotifyUser>("me")
            }
        }

    // ── Playlists (GQL: libraryV3) ──────────────────────────────────────

    suspend fun myPlaylists(
        limit: Int = 50,
        offset: Int = 0,
    ): Result<SpotifyPaging<SpotifyPlaylist>> =
        runCatching {
            val vars =
                buildJsonObject {
                    putJsonArray("filters") { add("Playlists") }
                    put("order", null as String?)
                    put("textFilter", "")
                    putJsonArray("features") {
                        add("LIKED_SONGS")
                        add("YOUR_EPISODES_V2")
                        add("PRERELEASES")
                        add("EVENTS")
                    }
                    put("limit", limit)
                    put("offset", offset)
                    // Ask Spotify to return every leaf playlist regardless of folder
                    // nesting. Without flatten=true the response only contains root-
                    // level items: top-level playlists plus FolderResponseWrapper
                    // entries whose contents are never expanded — the parser below
                    // ignores non-PlaylistResponseWrapper items, so anything inside
                    // a folder would otherwise be invisible (issues #46, #78).
                    put("flatten", true)
                    putJsonArray("expandedFolders") {}
                    put("folderUri", null as String?)
                    put("includeFoldersWhenFlattening", false)
                }

            val response =
                graphqlPost(
                    operationName = "libraryV3",
                    variables = vars,
                )

            val libraryData =
                response.obj("data")?.obj("me")?.obj("libraryV3")
                    ?: throw SpotifyException(500, "Invalid libraryV3 response")

            val totalCount = libraryData.int("totalCount") ?: 0
            val pagingInfo = libraryData.obj("pagingInfo")

            val rawItems = libraryData.arr("items").orEmpty()
            // Diagnostic mirror of myLibraryNode: collaborative playlists historically
            // surfaced under typenames the strict equality check below silently dropped
            // (issue #37). Logging the typename distribution lets us spot any future
            // schema drift without another round of bug reports.
            val typeCounts = mutableMapOf<String, Int>()
            rawItems.forEach { itemElem ->
                val wrapper = itemElem.jsonObject.obj("item")
                val tn = wrapper?.str("__typename") ?: "<missing>"
                typeCounts[tn] = (typeCounts[tn] ?: 0) + 1
            }
            log("D", "myPlaylists: ${rawItems.size} raw items, typename counts = $typeCounts")

            val playlists =
                rawItems.mapNotNull { itemElem ->
                    val wrapper = itemElem.jsonObject.obj("item") ?: return@mapNotNull null
                    val typeName = wrapper.str("__typename") ?: ""
                    // Match every Playlist*Wrapper variant (Collaborative, etc.) like
                    // myLibraryNode/myArtists already do. The strict equality check
                    // dropped collaborative playlists silently.
                    if (typeName != "PlaylistResponseWrapper" &&
                        !typeName.contains("Playlist", ignoreCase = true)
                    ) return@mapNotNull null
                    parsePlaylistWrapper(wrapper)
                }

            SpotifyPaging(
                items = playlists,
                total = totalCount,
                limit = pagingInfo?.int("limit") ?: limit,
                offset = pagingInfo?.int("offset") ?: offset,
            )
        }

    // ── Library hierarchy (GQL: libraryV3, folders preserved) ───────────

    /**
     * Returns one level of the user's library tree. When [folderUri] is null the
     * response is the library root: top-level playlists plus folder containers.
     * When [folderUri] is set, Spotify treats that folder as the root and returns
     * its direct children (which may include sub-folders).
     *
     * Use this for UIs that want to mirror the user's folder organization. For a
     * flat list of every playlist regardless of nesting, use [myPlaylists].
     */
    suspend fun myLibraryNode(
        folderUri: String? = null,
        limit: Int = 50,
        offset: Int = 0,
    ): Result<SpotifyPaging<com.metrolist.spotify.models.SpotifyLibraryItem>> =
        runCatching {
            val vars =
                buildJsonObject {
                    putJsonArray("filters") { add("Playlists") }
                    put("order", null as String?)
                    put("textFilter", "")
                    putJsonArray("features") {
                        add("LIKED_SONGS")
                        add("YOUR_EPISODES_V2")
                        add("PRERELEASES")
                        add("EVENTS")
                    }
                    put("limit", limit)
                    put("offset", offset)
                    // flatten=false preserves folder boundaries; folderUri scopes
                    // the response to a single level (null = root).
                    put("flatten", false)
                    putJsonArray("expandedFolders") {}
                    if (folderUri != null) put("folderUri", folderUri) else put("folderUri", null as String?)
                    put("includeFoldersWhenFlattening", true)
                }

            val response =
                graphqlPost(
                    operationName = "libraryV3",
                    variables = vars,
                )

            val libraryData =
                response.obj("data")?.obj("me")?.obj("libraryV3")
                    ?: throw SpotifyException(500, "Invalid libraryV3 response")

            val totalCount = libraryData.int("totalCount") ?: 0
            val pagingInfo = libraryData.obj("pagingInfo")

            val rawItems = libraryData.arr("items").orEmpty()
            // Diagnostic: dump every wrapper's __typename so we can spot any
            // schema variation Spotify ships (the names have shifted historically).
            // Trim once we're confident the recognized set is stable.
            log("D", "myLibraryNode(folder=$folderUri): ${rawItems.size} raw items")
            val typeCounts = mutableMapOf<String, Int>()
            rawItems.forEach { itemElem ->
                val wrapper = itemElem.jsonObject.obj("item")
                val tn = wrapper?.str("__typename") ?: "<missing>"
                typeCounts[tn] = (typeCounts[tn] ?: 0) + 1
            }
            log("D", "myLibraryNode: typename counts = $typeCounts")

            val items =
                rawItems.mapNotNull { itemElem ->
                    val wrapper = itemElem.jsonObject.obj("item") ?: return@mapNotNull null
                    val typeName = wrapper.str("__typename") ?: ""
                    when {
                        typeName == "PlaylistResponseWrapper" || typeName.contains("Playlist", ignoreCase = true) ->
                            parsePlaylistWrapper(wrapper)
                                ?.let { com.metrolist.spotify.models.SpotifyLibraryItem.Playlist(it) }
                        typeName == "FolderResponseWrapper" || typeName.contains("Folder", ignoreCase = true) ->
                            parseFolderWrapper(wrapper)
                                ?.let { com.metrolist.spotify.models.SpotifyLibraryItem.Folder(it) }
                                ?: run {
                                    // Folder typename matched but parsing returned null —
                                    // likely a shape we don't know. Dump the keys so we
                                    // can update parseFolderWrapper.
                                    log("W", "myLibraryNode: failed to parse folder wrapper, keys=${wrapper.keys}, dataKeys=${wrapper.obj("data")?.keys}")
                                    null
                                }
                        else -> {
                            log("D", "myLibraryNode: skipping unknown __typename='$typeName'")
                            null
                        }
                    }
                }

            SpotifyPaging(
                items = items,
                total = totalCount,
                limit = pagingInfo?.int("limit") ?: limit,
                offset = pagingInfo?.int("offset") ?: offset,
            )
        }

    private fun parsePlaylistWrapper(wrapper: JsonObject): SpotifyPlaylist? {
        val data = wrapper.obj("data") ?: return null
        if (data.str("__typename") != "Playlist") return null
        val playlistUri = wrapper.str("_uri") ?: return null
        val playlistId = playlistUri.substringAfterLast(":")
        val ownerData = data.obj("ownerV2")?.obj("data")
        val ownerId = ownerData?.str("uri")?.substringAfterLast(":") ?: ownerData?.str("id") ?: ""
        return SpotifyPlaylist(
            id = playlistId,
            name = data.str("name") ?: "",
            description = data.str("description"),
            images = parseGqlPlaylistImages(data.obj("images")),
            owner = SpotifyPlaylistOwner(
                id = ownerId,
                displayName = ownerData?.str("name"),
                uri = ownerData?.str("uri"),
            ),
            uri = playlistUri,
        )
    }

    private fun parseFolderWrapper(wrapper: JsonObject): com.metrolist.spotify.models.SpotifyLibraryFolder? {
        val uri = wrapper.str("_uri") ?: return null
        // Spotify has shipped this object under several shapes over time; the name
        // and child count have lived in `data` and at the root of the wrapper.
        // Try both so we don't break on a future field reshuffle.
        val name = wrapper.obj("data")?.str("name")
            ?: wrapper.str("name")
            ?: return null
        val total = wrapper.obj("data")?.int("totalLength")
            ?: wrapper.obj("data")?.int("numberOfItems")
            ?: wrapper.int("totalLength")
            ?: 0
        return com.metrolist.spotify.models.SpotifyLibraryFolder(
            uri = uri,
            name = name,
            totalChildren = total,
        )
    }

    // ── Full library (GQL: libraryV3, all kinds, Spotify's own order) ───

    /**
     * The whole "Your Library" in the same order the Spotify client shows it: pinned items first,
     * then "Recents". [filter] is null for everything, or "Playlists" / "Albums" / "Artists".
     */
    suspend fun myLibrary(
        filter: String? = null,
        limit: Int = 50,
        offset: Int = 0,
    ): Result<SpotifyPaging<com.metrolist.spotify.models.SpotifyLibraryEntry>> =
        runCatching {
            val vars =
                buildJsonObject {
                    putJsonArray("filters") { if (filter != null) add(filter) }
                    put("order", null as String?)
                    put("textFilter", "")
                    putJsonArray("features") {
                        add("LIKED_SONGS")
                        add("YOUR_EPISODES_V2")
                        add("PRERELEASES")
                        add("EVENTS")
                    }
                    put("limit", limit)
                    put("offset", offset)
                    put("flatten", false)
                    putJsonArray("expandedFolders") {}
                    put("folderUri", null as String?)
                    put("includeFoldersWhenFlattening", true)
                }

            val response = graphqlPost(operationName = "libraryV3", variables = vars)
            val libraryData =
                response.obj("data")?.obj("me")?.obj("libraryV3")
                    ?: throw SpotifyException(500, "Invalid libraryV3 response")

            val entries = libraryData.arr("items").orEmpty().mapNotNull { itemElem ->
                val itemObj = itemElem.jsonObject
                val wrapper = itemObj.obj("item") ?: return@mapNotNull null
                val typeName = wrapper.str("__typename") ?: ""
                val uri = wrapper.str("_uri") ?: wrapper.obj("data")?.str("uri") ?: ""
                val pinned = try {
                    itemObj["pinned"]?.jsonPrimitive?.booleanOrNull ?: false
                } catch (_: Exception) { false }
                val addedAt = itemObj.obj("addedAt")?.str("isoString")
                val data = wrapper.obj("data")
                parseLibraryEntry(typeName, uri, data, pinned, addedAt)
            }

            SpotifyPaging(
                items = entries,
                total = libraryData.int("totalCount") ?: 0,
                limit = limit,
                offset = offset,
            )
        }

    private fun parseLibraryEntry(
        typeName: String,
        uri: String,
        data: JsonObject?,
        pinned: Boolean,
        addedAt: String?,
    ): com.metrolist.spotify.models.SpotifyLibraryEntry? {
        val id = uri.substringAfterLast(":")
        return when {
            uri.contains(":collection") && (typeName.contains("Pseudo", true) || uri.endsWith("collection")) ->
                com.metrolist.spotify.models.SpotifyLibraryEntry(
                    kind = com.metrolist.spotify.models.SpotifyLibraryEntry.Kind.LIKED_SONGS, id = "liked_songs", uri = uri,
                    name = data?.str("name") ?: "Liked Songs",
                    pinned = pinned, addedAt = addedAt,
                    totalCount = data?.int("count") ?: 0,
                )
            typeName.contains("Folder", true) ->
                com.metrolist.spotify.models.SpotifyLibraryEntry(
                    kind = com.metrolist.spotify.models.SpotifyLibraryEntry.Kind.FOLDER, id = id, uri = uri,
                    name = data?.str("name") ?: return null,
                    pinned = pinned, addedAt = addedAt,
                    totalCount = data?.int("playlistCount") ?: data?.int("totalLength") ?: 0,
                )
            typeName.contains("Playlist", true) -> {
                if (data == null || data.str("__typename") != "Playlist") return null
                com.metrolist.spotify.models.SpotifyLibraryEntry(
                    kind = com.metrolist.spotify.models.SpotifyLibraryEntry.Kind.PLAYLIST, id = id, uri = uri,
                    name = data.str("name") ?: "",
                    creator = data.obj("ownerV2")?.obj("data")?.str("name"),
                    imageUrl = parseGqlPlaylistImages(data.obj("images")).firstOrNull()?.url,
                    pinned = pinned, addedAt = addedAt,
                )
            }
            typeName.contains("Album", true) -> {
                data ?: return null
                com.metrolist.spotify.models.SpotifyLibraryEntry(
                    kind = com.metrolist.spotify.models.SpotifyLibraryEntry.Kind.ALBUM, id = id, uri = uri,
                    name = data.str("name") ?: "",
                    creator = data.obj("artists")?.arr("items")
                        ?.mapNotNull { it.jsonObject.obj("profile")?.str("name") }
                        ?.joinToString(", "),
                    imageUrl = parseGqlImages(data.obj("coverArt")?.arr("sources")).firstOrNull()?.url,
                    albumType = data.str("type")?.lowercase(),
                    pinned = pinned, addedAt = addedAt,
                    year = gqlReleaseDate(data.obj("date"))?.take(4)?.toIntOrNull(),
                    releaseDate = gqlReleaseDate(data.obj("date")),
                )
            }
            typeName.contains("Artist", true) -> {
                data ?: return null
                com.metrolist.spotify.models.SpotifyLibraryEntry(
                    kind = com.metrolist.spotify.models.SpotifyLibraryEntry.Kind.ARTIST, id = id, uri = uri,
                    name = data.obj("profile")?.str("name") ?: data.str("name") ?: return null,
                    imageUrl = parseGqlImages(data.obj("visuals")?.obj("avatarImage")?.arr("sources")).firstOrNull()?.url,
                    pinned = pinned, addedAt = addedAt,
                )
            }
            else -> null
        }
    }

    // ── Library Artists (GQL: libraryV3 with Artists filter) ───────────

    suspend fun myArtists(
        limit: Int = 50,
        offset: Int = 0,
    ): Result<SpotifyPaging<SpotifyArtist>> =
        runCatching {
            val vars =
                buildJsonObject {
                    putJsonArray("filters") { add("Artists") }
                    put("order", null as String?)
                    put("textFilter", "")
                    putJsonArray("features") {
                        add("LIKED_SONGS")
                        add("YOUR_EPISODES_V2")
                        add("PRERELEASES")
                        add("EVENTS")
                    }
                    put("limit", limit)
                    put("offset", offset)
                    put("flatten", false)
                    putJsonArray("expandedFolders") {}
                    put("folderUri", null as String?)
                    put("includeFoldersWhenFlattening", true)
                }

            val response =
                graphqlPost(
                    operationName = "libraryV3",
                    variables = vars,
                )

            val libraryData =
                response.obj("data")?.obj("me")?.obj("libraryV3")
                    ?: throw SpotifyException(500, "Invalid libraryV3 response")

            val totalCount = libraryData.int("totalCount") ?: 0
            val pagingInfo = libraryData.obj("pagingInfo")

            val artists =
                libraryData.arr("items")?.mapNotNull { itemElem ->
                    val wrapper = itemElem.jsonObject.obj("item") ?: return@mapNotNull null
                    val typeName = wrapper.str("__typename") ?: ""
                    if (!typeName.contains("Artist", ignoreCase = true)) return@mapNotNull null
                    val data = wrapper.obj("data") ?: return@mapNotNull null

                    val artistUri = wrapper.str("_uri") ?: data.str("uri") ?: return@mapNotNull null
                    val artistId = artistUri.substringAfterLast(":")

                    val name = data.obj("profile")?.str("name")
                        ?: data.str("name")
                        ?: return@mapNotNull null

                    val images = data.obj("visuals")?.obj("avatarImage")
                        ?.arr("sources")?.let { parseGqlImages(it) }
                        ?: emptyList()

                    SpotifyArtist(
                        id = artistId,
                        name = name,
                        images = images,
                        uri = artistUri,
                    )
                } ?: emptyList()

            SpotifyPaging(
                items = artists,
                total = totalCount,
                limit = pagingInfo?.int("limit") ?: limit,
                offset = pagingInfo?.int("offset") ?: offset,
            )
        }

    // ── Playlist detail (GQL: fetchPlaylist) ────────────────────────────

    suspend fun playlist(playlistId: String): Result<SpotifyPlaylist> =
        runCatching {
            val vars =
                buildJsonObject {
                    put("uri", "spotify:playlist:$playlistId")
                    put("offset", 0)
                    put("limit", 25)
                    put("enableWatchFeedEntrypoint", true)
                }

            val response =
                graphqlPost(
                    operationName = "fetchPlaylist",
                    variables = vars,
                )

            val playlist =
                response.obj("data")?.obj("playlistV2")
                    ?: throw SpotifyException(500, "Invalid fetchPlaylist response")

            val ownerData = playlist.obj("ownerV2")?.obj("data")
            val ownerUri = ownerData?.str("uri") ?: ""

            val images =
                playlist.obj("images")?.arr("items")?.firstOrNull()?.let {
                    parseGqlImages(it.jsonObject.arr("sources"))
                } ?: emptyList()

            SpotifyPlaylist(
                id = playlistId,
                name = playlist.str("name") ?: "",
                description = playlist.str("description"),
                images = images,
                owner =
                    SpotifyPlaylistOwner(
                        id = ownerUri.substringAfterLast(":"),
                        displayName = ownerData?.str("name"),
                        uri = ownerUri.ifEmpty { null },
                    ),
                tracks = SpotifyPlaylistTracksRef(total = playlist.obj("content")?.int("totalCount") ?: 0),
                collaborative = (playlist.obj("members")?.arr("items")?.size ?: 0) > 1,
            )
        }

    suspend fun playlistTracks(
        playlistId: String,
        limit: Int = 100,
        offset: Int = 0,
    ): Result<SpotifyPaging<SpotifyPlaylistTrack>> =
        runCatching {
            val vars =
                buildJsonObject {
                    put("uri", "spotify:playlist:$playlistId")
                    put("offset", offset)
                    put("limit", limit)
                    put("enableWatchFeedEntrypoint", false)
                }

            val response =
                graphqlPost(
                    operationName = "fetchPlaylist",
                    variables = vars,
                )

            val content =
                response.obj("data")?.obj("playlistV2")?.obj("content")
                    ?: throw SpotifyException(500, "No content in fetchPlaylist response")

            val tracks =
                content.arr("items")?.mapNotNull { elem ->
                    val itemWrapper = elem.jsonObject.obj("itemV2") ?: return@mapNotNull null
                    val itemData = itemWrapper.obj("data") ?: return@mapNotNull null
                    val wrapperUri = itemWrapper.str("_uri") ?: itemWrapper.str("uri")
                    val uid = elem.jsonObject.str("uid") ?: itemWrapper.str("uid")
                    SpotifyPlaylistTrack(
                        track = parseGqlTrack(itemData, uriOverride = wrapperUri),
                        uid = uid,
                    )
                } ?: emptyList()

            SpotifyPaging(
                items = tracks,
                total = content.int("totalCount") ?: 0,
                limit = limit,
                offset = offset,
            )
        }

    // ── Playlist Mutations (GQL) ──────────────────────────────────────

    /**
     * Adds tracks to a Spotify playlist via GQL mutation.
     * @param playlistId Playlist ID (without the `spotify:playlist:` prefix).
     * @param trackUris Full Spotify URIs, e.g. `["spotify:track:abc123"]`.
     */
    suspend fun addTracksToPlaylist(
        playlistId: String,
        trackUris: List<String>,
    ): Result<Unit> =
        runCatching {
            val vars = buildJsonObject {
                put("playlistUri", "spotify:playlist:$playlistId")
                putJsonArray("playlistItemUris") {
                    trackUris.forEach { add(it) }
                }
                putJsonObject("newPosition") {
                    put("moveType", "BOTTOM_OF_PLAYLIST")
                    put("fromUid", JsonNull)
                }
            }
            log("D", "addTracksToPlaylist: sending mutation for $playlistId with ${trackUris.size} tracks, vars=$vars")
            kotlinx.coroutines.withTimeout(20_000L) {
                graphqlPost(
                    operationName = "addToPlaylist",
                    variables = vars,
                )
            }
            log("D", "addTracksToPlaylist: added ${trackUris.size} tracks to $playlistId")
        }

    /**
     * Removes tracks from a Spotify playlist via GQL mutation.
     * Requires the playlist-scoped [uid] for each item
     * (returned by fetchPlaylist in each content item).
     */
    suspend fun removeTracksFromPlaylist(
        playlistId: String,
        items: List<PlaylistItemRef>,
    ): Result<Unit> =
        runCatching {
            val vars = buildJsonObject {
                put("playlistUri", "spotify:playlist:$playlistId")
                putJsonArray("uids") {
                    items.forEach { item -> add(item.uid) }
                }
            }
            graphqlPost(
                operationName = "removeFromPlaylist",
                variables = vars,
            )
            log("D", "removeTracksFromPlaylist: removed ${items.size} items from $playlistId")
        }

    /**
     * Moves items within a Spotify playlist via GQL mutation.
     * [uids] are playlist-scoped item identifiers returned by fetchPlaylist.
     * [beforeUid] is the uid of the item the moved items should be placed before,
     * or null to move to the end of the playlist.
     */
    suspend fun moveItemsInPlaylist(
        playlistId: String,
        uids: List<String>,
        beforeUid: String?,
    ): Result<Unit> =
        runCatching {
            val vars = buildJsonObject {
                put("playlistUri", "spotify:playlist:$playlistId")
                putJsonArray("uids") {
                    uids.forEach { add(it) }
                }
                putJsonObject("newPosition") {
                    if (beforeUid != null) {
                        put("moveType", "BEFORE_UID")
                        put("fromUid", beforeUid)
                    } else {
                        put("moveType", "BOTTOM_OF_PLAYLIST")
                        put("fromUid", JsonNull)
                    }
                }
            }
            graphqlPost(
                operationName = "moveItemsInPlaylist",
                variables = vars,
            )
            log("D", "moveItemsInPlaylist: moved ${uids.size} items (before=$beforeUid) in $playlistId")
        }

    /**
     * Renames a playlist and/or updates its description via GQL mutation.
     */
    /**
     * Creates a playlist in the user's library and returns its id. Through the public REST API with
     * the web player's token; Spotify may refuse it (then the error says so and nothing is created).
     */
    suspend fun createPlaylist(name: String, description: String = ""): Result<String> =
        runCatching {
            val token = currentToken() ?: throw SpotifyException(401, "Not authenticated")
            val body = buildJsonObject {
                put("name", name)
                put("description", description)
                put("public", false)
            }
            val response = restClient.post("me/playlists") {
                header("Authorization", "Bearer $token")
                setBody(TextContent(body.toString(), ContentType.Application.Json))
            }
            log("D", "REST POST me/playlists -> ${response.status.value}")
            if (response.status.value !in 200..299) {
                throw SpotifyException(response.status.value, "Spotify refused to create the playlist (${response.status.value})")
            }
            json.parseToJsonElement(response.bodyAsText()).jsonObject.str("id")
                ?: throw SpotifyException(500, "No playlist id in the answer")
        }

    suspend fun editPlaylistAttributes(
        playlistId: String,
        newName: String? = null,
        newDescription: String? = null,
    ): Result<Unit> =
        runCatching {
            val vars = buildJsonObject {
                put("playlistUri", "spotify:playlist:$playlistId")
                if (newName != null) put("newName", newName)
                if (newDescription != null) put("newDescription", newDescription)
            }
            graphqlPost(
                operationName = "editPlaylistAttributes",
                variables = vars,
            )
            log("D", "editPlaylistAttributes: updated $playlistId (name=$newName)")
        }

    /**
     * Reference to a specific item inside a playlist, needed for removal/reorder.
     */
    data class PlaylistItemRef(
        val uri: String,
        val uid: String,
    )

    // ── Liked Songs (GQL: fetchLibraryTracks) ───────────────────────────

    // Respect Retry-After across concurrent library readers and all pages of me/tracks.
    private val likedRestResumeMs = java.util.concurrent.atomic.AtomicLong()

    suspend fun likedSongs(
        limit: Int = 50,
        offset: Int = 0,
    ): Result<SpotifyPaging<SpotifySavedTrack>> =
        runCatching {
            if (System.currentTimeMillis() < likedRestResumeMs.get()) throw SpotifyException(429, "Liked tracks REST cooldown")
            authenticatedGet<SpotifyPaging<SpotifySavedTrack>>("me/tracks?limit=$limit&offset=$offset", failFastOn429 = true)
        }.recoverCatching { failure ->
            if (failure is kotlinx.coroutines.CancellationException) throw failure
            if (failure is SpotifyException && failure.retryAfterSec > 0) {
                val until = System.currentTimeMillis() + failure.retryAfterSec * 1000L
                likedRestResumeMs.updateAndGet { maxOf(it, until) }
            }
            val vars =
                buildJsonObject {
                    put("offset", offset)
                    put("limit", limit)
                }

            val response =
                graphqlPost(
                    operationName = "fetchLibraryTracks",
                    variables = vars,
                )

            val tracksData =
                response.obj("data")?.obj("me")?.obj("library")?.obj("tracks")
                    ?: throw SpotifyException(500, "Invalid fetchLibraryTracks response")

            val savedTracks =
                tracksData.arr("items")?.mapNotNull { elem ->
                    val addedAt = elem.jsonObject.obj("addedAt")?.str("isoString")
                        ?: elem.jsonObject.str("addedAt")
                        ?: elem.jsonObject.str("added_at")
                    val trackWrapper = elem.jsonObject.obj("track") ?: return@mapNotNull null
                    val trackData = trackWrapper.obj("data") ?: return@mapNotNull null
                    val wrapperUri = trackWrapper.str("_uri") ?: trackWrapper.str("uri")
                    SpotifySavedTrack(
                        addedAt = addedAt,
                        track = parseGqlTrack(trackData, uriOverride = wrapperUri),
                    )
                } ?: emptyList()

            val sent = tracksData.arr("items")?.size ?: 0
            if (savedTracks.size < sent) {
                log("W", "fetchLibraryTracks: offset $offset — ${sent - savedTracks.size} of $sent liked tracks came without data")
            }
            SpotifyPaging(
                items = savedTracks,
                total = tracksData.int("totalCount") ?: 0,
                limit = limit,
                offset = offset,
            )
        }

    // ── Library Mutations (GQL: addToLibrary / removeFromLibrary) ──────

    /**
     * Saves tracks/albums/playlists to the user's Spotify library (like).
     * @param uris Full Spotify URIs, e.g. `["spotify:track:abc123"]`.
     */
    suspend fun addToLibrary(uris: List<String>): Result<Unit> =
        runCatching {
            val vars = buildJsonObject {
                putJsonArray("libraryItemUris") {
                    uris.forEach { add(it) }
                }
            }
            graphqlPost(
                operationName = "addToLibrary",
                variables = vars,
            )
            log("D", "addToLibrary: added ${uris.size} items")
        }

    /**
     * Removes tracks/albums/playlists from the user's Spotify library (unlike).
     * @param uris Full Spotify URIs, e.g. `["spotify:track:abc123"]`.
     */
    suspend fun removeFromLibrary(uris: List<String>): Result<Unit> =
        runCatching {
            val vars = buildJsonObject {
                putJsonArray("libraryItemUris") {
                    uris.forEach { add(it) }
                }
            }
            graphqlPost(
                operationName = "removeFromLibrary",
                variables = vars,
            )
            log("D", "removeFromLibrary: removed ${uris.size} items")
        }

    // ── Top tracks and artists (GQL: userTopContent) ────────────────────
    //
    // The public REST me/top answers 429 to every call: the web player's client id is limited for
    // everyone at once, whatever the wait. The web player's own profile page ("top this month") asks
    // pathfinder's userTopContent instead, which works like the library queries. Ranges: SHORT_TERM
    // (four weeks), MID_TERM (half a year), LONG_TERM (all time); up to 100 a call.

    private fun gqlTimeRange(timeRange: String): String = when (timeRange) {
        "long_term" -> "LONG_TERM"
        "medium_term" -> "MID_TERM"
        else -> "SHORT_TERM"
    }

    private suspend fun userTopContent(timeRange: String, limit: Int, artists: Boolean): JsonObject {
        val input = buildJsonObject {
            put("offset", 0)
            put("limit", limit.coerceIn(1, 100))
            put("sortBy", "AFFINITY")
            put("timeRange", gqlTimeRange(timeRange))
        }
        val variables = buildJsonObject {
            put("includeTopArtists", artists)
            put("topArtistsInput", input)
            put("includeTopTracks", !artists)
            put("topTracksInput", input)
        }
        val call = suspend { graphqlPost(operationName = "userTopContent", variables = variables) }
        val response = try {
            call()
        } catch (e: SpotifyException) {
            // A new web player build renamed the query: its current id is read from the player itself.
            if (e.statusCode != 412) throw e
            val fresh = scrapeUserTopContentHash() ?: throw e
            log("W", "GQL userTopContent: new hash from the web player")
            SpotifyHashProvider.updateHashes(
                mapOf("userTopContent" to SpotifyHashProvider.RemoteHashEntry(fresh)),
                SpotifyHashProvider.HashSource.REMOTE,
            )
            call()
        }
        return response.obj("data")?.obj("me")?.obj("profile")
            ?: throw SpotifyException(500, "Invalid userTopContent response")
    }

    /**
     * The userTopContent query id from the web player: it lives in the profile page's lazily loaded
     * chunk (xpui-routes-profile.<hash>.js), named in the main web-player script.
     */
    private suspend fun scrapeUserTopContentHash(): String? = runCatching {
        val browser = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0 Safari/537.36"
        suspend fun text(url: String): String = webClient.get(url) { header("User-Agent", browser) }.bodyAsText()
        val base = "https://open.spotifycdn.com/cdn/build/web-player/"
        val page = text("https://open.spotify.com/")
        val main = Regex("""web-player/(web-player\.[0-9a-f]+\.js)""").find(page)?.groupValues?.get(1) ?: return@runCatching null
        val script = text(base + main)
        val chunkId = Regex("""(\d+):"xpui-routes-profile"""").find(script)?.groupValues?.get(1) ?: return@runCatching null
        val idPattern = Regex("""[,{]$chunkId:"([0-9a-f]{8})"""")
        idPattern.findAll(script).map { it.groupValues[1] }.distinct().firstNotNullOfOrNull { h ->
            runCatching { text("${base}xpui-routes-profile.$h.js") }.getOrNull()
                ?.let { Regex(""""userTopContent","query","([0-9a-f]{64})"""").find(it)?.groupValues?.get(1) }
        }
    }.getOrNull()

    suspend fun topTracks(
        timeRange: String = "medium_term",
        limit: Int = 50,
        offset: Int = 0,
    ): Result<SpotifyPaging<SpotifyTrack>> =
        runCatching {
            val page = userTopContent(timeRange, limit, artists = false).obj("topTracks")
            val items = page?.arr("items")?.mapNotNull { elem ->
                val data = elem.jsonObject.obj("data") ?: return@mapNotNull null
                if (data.str("__typename") != "Track") return@mapNotNull null
                parseGqlTrack(data)
            } ?: emptyList()
            SpotifyPaging(items = items, total = page?.int("totalCount") ?: items.size, limit = limit, offset = offset)
        }

    suspend fun topArtists(
        timeRange: String = "medium_term",
        limit: Int = 50,
        offset: Int = 0,
    ): Result<SpotifyPaging<SpotifyArtist>> =
        runCatching {
            val page = userTopContent(timeRange, limit, artists = true).obj("topArtists")
            val items = page?.arr("items")?.mapNotNull { elem ->
                val data = elem.jsonObject.obj("data") ?: return@mapNotNull null
                if (data.str("__typename") != "Artist") return@mapNotNull null
                val uri = data.str("uri") ?: return@mapNotNull null
                SpotifyArtist(
                    id = uri.substringAfterLast(":"),
                    name = data.obj("profile")?.str("name") ?: "",
                    images = parseGqlImages(data.obj("visuals")?.obj("avatarImage")?.arr("sources")),
                    uri = uri,
                )
            } ?: emptyList()
            SpotifyPaging(items = items, total = page?.int("totalCount") ?: items.size, limit = limit, offset = offset)
        }

    // ── Search (GQL: searchDesktop) ─────────────────────────────────────

    suspend fun search(
        query: String,
        types: List<String> = listOf("track"),
        limit: Int = 20,
        offset: Int = 0,
    ): Result<SpotifySearchResult> =
        runCatching {
            val vars =
                buildJsonObject {
                    put("searchTerm", query)
                    put("offset", offset)
                    put("limit", limit)
                    put("numberOfTopResults", 5)
                    put("includeAudiobooks", false)
                    put("includeArtistHasConcertsField", false)
                    put("includePreReleases", false)
                    put("includeLocalConcertsField", false)
                    put("includeAuthors", false)
                }

            val response =
                graphqlPost(
                    operationName = "searchDesktop",
                    variables = vars,
                )

            val searchData =
                response.obj("data")?.obj("searchV2")
                    ?: throw SpotifyException(500, "Invalid searchDesktop response")

            val tracksSection = searchData.obj("tracksV2")
            val trackItems =
                tracksSection?.arr("items")?.mapNotNull { elem ->
                    val itemWrapper = elem.jsonObject.obj("item") ?: return@mapNotNull null
                    if (itemWrapper.str("__typename") != "TrackResponseWrapper") return@mapNotNull null
                    val data = itemWrapper.obj("data") ?: return@mapNotNull null
                    if (data.str("__typename") != "Track") return@mapNotNull null
                    val wrapperUri = itemWrapper.str("_uri") ?: itemWrapper.str("uri")
                    parseGqlTrack(data, uriOverride = wrapperUri)
                } ?: emptyList()

            val albumsSection = searchData.obj("albumsV2")
            val albumItems =
                albumsSection?.arr("items")?.mapNotNull { elem ->
                    val wrapper = elem.jsonObject
                    if (wrapper.str("__typename") != "AlbumResponseWrapper") return@mapNotNull null
                    val data = wrapper.obj("data") ?: return@mapNotNull null
                    if (data.str("__typename") != "Album") return@mapNotNull null
                    parseGqlSearchAlbum(data)
                } ?: emptyList()

            val artistsSection = searchData.obj("artists")
            val artistItems =
                artistsSection?.arr("items")?.mapNotNull { elem ->
                    val wrapper = elem.jsonObject
                    if (wrapper.str("__typename") != "ArtistResponseWrapper") return@mapNotNull null
                    val data = wrapper.obj("data") ?: return@mapNotNull null
                    if (data.str("__typename") != "Artist") return@mapNotNull null
                    parseGqlSearchArtist(data)
                } ?: emptyList()

            val playlistsSection = searchData.obj("playlists")
            val playlistItems =
                playlistsSection?.arr("items")?.mapNotNull { elem ->
                    val wrapper = elem.jsonObject
                    if (wrapper.str("__typename") != "PlaylistResponseWrapper") return@mapNotNull null
                    val data = wrapper.obj("data") ?: return@mapNotNull null
                    if (data.str("__typename") != "Playlist") return@mapNotNull null
                    parseGqlSearchPlaylist(data)
                } ?: emptyList()

            SpotifySearchResult(
                tracks =
                    SpotifyPaging(
                        items = trackItems,
                        total = tracksSection?.int("totalCount") ?: 0,
                        limit = limit,
                        offset = offset,
                    ),
                albums =
                    if (albumItems.isNotEmpty()) {
                        SpotifyPaging(items = albumItems, total = albumsSection?.int("totalCount") ?: 0, limit = limit, offset = offset)
                    } else {
                        null
                    },
                artists =
                    if (artistItems.isNotEmpty()) {
                        SpotifyPaging(items = artistItems, total = artistsSection?.int("totalCount") ?: 0, limit = limit, offset = offset)
                    } else {
                        null
                    },
                playlists =
                    if (playlistItems.isNotEmpty()) {
                        SpotifyPaging(items = playlistItems, total = playlistsSection?.int("totalCount") ?: 0, limit = limit, offset = offset)
                    } else {
                        null
                    },
            )
        }

    private fun parseGqlSearchAlbum(data: JsonObject): SpotifyAlbum {
        val uri = data.str("uri") ?: ""
        return SpotifyAlbum(
            id = uri.substringAfterLast(":"),
            name = data.str("name") ?: "",
            albumType = data.str("type")?.lowercase(),
            artists =
                data.obj("artists")?.arr("items")?.mapNotNull {
                    parseGqlSimpleArtist(it.jsonObject)
                } ?: emptyList(),
            images = parseGqlImages(data.obj("coverArt")?.arr("sources")),
            releaseDate = data.obj("date")?.int("year")?.toString(),
            uri = uri.ifEmpty { null },
        )
    }

    private fun parseGqlSearchArtist(data: JsonObject): SpotifyArtist {
        val uri = data.str("uri") ?: ""
        return SpotifyArtist(
            id = uri.substringAfterLast(":"),
            name = data.obj("profile")?.str("name") ?: "",
            images = parseGqlImages(data.obj("visuals")?.obj("avatarImage")?.arr("sources")),
            uri = uri.ifEmpty { null },
        )
    }

    private fun parseGqlSearchPlaylist(data: JsonObject): SpotifyPlaylist {
        val uri = data.str("uri") ?: ""
        val ownerData = data.obj("ownerV2")?.obj("data")
        val ownerUri = ownerData?.str("uri") ?: ""

        return SpotifyPlaylist(
            id = uri.substringAfterLast(":"),
            name = data.str("name") ?: "",
            description = data.str("description"),
            images = parseGqlPlaylistImages(data.obj("images")),
            owner =
                SpotifyPlaylistOwner(
                    id = ownerUri.substringAfterLast(":"),
                    displayName = ownerData?.str("name"),
                    uri = ownerUri.ifEmpty { null },
                ),
            uri = uri.ifEmpty { null },
        )
    }

    // ── Browse: New Releases (GQL: queryWhatsNewFeed) ───────────────────

    suspend fun newReleases(
        limit: Int = 20,
        offset: Int = 0,
    ): Result<NewReleasesResponse> =
        runCatching {
            val vars =
                buildJsonObject {
                    put("offset", offset)
                    put("limit", limit)
                    put("onlyUnPlayedItems", false)
                    putJsonArray("includedContentTypes") { add("ALBUM") }
                }

            val response =
                graphqlPost(
                    operationName = "queryWhatsNewFeed",
                    variables = vars,
                )

            val feedData =
                response.obj("data")?.obj("whatsNewFeedItems")
                    ?: throw SpotifyException(500, "Invalid queryWhatsNewFeed response")

            val pagingInfo = feedData.obj("pagingInfo")

            val albums =
                feedData.arr("items")?.mapNotNull { elem ->
                    val content = elem.jsonObject.obj("content") ?: return@mapNotNull null
                    if (content.str("__typename") != "AlbumResponseWrapper") return@mapNotNull null
                    val data = content.obj("data") ?: return@mapNotNull null
                    if (data.str("__typename") != "Album") return@mapNotNull null

                    val uri = data.str("uri") ?: return@mapNotNull null
                    SpotifyAlbum(
                        id = uri.substringAfterLast(":"),
                        name = data.str("name") ?: "",
                        albumType = data.str("albumType")?.lowercase(),
                        artists =
                            data.obj("artists")?.arr("items")?.mapNotNull {
                                parseGqlSimpleArtist(it.jsonObject)
                            } ?: emptyList(),
                        images = parseGqlImages(data.obj("coverArt")?.arr("sources")),
                        releaseDate = data.obj("date")?.str("isoString"),
                        uri = uri,
                    )
                } ?: emptyList()

            NewReleasesResponse(
                albums =
                    SpotifyPaging(
                        items = albums,
                        total = feedData.int("totalCount") ?: 0,
                        limit = pagingInfo?.int("limit") ?: limit,
                        offset = pagingInfo?.int("offset") ?: offset,
                    ),
            )
        }

    // ── Home feed (GQL: home) ──────────────────────────────────────────
    //
    // Returns the fully personalized Spotify home: Daily Mix, Discover Weekly,
    // Release Radar, "Jump back in", "More like <artist>", daylist, etc.
    // Shape matches open.spotify.com landing page, one request for ~21 sections.

    suspend fun home(
        sectionItemsLimit: Int = 10,
        timeZone: String = java.util.TimeZone.getDefault().id,
        language: String? = null,
    ): Result<com.metrolist.spotify.models.SpotifyHomeFeed> =
        runCatching {
            log("D", "spotifyHome: GQL home() request — timeZone=$timeZone limit=$sectionItemsLimit")
            val vars =
                buildJsonObject {
                    put("homeEndUserIntegration", "INTEGRATION_WEB_PLAYER")
                    put("timeZone", timeZone)
                    put("sp_t", "")
                    put("facet", "")
                    put("sectionItemsLimit", sectionItemsLimit)
                    put("includeEpisodeContentRatingsV2", false)
                }

            val response =
                graphqlPost(
                    operationName = "home",
                    variables = vars,
                    language = language,
                )

            val homeData =
                response.obj("data")?.obj("home")
                    ?: run {
                        log("E", "spotifyHome: GQL response has no data.home — keys=${response.obj("data")?.keys}")
                        throw SpotifyException(500, "Invalid home response")
                    }

            val greeting = homeData.obj("greeting")?.str("transformedLabel")
            log("D", "spotifyHome: GQL home() OK greeting='$greeting'")

            val sectionElements =
                homeData.obj("sectionContainer")
                    ?.obj("sections")
                    ?.arr("items")
                    ?: run {
                        log("W", "spotifyHome: no sectionContainer.sections.items in response")
                        return@runCatching com.metrolist.spotify.models.SpotifyHomeFeed(
                            greeting = greeting,
                            sections = emptyList(),
                        )
                    }

            log("D", "spotifyHome: parsing ${sectionElements.size} raw sections")
            val sections =
                sectionElements.mapNotNull { elem ->
                    parseHomeSection(elem.jsonObject)
                }
            log("D", "spotifyHome: parsed ${sections.size}/${sectionElements.size} sections successfully")

            com.metrolist.spotify.models.SpotifyHomeFeed(
                greeting = greeting,
                sections = sections,
            )
        }

    private fun parseHomeSection(sectionObj: JsonObject): com.metrolist.spotify.models.SpotifyHomeFeedSection? {
        val sectionData = sectionObj.obj("data") ?: return null
        val typename = sectionData.str("__typename") ?: return null
        val titleObj = sectionData.obj("title")
        val title = titleObj?.str("transformedLabel")
            ?: titleObj?.str("translatedBaseText")
            ?: titleObj?.str("text")

        val sectionItems = sectionObj.obj("sectionItems")
        val totalCount = sectionItems?.int("totalCount") ?: 0
        val itemElements = sectionItems?.arr("items") ?: return null

        val items =
            itemElements.mapNotNull { itemElem ->
                parseHomeItem(itemElem.jsonObject)
            }

        if (items.isEmpty()) return null

        return com.metrolist.spotify.models.SpotifyHomeFeedSection(
            sectionUri = sectionObj.str("uri") ?: "",
            title = title,
            typename = typename,
            totalCount = totalCount,
            items = items,
        )
    }

    private fun parseHomeItem(itemObj: JsonObject): com.metrolist.spotify.models.SpotifyHomeFeedItem? {
        val content = itemObj.obj("content") ?: return null
        val wrapper = content.str("__typename") ?: return null
        val data = content.obj("data") ?: return null

        return when (wrapper) {
            "PlaylistResponseWrapper" -> parseHomePlaylist(data)
            "AlbumResponseWrapper" -> parseHomeAlbum(data)
            "ArtistResponseWrapper" -> parseHomeArtist(data)
            else -> null
        }
    }

    private fun parseHomePlaylist(data: JsonObject): com.metrolist.spotify.models.SpotifyHomeFeedItem.Playlist? {
        val uri = data.str("uri") ?: return null
        val imageItem = data.obj("images")?.arr("items")?.firstOrNull()?.jsonObject
        val imageUrl = imageItem?.arr("sources")?.firstOrNull()?.jsonObject?.str("url")
        val colorHex = imageItem?.obj("extractedColors")?.obj("colorDark")?.str("hex")
        val madeFor =
            data.arr("attributes")
                ?.firstOrNull { it.jsonObject.str("key") == "madeFor.username" }
                ?.jsonObject?.str("value")

        return com.metrolist.spotify.models.SpotifyHomeFeedItem.Playlist(
            uri = uri,
            id = uri.substringAfterLast(":"),
            name = data.str("name") ?: "",
            description = data.str("description"),
            format = data.str("format"),
            totalCount = data.obj("content")?.int("totalCount") ?: 0,
            imageUrl = imageUrl,
            extractedColorHex = colorHex,
            ownerName = data.obj("ownerV2")?.obj("data")?.str("name"),
            madeForUsername = madeFor,
        )
    }

    private fun parseHomeAlbum(data: JsonObject): com.metrolist.spotify.models.SpotifyHomeFeedItem.Album? {
        val uri = data.str("uri") ?: return null
        val artists =
            data.obj("artists")?.arr("items")?.mapNotNull {
                parseGqlSimpleArtist(it.jsonObject)
            } ?: emptyList()
        val imageUrl =
            data.obj("coverArt")?.arr("sources")?.firstOrNull()?.jsonObject?.str("url")

        return com.metrolist.spotify.models.SpotifyHomeFeedItem.Album(
            uri = uri,
            id = uri.substringAfterLast(":"),
            name = data.str("name") ?: "",
            albumType = data.str("type")?.lowercase(),
            artists = artists,
            imageUrl = imageUrl,
        )
    }

    private fun parseHomeArtist(data: JsonObject): com.metrolist.spotify.models.SpotifyHomeFeedItem.Artist? {
        val uri = data.str("uri") ?: return null
        val profile = data.obj("profile")
        val imageUrl =
            data.obj("visuals")?.obj("avatarImage")
                ?.arr("sources")?.firstOrNull()?.jsonObject?.str("url")
        return com.metrolist.spotify.models.SpotifyHomeFeedItem.Artist(
            uri = uri,
            id = uri.substringAfterLast(":"),
            name = profile?.str("name") ?: "",
            imageUrl = imageUrl,
        )
    }

    // ── Albums (GQL: getAlbum) ──────────────────────────────────────────

    suspend fun album(albumId: String): Result<SpotifyAlbum> =
        runCatching {
            val vars =
                buildJsonObject {
                    put("uri", "spotify:album:$albumId")
                    put("locale", "")
                    put("offset", 0)
                    put("limit", 50)
                }

            val response =
                graphqlPost(
                    operationName = "getAlbum",
                    variables = vars,
                )

            val albumData =
                response.obj("data")?.obj("albumUnion")
                    ?: throw SpotifyException(500, "Invalid getAlbum response")

            val artists =
                albumData.obj("artists")?.arr("items")?.mapNotNull {
                    parseGqlSimpleArtist(it.jsonObject)
                } ?: emptyList()

            val albumImages = parseGqlImages(albumData.obj("coverArt")?.arr("sources"))

            val albumSimple =
                SpotifySimpleAlbum(
                    id = albumId,
                    name = albumData.str("name") ?: "",
                    images = albumImages,
                    releaseDate = albumData.obj("date")?.str("isoString"),
                    albumType = albumData.str("type")?.lowercase(),
                    artists = artists,
                    uri = "spotify:album:$albumId",
                )

            val tracksData = albumData.obj("tracksV2")
            val trackItems =
                tracksData?.arr("items")?.mapNotNull { elem ->
                    val trackObj = elem.jsonObject.obj("track") ?: return@mapNotNull null
                    parseGqlTrack(trackObj, albumOverride = albumSimple)
                } ?: emptyList()

            SpotifyAlbum(
                id = albumId,
                name = albumData.str("name") ?: "",
                albumType = albumData.str("type")?.lowercase(),
                artists = artists,
                images = albumImages,
                releaseDate = albumData.obj("date")?.str("isoString"),
                totalTracks = tracksData?.int("totalCount") ?: 0,
                tracks = SpotifyPaging(items = trackItems, total = tracksData?.int("totalCount") ?: 0),
                uri = "spotify:album:$albumId",
            )
        }

    // ── Artists (GQL: queryArtistOverview) ───────────────────────────────

    /**
     * What is read from an artist's queryArtistOverview, parsed once: the profile, the discography,
     * "appears on", the popular tracks and the related artists. Kept instead of the response: the
     * parsed JSON tree of an overview (headers, galleries, merch, concerts, playlists, videos and
     * the whole discography) is megabytes, and the hundreds the recommendations read filled the
     * 256 MB heap — endless GC (the UI and the sound stuttering), then OutOfMemoryError. These
     * objects are a small fraction of that, so enough of them are kept for the recommendations not
     * to fetch the same artists again round after round (which made Spotify's gateway answer 500).
     */
    private class ArtistOverview(
        val artist: SpotifyArtist,
        val discography: ArtistDiscography,
        val appearsOn: List<SpotifyAlbum>,
        val topTracks: List<SpotifyTrack>,
        val related: List<SpotifyArtist>,
    )

    private val artistOverviewCache = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, ArtistOverview>>()

    /** Overviews being fetched now: a second caller for the same artist waits for that answer. */
    private val artistOverviewInFlight = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.CompletableDeferred<ArtistOverview>>()

    /**
     * At most a few overview queries at once. The recommendations asked for dozens in one burst
     * (related artists, then each one's top tracks, round after round) and Spotify's gateway
     * answered 500 / "connection closed" for the lot, the music standing silent meanwhile.
     */
    private val artistOverviewGate = kotlinx.coroutines.sync.Semaphore(ARTIST_OVERVIEW_PARALLEL)

    private suspend fun artistOverview(artistId: String): ArtistOverview {
        val now = System.currentTimeMillis()
        artistOverviewCache[artistId]?.takeIf { now - it.first < ARTIST_OVERVIEW_TTL_MS }?.let { return it.second }
        // The oldest go first once full (not all at once: a round of recommendations alone reads
        // dozens, and dropping everything made every round fetch the same artists again).
        if (artistOverviewCache.size > ARTIST_OVERVIEW_CACHE_MAX) {
            artistOverviewCache.entries.sortedBy { it.value.first }
                .take(artistOverviewCache.size - ARTIST_OVERVIEW_CACHE_MAX + ARTIST_OVERVIEW_CACHE_MAX / 4)
                .forEach { artistOverviewCache.remove(it.key) }
        }
        val mine = kotlinx.coroutines.CompletableDeferred<ArtistOverview>()
        val running = artistOverviewInFlight.putIfAbsent(artistId, mine)
        if (running != null) return running.await()
        return try {
            artistOverviewGate.withPermit { fetchArtistOverview(artistId) }
                .also { overview ->
                    artistOverviewCache[artistId] = System.currentTimeMillis() to overview
                    mine.complete(overview)
                }
        } catch (e: Throwable) {
            mine.completeExceptionally(e)
            throw e
        } finally {
            artistOverviewInFlight.remove(artistId, mine)
        }
    }

    private const val ARTIST_OVERVIEW_PARALLEL = 4
    private const val ARTIST_OVERVIEW_TTL_MS = 30 * 60 * 1000L

    /** Parsed overviews are small: this keeps several rounds of recommendations without a refetch. */
    internal fun usablePartialOverview(operation: String, response: JsonObject): Boolean {
        val data = response.obj("data") ?: return false
        val errors = response.arr("errors")?.takeIf { it.isNotEmpty() } ?: return false
        if (!errors.all {
            val message = (it as? JsonObject)?.str("message").orEmpty()
            message.contains("/discography/popularReleasesAlbums)") &&
                (message.contains("(/artistUnion/") || message.contains("(/albumUnion/moreAlbumsByArtist/"))
        }) return false
        return when (operation) {
            "queryArtistOverview" -> !data.obj("artistUnion")?.obj("profile")?.str("name").isNullOrBlank()
            "getAlbum" -> {
                val album = data.obj("albumUnion") ?: return false
                !album.str("name").isNullOrBlank() && !album.obj("tracksV2")?.arr("items").isNullOrEmpty()
            }
            else -> false
        }
    }

    private const val ARTIST_OVERVIEW_CACHE_MAX = 300

    private suspend fun fetchArtistOverview(artistId: String): ArtistOverview {
        val response =
            graphqlPost(
                operationName = "queryArtistOverview",
                variables = buildJsonObject {
                    put("uri", "spotify:artist:$artistId")
                    put("locale", "")
                },
            )
        val union = response.obj("data")?.obj("artistUnion")
            ?: throw SpotifyException(500, "Invalid queryArtistOverview response")
        return parseArtistOverview(artistId, union)
    }

    internal fun upcomingReleases(union: JsonObject): List<SpotifyAlbum> {
        val today = java.time.LocalDate.now().toString()
        val found = mutableListOf<SpotifyAlbum>()
        fun collect(node: JsonObject, depth: Int) {
            if (depth > 5) return
            val data = node.obj("album") ?: node.obj("release") ?: node
            val date = data.obj("date") ?: data.obj("releaseDate") ?: node.obj("releaseDate")
            val day = date?.str("isoString")?.take(10) ?: gqlReleaseDate(date)
                ?: data.str("releaseDate")?.take(10) ?: node.str("releaseDate")?.take(10)
            val release = parseGqlRelease(data, "album")
            if (release != null && (day == null || day.length < 10 || day > today)) {
                found += release.copy(releaseDate = day)
            }
            listOf("items", "releases", "data", "preRelease", "prerelease", "content").forEach { key ->
                node.obj(key)?.let { collect(it, depth + 1) }
                node.arr(key)?.filterIsInstance<JsonObject>()?.forEach { collect(it, depth + 1) }
            }
        }
        listOfNotNull(union, union.obj("discography"), union.obj("profile"), union.obj("relatedContent")).forEach { parent ->
            parent.keys.filter { it.lowercase() in setOf("prerelease", "prereleases", "upcomingrelease", "upcomingreleases") }.forEach { key ->
                parent.obj(key)?.let { collect(it, 0) }
                parent.arr(key)?.filterIsInstance<JsonObject>()?.forEach { collect(it, 0) }
            }
        }
        return found.distinctBy { it.id }.sortedBy { it.releaseDate }
    }

    private fun parseArtistOverview(artistId: String, union: JsonObject): ArtistOverview {
        val artist = SpotifyArtist(
            id = artistId,
            name = union.obj("profile")?.str("name") ?: "",
            images = parseGqlImages(union.obj("visuals")?.obj("avatarImage")?.arr("sources")),
            uri = "spotify:artist:$artistId",
            monthlyListeners = union.obj("stats")?.int("monthlyListeners")?.toLong(),
        )

        val disco = union.obj("discography")
        fun parseGroup(key: String, type: String): List<SpotifyAlbum> =
            disco?.obj(key)?.arr("items")?.mapNotNull { elem ->
                // Each discography item wraps a `releases.items[]` list; take the primary release.
                val release = elem.jsonObject.obj("releases")?.arr("items")
                    ?.firstOrNull()?.jsonObject
                    ?: elem.jsonObject // some payloads inline the release directly
                parseGqlRelease(release, type)
            }?.distinctBy { it.id } ?: emptyList()
        val discography = ArtistDiscography(
            upcoming = upcomingReleases(union),
            albums = parseGroup("albums", "album"),
            singles = parseGroup("singles", "single"),
            compilations = parseGroup("compilations", "compilation"),
            latest = disco?.obj("latest")?.let { parseGqlRelease(it, it.str("type")?.lowercase() ?: "album") },
        )

        // Releases of OTHER artists the artist appears on; their artists are kept so a row can say
        // whose release it is.
        val appearsOn = union.obj("relatedContent")?.obj("appearsOn")?.arr("items").orEmpty().mapNotNull { elem ->
            val release = elem.jsonObject.obj("releases")?.arr("items")?.firstOrNull()?.jsonObject
                ?: elem.jsonObject
            val type = release.str("type")?.lowercase() ?: "album"
            val album = parseGqlRelease(release, type) ?: return@mapNotNull null
            val artists = release.obj("artists")?.arr("items")?.mapNotNull { parseGqlSimpleArtist(it.jsonObject) }.orEmpty()
            album.copy(artists = artists)
        }.distinctBy { it.id }

        val topTracks = disco?.obj("topTracks")?.arr("items").orEmpty().mapNotNull { elem ->
            val trackObj = elem.jsonObject.obj("track") ?: return@mapNotNull null
            parseGqlTrack(trackObj)
        }

        // From the overview: the rate-limited REST /related-artists endpoint is never needed.
        val related = union.obj("relatedContent")?.obj("relatedArtists")?.arr("items").orEmpty().mapNotNull { elem ->
            val uri = elem.jsonObject.str("uri") ?: return@mapNotNull null
            val name = elem.jsonObject.obj("profile")?.str("name") ?: return@mapNotNull null
            val images = parseGqlImages(elem.jsonObject.obj("visuals")?.obj("avatarImage")?.arr("sources"))
            SpotifyArtist(id = uri.substringAfterLast(":"), name = name, images = images, uri = uri)
        }

        return ArtistOverview(artist, discography, appearsOn, topTracks, related)
    }

    suspend fun artist(artistId: String): Result<SpotifyArtist> =
        runCatching { artistOverview(artistId).artist }

    /**
     * The artist's releases via REST (/v1/artists/{id}/albums). Carries `album_type` so callers can
     * show real albums separately from singles/EPs/compilations. De-duplicated by id (Spotify lists
     * the same release under multiple groups).
     */
    suspend fun artistAlbums(
        artistId: String,
        limit: Int = 50,
        offset: Int = 0,
    ): Result<List<SpotifyAlbum>> =
        runCatching {
            // No market filter: Spotify's `market` param hides releases not licensed in that country,
            // which was dropping real albums (e.g. region-limited or newer releases). We want the
            // artist's full discography regardless of market.
            authenticatedGet<SpotifyPaging<SpotifyAlbum>>(
                "artists/$artistId/albums?include_groups=album,single,compilation&limit=$limit&offset=$offset",
            ).items.distinctBy { it.id }
        }

    /**
     * The artist's full discography from the same queryArtistOverview that powers [artist] and
     * [artistTopTracks]. The reliable source: the REST /artists/{id}/albums endpoint was silently
     * returning nothing for some artists. Groups are returned separately so "Albums" means albums.
     */
    suspend fun artistDiscography(artistId: String): Result<ArtistDiscography> =
        runCatching { artistOverview(artistId).discography }

    /**
     * Releases of OTHER artists the artist appears on (features, collaborations, compilations) —
     * Spotify's "Appears On" (relatedContent.appearsOn of the overview).
     */
    suspend fun artistAppearsOn(artistId: String): Result<List<SpotifyAlbum>> =
        runCatching { artistOverview(artistId).appearsOn }

    @Suppress("UNUSED_PARAMETER")
    suspend fun artistTopTracks(
        artistId: String,
        market: String = "US",
    ): Result<ArtistTopTracksResponse> =
        runCatching { ArtistTopTracksResponse(tracks = artistOverview(artistId).topTracks) }

    /** Related artists from the overview (avoids the rate-limited REST /related-artists endpoint). */
    suspend fun artistRelatedArtists(artistId: String): Result<List<SpotifyArtist>> =
        runCatching { artistOverview(artistId).related }

    fun isAuthenticated(): Boolean = accessToken != null
}

@kotlinx.serialization.Serializable
data class ArtistTopTracksResponse(
    val tracks: List<SpotifyTrack> = emptyList(),
)

/** An artist's releases grouped by type, parsed from the queryArtistOverview discography. */
@kotlinx.serialization.Serializable
data class ArtistDiscography(
    val upcoming: List<SpotifyAlbum> = emptyList(),
    val albums: List<SpotifyAlbum> = emptyList(),
    val singles: List<SpotifyAlbum> = emptyList(),
    val compilations: List<SpotifyAlbum> = emptyList(),
    /** The newest release, whatever its kind (Spotify names it apart from the groups). */
    val latest: SpotifyAlbum? = null,
)

@kotlinx.serialization.Serializable
data class NewReleasesResponse(
    val albums: SpotifyPaging<SpotifyAlbum>? = null,
)
