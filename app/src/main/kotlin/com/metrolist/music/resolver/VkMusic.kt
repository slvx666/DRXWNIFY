/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.resolver

import androidx.datastore.preferences.core.edit
import com.metrolist.music.constants.VkAccessTokenKey
import com.metrolist.music.constants.VkUserIdKey
import com.metrolist.music.utils.dataStore
import kotlinx.coroutines.flow.first
import com.metrolist.music.catalog.VkExclusions
import com.metrolist.music.catalog.VkLibraryKey
import com.metrolist.music.resolver.providers.VkAudioProvider
import com.metrolist.music.resolver.providers.VkPlaylist
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

/**
 * VK albums and playlists for the UI: the account's own ones and the ones VK finds for a query.
 * Their tracks are ordinary source tracks ([SourceSearch]), so playing and downloading them needs
 * nothing VK-specific.
 */
object VkMusic {
    private val provider: VkAudioProvider?
        get() = AudioFallbackEngine.provider(AudioProviderId.VK) as? VkAudioProvider

    /** Signed in (own account or the shared test one) and switched on. */
    val isReady: Boolean
        get() = ResolverPreferences.isEnabled(AudioProviderId.VK) && provider?.isReady() == true

    /** The user's own VK account is linked: library, likes and saving work only then. */
    @Volatile
    var ownAccount: Boolean = false

    /** Playlists seen on screen, so a playlist page can be opened by its key alone. */
    private val known = ConcurrentHashMap<String, VkPlaylist>()

    fun remember(playlists: List<VkPlaylist>) {
        synchronized(VkExclusions) {
            if (!VkExclusions.restoring) playlists.forEach { known[it.key] = it }
        }
    }

    fun playlist(key: String): VkPlaylist? = if (VkExclusions.restoring) null else known[key]

    /**
     * Albums/playlists of other owners that the user added to their VK music, by the original's
     * key → the address of the user's copy (needed to remove it again).
     */
    private val savedCopies = ConcurrentHashMap<String, Pair<Long, Long>>()
    val savedKeys = kotlinx.coroutines.flow.MutableStateFlow<Set<String>>(emptySet())

    /** Bumped whenever the user's VK music changes here; open VK lists reload on it. */
    val libraryVersion = kotlinx.coroutines.flow.MutableStateFlow(0)

    /** Whether the user's own list was read at least once this session (so [savedKeys] is real). */
    @Volatile
    var libraryLoaded = false
        private set

    suspend fun myPlaylists(): Result<List<VkPlaylist>> = runCatching {
        val (session, vk) = synchronized(VkExclusions) {
            check(!VkExclusions.restoring && VkExclusions.accountScope().isNotEmpty()) { "VK account unavailable" }
            VkExclusions.session to (provider ?: error("VK is not connected"))
        }
        val list = vk.myPlaylists()
        synchronized(VkExclusions) {
            check(!VkExclusions.restoring && session == VkExclusions.session && provider === vk) { "VK account changed" }
            list.forEach { known[it.key] = it }
            savedCopies.clear()
            list.forEach { p ->
                if (p.libraryOwnerId != null && p.libraryId != null) savedCopies[p.key] = p.libraryOwnerId to p.libraryId
            }
            savedKeys.value = savedCopies.keys.toSet()
            libraryLoaded = true
        }
        list
    }

    /** The user's VK id (to tell their own playlists, which can't be "saved", from others'). */
    suspend fun myId(): Long? = runCatching {
        val (session, vk) = synchronized(VkExclusions) {
            if (VkExclusions.restoring) null else provider?.let { VkExclusions.session to it }
        } ?: return@runCatching null
        val id = vk.myId()
        synchronized(VkExclusions) {
            if (!VkExclusions.restoring && session == VkExclusions.session && provider === vk) id else null
        }
    }.getOrNull()

    /** Saves [playlist] to, or removes it from, the user's VK music; true when it is saved afterwards. */
    suspend fun toggleSaved(playlist: VkPlaylist): Result<Boolean> = runCatching {
        val (session, vk, copy) = synchronized(VkExclusions) {
            check(!VkExclusions.restoring && VkExclusions.accountScope().isNotEmpty()) { "VK account unavailable" }
            Triple(VkExclusions.session, provider ?: error("VK is not connected"), savedCopies[playlist.key])
        }
        val addedCopy = if (copy != null) {
            vk.unfollow(copy.first, copy.second)
            null
        } else {
            vk.follow(playlist)
        }
        val saved = synchronized(VkExclusions) {
            check(!VkExclusions.restoring && session == VkExclusions.session && provider === vk) { "VK account changed" }
            if (copy != null) savedCopies.remove(playlist.key) else savedCopies[playlist.key] = checkNotNull(addedCopy)
            savedKeys.value = savedCopies.keys.toSet()
            savedCopies.containsKey(playlist.key)
        }
        // Re-read the user's list: it holds the real address of the copy (needed to remove it
        // again), and every open Library → VK list refreshes from it.
        myPlaylists()
        synchronized(VkExclusions) {
            check(!VkExclusions.restoring && session == VkExclusions.session && provider === vk) { "VK account changed" }
            libraryVersion.value++
        }
        saved
    }

