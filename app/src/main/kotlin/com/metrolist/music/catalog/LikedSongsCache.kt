/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.catalog

import com.metrolist.spotify.models.SpotifyTrack
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.encodeToStream
import java.io.File

/**
 * The whole Liked Songs list of the connected account, kept in memory and on disk. Opening the
 * screen used to fetch every page again (80 requests for 4000 tracks), each time: now the last list
 * shows at once and the account is only asked whether it changed.
 */
@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
object LikedSongsCache {
    /** Younger than this, the list is shown without asking the account at all. */
    const val FRESH_MS = 10 * 60_000L

    @Serializable
    private data class Snapshot(
        val total: Int,
        val tracks: List<SpotifyTrack>,
        /** Track id → when it was liked (ms), for the portrait's "new likes" and its calendar. */
        val added: Map<String, Long> = emptyMap(),
    )

    class Cached(val tracks: List<SpotifyTrack>, val total: Int, val ageMs: Long)

    internal data class Request(val account: String, val scope: String = "", val revision: Long = 0) {
        val key = if (account == "VK") "VK_$scope" else account

        fun current() = account != "VK" ||
            (scope.isNotEmpty() && scope == VkExclusions.accountScope() && revision == VkExclusions.revision)
    }

    internal fun request(account: String): Request =
        if (account == "VK") synchronized(VkExclusions) {
            Request(account, VkExclusions.accountScope(), VkExclusions.revision)
        } else Request(account)

    private class Entry(val key: String, val at: Long, val snapshot: Snapshot)

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }

    @Volatile
    private var memory: Entry? = null

    @Volatile
    private var dir: File? = null

    fun setDir(cacheDir: File) {
        dir = File(cacheDir, "library_cache").also { it.mkdirs() }
    }

    private fun fileOf(account: String) = dir?.let { File(it, "liked_${account.replace(Regex("[^A-Za-z0-9_-]"), "_")}.json") }

    fun get(account: String): Cached? = get(request(account))

    @Synchronized
    internal fun get(request: Request): Cached? {
        if (!request.current()) return null
        val entry = memory?.takeIf { it.key == request.key } ?: runCatching {
            val file = fileOf(request.key)?.takeIf { it.exists() } ?: return null
            Entry(request.key, file.lastModified(), file.inputStream().buffered().use { json.decodeFromStream(Snapshot.serializer(), it) })
                .also { memory = it }
        }.getOrNull() ?: return null
        return visible(entry).takeIf { request.current() }
    }

    private fun visible(entry: Entry): Cached {
        val s = entry.snapshot
        val tracks = if (entry.key.startsWith("VK_") && VkExclusions.entries.value.isNotEmpty())
            s.tracks.filterNot { VkExclusions.contains(it.id) } else s.tracks
        return Cached(tracks, (s.total - (s.tracks.size - tracks.size)).coerceAtLeast(tracks.size),
            System.currentTimeMillis() - entry.at)
    }

    /** Local likes and copies from another provider are not evidence of account taste. */
    fun recommendationTracks(source: com.metrolist.music.constants.MetadataSource): List<SpotifyTrack> =
        get(source.name)?.tracks.orEmpty().filter {
            !it.isLocal && it.id.isNotBlank() && Catalog.sourceOf(it.id) == source
        }

    /** The list in memory, without touching the disk: safe on the main thread. */
    fun peek(account: String): Cached? = peek(request(account))

    internal fun peek(request: Request): Cached? {
        if (!request.current()) return null
        val entry = memory?.takeIf { it.key == request.key } ?: return null
        return visible(entry).takeIf { request.current() }
    }

    fun put(account: String, tracks: List<SpotifyTrack>, total: Int, added: Map<String, Long>? = null) = put(request(account), tracks, total, added)

    @Synchronized
    internal fun put(request: Request, tracks: List<SpotifyTrack>, total: Int, added: Map<String, Long>? = null) {
        if (!request.current()) return
        // Dates not given this time (a partial update) are kept from the list before.
        val known = added ?: memory?.takeIf { it.key == request.key }?.snapshot?.added.orEmpty()
        val snapshot = Snapshot(total, tracks, known)
        save(request.key, snapshot, request)
    }

    private fun save(key: String, snapshot: Snapshot, request: Request? = null) {
        val entry = Entry(key, System.currentTimeMillis(), snapshot)
        if (key.startsWith("VK_")) {
            // Serialize publication with account / exclusion changes, never disk I/O.
            synchronized(VkExclusions) {
                if (key != "VK_${VkExclusions.accountScope()}" || request?.current() == false) return
                memory = entry
            }
        } else {
            memory = entry
        }
        // Streamed: the whole list as one string was a spike of megabytes on every save.
        runCatching { fileOf(key)?.outputStream()?.buffered()?.use { json.encodeToStream(Snapshot.serializer(), snapshot, it) } }
    }

    /** When each kept track was liked, as far as known. */
    fun addedAt(account: String): Map<String, Long> = addedAt(request(account))

    @Synchronized
    internal fun addedAt(request: Request): Map<String, Long> {
        if (!request.current()) return emptyMap()
        get(request) ?: return emptyMap()
        return memory?.takeIf { it.key == request.key }?.snapshot?.added.orEmpty()
    }

    /** The account said nothing changed: the list counts as fresh again. */
    fun touch(account: String) = touch(request(account))

    @Synchronized
    internal fun touch(request: Request) {
        if (!request.current()) return
        val entry = memory?.takeIf { it.key == request.key } ?: return
        memory = Entry(request.key, System.currentTimeMillis(), entry.snapshot)
        runCatching { fileOf(request.key)?.setLastModified(System.currentTimeMillis()) }
    }

    fun markVkStale() = markVkStale(request("VK"))

    @Synchronized
    internal fun markVkStale(request: Request) {
        memory?.takeIf { it.key == request.key }?.let { memory = Entry(it.key, 0L, it.snapshot) }
        runCatching { fileOf(request.key)?.setLastModified(1000L) }
    }

    /** A track was liked somewhere in the app: the next opening asks the account (one request). */
    @Synchronized
    fun markStale() {
        memory = memory?.let { Entry(it.key, 0L, it.snapshot) }
        dir?.listFiles { f -> f.name.startsWith("liked_") }?.forEach { it.setLastModified(1000L) }
    }

    /** A track was unliked: it leaves the kept list right away. */
    @Synchronized
    fun remove(trackId: String) {
        // Not read this run: the copy on disk is checked with the account on the next opening.
        val entry = memory ?: return markStale()
        if (entry.key.startsWith("VK_") && entry.key != "VK_${VkExclusions.accountScope()}") return
        val left = entry.snapshot.tracks.filterNot { it.id == trackId }
        if (left.size == entry.snapshot.tracks.size) return
        val snapshot = entry.snapshot.copy(tracks = left, total = (entry.snapshot.total - 1).coerceAtLeast(left.size))
        save(entry.key, snapshot)
    }
}
