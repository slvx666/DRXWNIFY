/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.catalog

import android.content.Context
import android.content.SharedPreferences
import com.metrolist.music.constants.MetadataSource
import com.metrolist.music.resolver.FallbackIds
import com.metrolist.music.resolver.SourceSearch

/**
 * Whose like a liked row is: one of the music accounts, or the app's own ([LOCAL], liked with no
 * account as the main one). Every account keeps its own likes (owner, 2026-12-08):
 *  - VK made the main account for a while and Spotify again: VK's likes, read into the app while VK
 *    was the main one, were taken for likes kept in the app alone, and [LocalLikes] put every one
 *    of them into Spotify's Liked Songs;
 *  - a listener with likes of their own (no account) linked VK: their likes vanished behind VK's,
 *    because their YouTube tracks had a Spotify match and counted as "another account's".
 *
 * The owner is written where a like comes from (an account's list read by the sync, the listener's
 * own heart with the main account of that moment) and, for rows liked before this existed, guessed
 * from the catalog the track belongs to — an account that is not linked owns nothing.
 */
object LikeOwners {
    const val LOCAL = "LOCAL"
    internal const val UNKNOWN_VK_OWNER = "VK@unknown"

    private const val PREFS = "like_owners"

    @Volatile private var prefs: SharedPreferences? = null

    fun init(context: Context) {
        prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        VkExclusions.init(context)
    }

    /** The owner a heart given now gets: the main account, or the app itself without one. */
    fun current(): String = Catalog.source?.name ?: LOCAL

    /** The listener liked or unliked [songId] in the app. */
    fun onHeart(songId: String, liked: Boolean) {
        if (!liked) {
            forget(songId)
            return
        }
        val catalogId = FallbackIds.catalogIdOf(songId) ?: songId.takeIf(Catalog::isVkId)
        val owner = if (catalogId?.let(Catalog::isVkId) == true) {
            if (Catalog.state.value.isConnected(MetadataSource.VK)) MetadataSource.VK.name else LOCAL
        } else current()
        set(songId, owner)
    }

    /** Constant-time migration. Older archives do not have a login on every VK like. */
    internal fun bindVk(scope: String) {
        synchronized(VkExclusions) {
            if (VkExclusions.restoring) return
            val p = prefs ?: return
            if (VkLibraryKey.userOf(scope) != null && !p.contains(VkLibraryKey.LEGACY_OWNER)) {
                p.edit().putString(VkLibraryKey.LEGACY_OWNER, VkLibraryKey.ownerTag(scope)).apply()
            }
        }
    }

    private fun tag(owner: String): String =
        if (owner == "VK") {
            val scope = VkExclusions.accountScope()
            if (VkLibraryKey.userOf(scope) != null) VkLibraryKey.ownerTag(scope) else UNKNOWN_VK_OWNER
        } else {
            owner
        }

    fun set(songId: String, owner: String) {
        synchronized(VkExclusions) {
            if (VkExclusions.restoring) return
            val p = prefs ?: return
            val recorded = tag(owner)
            val old = p.getString(songId, null)
            if (recorded == UNKNOWN_VK_OWNER && (old == "VK" || old?.startsWith("VK@") == true)) return
            if (old == recorded) return
            p.edit().putString(songId, recorded).apply()
        }
    }

    /** [songIds] are liked for [owner] (an account's list read by the sync). */
    fun setAll(songIds: Collection<String>, owner: MetadataSource) {
        synchronized(VkExclusions) {
            if (VkExclusions.restoring) return
            val p = prefs ?: return
            val name = tag(owner.name)
            val knownVkOwner = owner == MetadataSource.VK && name != UNKNOWN_VK_OWNER
            val changed = songIds.filter { id ->
                val old = p.getString(id, null)
                // Only a complete match in the active login can take over a VK row.
                old == null || (knownVkOwner && old != name &&
                    (old == "VK" || old.startsWith("VK@")))
            }
            if (changed.isEmpty()) return
            p.edit().apply { changed.forEach { putString(it, name) } }.apply()
        }
    }

    fun forget(songId: String) {
        synchronized(VkExclusions) {
            if (VkExclusions.restoring) return
            prefs?.takeIf { it.contains(songId) }?.edit()?.remove(songId)?.apply()
        }
    }

    fun forgetAll(songIds: Collection<String>) {
        synchronized(VkExclusions) {
            if (VkExclusions.restoring) return
            val p = prefs ?: return
            val present = songIds.filter(p::contains)
            if (present.isNotEmpty()) p.edit().apply { present.forEach(::remove) }.apply()
        }
    }

    /** Whether the owner of [songId] was written down (not guessed). */
    fun isRecorded(songId: String): Boolean = prefs?.contains(songId) == true

    /**
     * The owner of the liked row [songId], whose catalog track is [catalogId] (null: none known).
     * Written down, or else guessed: a VK track belongs to the linked VK account, a catalog track to
     * its linked account, anything else (and the tracks of an account that is not linked) to the app.
     */
    fun ownerOf(songId: String, catalogId: String?): String {
        val p = prefs
        val scope = VkExclusions.accountScope()
        p?.getString(songId, null)?.let { owner ->
            return VkLibraryKey.ownerForSession(
                owner,
                if (owner == "VK") p.getString(VkLibraryKey.LEGACY_OWNER, null) else null,
                scope,
            )
        }
        val state = Catalog.state.value
        val vkFallbackOwner = if (VkLibraryKey.userOf(scope) != null || p?.contains(VkLibraryKey.LEGACY_OWNER) != true) {
            MetadataSource.VK.name
        } else {
            UNKNOWN_VK_OWNER
        }
        // VK tracks from source search may deliberately have no Spotify/Yandex catalog id.
        if (VkLibraryKey.base(songId) != null && state.isConnected(MetadataSource.VK)) return vkFallbackOwner
        // No catalog track, or a YouTube video standing for itself (YouTube Music as the main account).
        if (catalogId == null || YtmCatalog.isVideoId(catalogId)) return LOCAL
        // A metadata match added later does not transfer ownership of a previously local like.
        if (FallbackIds.catalogIdOf(songId) == null) return LOCAL
        if (catalogId.startsWith(SourceSearch.CATALOG_PREFIX)) {
            return if (Catalog.isVkId(catalogId) && state.isConnected(MetadataSource.VK)) vkFallbackOwner else LOCAL
        }
        val source = Catalog.sourceOf(catalogId)
        return if (state.isConnected(source)) source.name else LOCAL
    }
}