    suspend fun searchPlaylists(query: String): Result<List<VkPlaylist>> = runCatching {
        val (session, vk) = synchronized(VkExclusions) {
            check(!VkExclusions.restoring) { "VK account unavailable" }
            VkExclusions.session to (provider ?: error("VK is not connected"))
        }
        val list = vk.searchPlaylists(query)
        synchronized(VkExclusions) {
            check(!VkExclusions.restoring && session == VkExclusions.session && provider === vk) { "VK account changed" }
            list.forEach { known[it.key] = it }
        }
        list
    }

    /** The VK tab keeps the unfiltered read so an offline restore also updates it instantly. */
    internal suspend fun myTracksSnapshot(): Result<List<ProviderMatch>> = runCatching {
        val (session, vk) = synchronized(VkExclusions) {
            check(!VkExclusions.restoring && VkExclusions.accountScope().isNotEmpty()) { "VK account unavailable" }
            VkExclusions.session to (provider ?: error("VK is not connected"))
        }
        val tracks = vk.myTracks()
        check(!VkExclusions.restoring && session == VkExclusions.session && provider === vk) { "VK account changed" }
        tracks
    }

    suspend fun myTracks(): Result<List<ProviderMatch>> = myTracksSnapshot().map { tracks ->
        VkExclusions.visible(tracks) { "src:VK:" + it.trackId }
    }

    /** Tracks of albums/playlists opened recently: reopening one shows it at once (refreshed behind after a while). */
    private val trackCache = ConcurrentHashMap<String, Pair<Long, List<ProviderMatch>>>()

    /** The tracks of [playlist] already read, without asking VK. */
    fun cachedTracks(playlist: VkPlaylist): List<ProviderMatch>? = if (VkExclusions.restoring) null else trackCache[playlist.key]?.second

    suspend fun tracks(playlist: VkPlaylist, force: Boolean = false): Result<List<ProviderMatch>> = runCatching {
        val (session, vk, cached) = synchronized(VkExclusions) {
            check(!VkExclusions.restoring) { "VK account unavailable" }
            val hit = if (!force) {
                trackCache[playlist.key]?.takeIf { System.currentTimeMillis() - it.first < TRACKS_TTL_MS }?.second
            } else null
            Triple(VkExclusions.session, provider ?: error("VK is not connected"), hit)
        }
        if (cached != null) return@runCatching cached
        val list = vk.playlistTracks(playlist)
        synchronized(VkExclusions) {
            check(!VkExclusions.restoring && session == VkExclusions.session && provider === vk) { "VK account changed" }
            if (list.isNotEmpty()) trackCache[playlist.key] = System.currentTimeMillis() to list
        }
        list
    }

    private const val TRACKS_TTL_MS = 30 * 60_000L

    private val savedTrackMutex = Mutex()

    /** Serialize lookups and writes so concurrent likes with different access keys share a copy. */
    suspend fun setTrackSaved(context: android.content.Context, trackId: String, saved: Boolean): Result<Unit> =
        runCatching {
            val session = VkExclusions.session
            savedTrackMutex.withLock {
                val vk = synchronized(VkExclusions) {
                    check(!VkExclusions.restoring && VkExclusions.accountScope().isNotEmpty()) { "VK account unavailable" }
                    provider ?: error("VK is not connected")
                }
                val prefs = context.getSharedPreferences(SAVED_TRACKS_PREFS, android.content.Context.MODE_PRIVATE)
                val me = myOwnerId ?: vk.myId()?.takeIf { it > 0 } ?: error("VK account unavailable")
                val base = VkLibraryKey.baseOfRaw(trackId) ?: error("Invalid VK track")
                val own = base.substringBefore('_').toLong() == me
                fun checkAccount() {
                    val scope = VkExclusions.accountScope()
                    check(!VkExclusions.restoring && session == VkExclusions.session && provider === vk &&
                        (scope == "v1:local:" || VkLibraryKey.userOf(scope) == me) &&
                        (myOwnerId == null || myOwnerId == me)
                    ) { "VK account changed" }
                }

                val links = prefs.all.mapNotNull { (key, value) ->
                    val copy = VkLibraryKey.ownedCopy(value, me) ?: return@mapNotNull null
                    val original = VkLibraryKey.baseOfRaw(key) ?: return@mapNotNull null
                    if (original == base || copy == base) Triple(key, original, copy) else null
                }
                checkAccount()
                if (saved && (own || links.isNotEmpty())) return@withLock
                val target = if (own) base else
                    (links.firstOrNull { it.first == trackId } ?: links.firstOrNull())?.third
                val added = if (saved) {
                    val (copyOwner, audio) = vk.addTrack(trackId)
                    check(copyOwner == me && audio > 0) { "Invalid VK copy" }
                    "${me}_$audio"
                } else {
                    if (target != null) {
                        check(vk.myId() == me) { "VK account changed" }
                        checkAccount()
                        vk.deleteTrack(me, target.substringAfter('_').toLong())
                    }
                    null
                }
                synchronized(VkExclusions) {
                    checkAccount()
                    myOwnerId = me
                    if (added != null) {
                        // Keep another login's mapping even when both used the same raw id.
                        var key = base
                        while (prefs.contains(key)) key += "_$me"
                        prefs.edit().putString(key, added).apply()
                        VkExclusions.copySaved(trackId, session)
                        removedOwn = removedOwn - base - added
                        _savedTracks.value = _savedTracks.value + base
                    } else {
                        val current = prefs.all
                        val editor = prefs.edit()
                        for ((key, _, copy) in links) {
                            if (copy == target && VkLibraryKey.ownedCopy(current[key], me) == copy) {
                                editor.remove(key)
                            }
                        }
                        editor.apply()
                        removedOwn = removedOwn + (target ?: base)
                        _savedTracks.value = savedFor(me, prefs.all)
                    }
                    libraryVersion.value++
                    Unit
                }
            }
        }

