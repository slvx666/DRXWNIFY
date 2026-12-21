package com.metrolist.music.catalog

import android.content.Context
import android.content.SharedPreferences
import com.metrolist.music.playback.SpotifyLikeCache
import com.metrolist.music.resolver.VkMusic
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.security.MessageDigest

/**
 * Durable local choices for VK's "My music". Only explicit actions create a record.
 * Neither a partial sync nor a different account nor a playlist edit is an unlike.
 * Mini reads the same SharedPreferences XML, including the version marker for an empty list.
 */
object VkExclusions {
    private const val FILE = "vk_library_exclusions"
    const val XML = "$FILE.xml"
    private var prefs: SharedPreferences? = null
    private var copies: SharedPreferences? = null
    @Volatile private var view = VkExclusionIndex.read("", emptyMap<String, String>())
    @Volatile var session = 0L
        private set
    @Volatile internal var restoring = false
        private set

    /** Stop active writers before the XML swap. Restoring is followed by process restart. */
    @Synchronized
    internal fun beginRestore() {
        restoring = true
        session++
        changes.value++
    }

    @Synchronized
    internal fun abortRestore() {
        restoring = false
    }

    @Synchronized
    internal fun copyGroups(): Map<String, String> =
        VkLibraryKey.copyGroups(view.scope, copies?.all.orEmpty())

    private val current = MutableStateFlow<Map<String, String>>(emptyMap())
    val entries: StateFlow<Map<String, String>> = current
    private val changes = MutableStateFlow(0L)
    val version: StateFlow<Long> = changes
    val revision: Long get() = changes.value

    @Synchronized
    fun init(context: Context) {
        prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        copies = context.applicationContext.getSharedPreferences("vk_saved_tracks", Context.MODE_PRIVATE)
        reload(view.scope)
    }

    private var activeTokenHash: ByteArray? = null

    private fun tokenDigest(token: String?): ByteArray? {
        val clean = token?.takeIf { it.isNotBlank() } ?: return null
        return MessageDigest.getInstance("SHA-256")
            .digest(clean.toByteArray(Charsets.UTF_8))
    }

    @Synchronized
    fun selectAccount(userId: String?, connected: Boolean) {
        selectAccount(userId, connected, token = null)
    }

    @Synchronized
    internal fun selectAccount(userId: String?, connected: Boolean, token: String?) {
        if (restoring) return
        val scope = if (connected) VkLibraryKey.scope(userId) else ""
        val sameScope = scope == view.scope
        val nextHash = if (connected && VkLibraryKey.userOf(scope) == null) tokenDigest(token) else null
        val tokenChanged = connected && nextHash != null &&
            activeTokenHash != null && !nextHash.contentEquals(activeTokenHash)
        if (sameScope && !(tokenChanged && VkLibraryKey.userOf(scope) == null)) {
            if (connected && nextHash != null) activeTokenHash = nextHash
            return
        }
        activeTokenHash = if (connected) nextHash else null
        val prior = view.scope
        session++
        LikeOwners.bindVk(scope)
        reload(scope)
        VkCatalog.invalidate()
        VkMusic.selectSavedAccount(scope, copies?.all.orEmpty())
        if (prior.isNotEmpty()) {
            SpotifyLikeCache.onVkAccountChanged()
            LikedSongsSync.vkChoicesChanged()
        }
    }

    private fun reload(scope: String) {
        view = VkExclusionIndex.read(scope, if (scope.isEmpty()) emptyMap<String, String>() else prefs?.all.orEmpty())
        current.value = view.entries
        changes.value++
    }

    fun accountScope(): String = view.scope

    fun contains(id: String): Boolean = view.keyFor(id) != null

    /** One immutable snapshot for a whole list, even if the user taps another heart while filtering. */
    internal fun <T> visible(tracks: List<T>, id: (T) -> String): List<T> {
        val snapshot = view
        if (snapshot.entries.isEmpty()) return tracks
        return tracks.filterNot { snapshot.keyFor(id(it)) != null }
    }

    /** Called at the local heart, before any optional network write. */
    @Synchronized
    fun onHeart(id: String, liked: Boolean, title: String, expectedSession: Long = session) {
        if (restoring || expectedSession != session || view.scope.isEmpty()) return
        val base = VkLibraryKey.base(id) ?: return
        if (liked) {
            restore(view.scope + base)
        } else {
            // A newly learned copy can join two older exclusions.
            publish(view.exclude(id, title, copies?.all.orEmpty()))
        }
    }

    /** A slow add can finish after the listener already took the heart back. */
    @Synchronized
    internal fun copySaved(rawId: String, expectedSession: Long) {
        val id = "src:VK:$rawId"
        if (session != expectedSession || view.keyFor(id) == null) return
        publish(view.exclude(id, "", copies?.all.orEmpty()))
    }

    @Synchronized
    fun restore(key: String) {
        if (restoring) return
        val next = view.restore(key, copies?.all.orEmpty())
        if (next === view) return
        val released = hashSetOf<String>()
        view.entries.keys.forEach { if (it !in next.entries) released += it.removePrefix(view.scope) }
        view.aliases.keys.forEach { if (it !in next.aliases) released += it.removePrefix(view.scope) }
        SpotifyLikeCache.allowVkSync(released)
        publish(next)
    }

    /** Only touch this account's string keys. Other accounts and non-string markers survive each edit. */
    private fun publish(next: VkExclusionIndex) {
        if (restoring || next === view || next.scope.isEmpty()) return
        val store = prefs ?: return
        val editor = store.edit().putInt("version", 1)
        next.writeTo(store.all, editor::remove, editor::putString)
        editor.apply()
        view = next
        current.value = next.entries
        changes.value++
        // The VK tab observes changes directly. Local choices do not need a fresh network request.
        LikedSongsSync.vkChoicesChanged()
    }

    /** Wait for apply(), then open the XML before another edit can rename or replace it. */
    @Synchronized
    internal fun openForBackup(context: Context): java.io.FileInputStream {
        check(prefs?.edit()?.putInt("version", 1)?.commit() == true)
        return File(context.applicationInfo.dataDir, "shared_prefs/$XML").inputStream()
    }
}