    /**
     * Whether a heart on a VK track can reach the user's VK music: with their own account, yes.
     * Whether it does is the VK account's "Where likes go" (MainAccount.LikeMode), like any account;
     * the old separate switch (Music sources) overrode that unseen, and its saved value is ignored.
     */
    @Volatile
    var likesToAccount: Boolean = true
        get() = ownAccount

    @Volatile
    private var myOwnerId: Long? = null

    /** The user's own tracks removed from their VK music in this session. */
    @Volatile
    private var removedOwn: Set<String> = emptySet()

    private val _savedTracks = kotlinx.coroutines.flow.MutableStateFlow<Set<String>>(emptySet())

    /** VK tracks the app put into the user's VK music (the user's own tracks count as saved too). */
    val savedTracks: kotlinx.coroutines.flow.StateFlow<Set<String>> = _savedTracks

    /** Called under VkExclusions' account lock. A different login has different saved copies. */
    internal fun selectSavedAccount(scope: String, copies: Map<String, *>) {
        myOwnerId = VkLibraryKey.userOf(scope)
        removedOwn = emptySet()
        _savedTracks.value = savedFor(myOwnerId, copies)
        known.clear()
        trackCache.clear()
        savedCopies.clear()
        savedKeys.value = emptySet()
        libraryLoaded = false
        libraryVersion.value++
    }

    private fun savedFor(user: Long?, copies: Map<String, *>): Set<String> {
        if (user == null) return emptySet()
        return copies.mapNotNullTo(hashSetOf()) { (key, value) ->
            if (VkLibraryKey.ownedCopy(value, user) == null) null else VkLibraryKey.baseOfRaw(key)
        }
    }

    /** Legacy logins may not have a stored user id yet. Only query for a connected account. */
    suspend fun loadSavedTracks(context: android.content.Context) {
        val session = VkExclusions.session
        if (!isReady || myOwnerId != null || VkExclusions.accountScope() != "v1:local:") return
        val token = context.dataStore.data.first()[VkAccessTokenKey]?.takeIf { it.isNotBlank() } ?: return
        val me = myId()?.takeIf { it > 0 } ?: return
        // Upgrade a legacy session once, including the user id in subsequent Android backups.
        // Catalog observes the edit and binds like owners, saved copies and exclusions together.
        context.dataStore.edit { prefs ->
            if (!VkExclusions.restoring && session == VkExclusions.session && prefs[VkAccessTokenKey] == token &&
                (prefs[VkUserIdKey]?.trim()?.toLongOrNull() ?: 0L) <= 0L
            ) prefs[VkUserIdKey] = me.toString()
        }
    }

    /** True when [trackId] ("owner_audio[_key]") is in the user's VK music. */
    fun isTrackSaved(trackId: String, saved: Set<String> = _savedTracks.value): Boolean {
        if (VkExclusions.contains("src:VK:" + trackId)) return false
        val base = VkLibraryKey.baseOfRaw(trackId) ?: return false
        if (base in saved) return true
        if (base in removedOwn) return false
        val me = myOwnerId ?: return false
        return base.substringBefore('_').toLongOrNull() == me
    }

    private const val SAVED_TRACKS_PREFS = "vk_saved_tracks"

    /**
     * Album or playlist for [playlist], by its tracks ([VkAudioProvider.isAlbumByTracks]); the
     * answer is kept on the device, so each playlist is looked at once.
     */
    suspend fun isAlbum(context: android.content.Context, playlist: VkPlaylist): Boolean? {
        val prefs = context.getSharedPreferences(KIND_PREFS, android.content.Context.MODE_PRIVATE)
        if (prefs.contains(playlist.key)) return prefs.getBoolean(playlist.key, false)
        val album = runCatching { provider?.isAlbumByTracks(playlist) }.getOrNull() ?: return null
        prefs.edit().putBoolean(playlist.key, album).apply()
        return album
    }

    /** Known answers only (no network): for showing the list right away. */
    fun knownKind(context: android.content.Context, playlist: VkPlaylist): Boolean? {
        val prefs = context.getSharedPreferences(KIND_PREFS, android.content.Context.MODE_PRIVATE)
        return if (prefs.contains(playlist.key)) prefs.getBoolean(playlist.key, false) else null
    }

    private const val KIND_PREFS = "vk_playlist_kind"
}
