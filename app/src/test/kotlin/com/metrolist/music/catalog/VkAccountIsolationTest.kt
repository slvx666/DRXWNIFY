package com.metrolist.music.catalog

import android.content.SharedPreferences
import com.metrolist.music.constants.MetadataSource
import com.metrolist.music.playback.SpotifyLikeCache
import com.metrolist.music.resolver.AudioProviderId
import com.metrolist.music.resolver.ProviderMatch
import com.metrolist.music.resolver.VkMusic
import com.metrolist.music.resolver.providers.VkPlaylist
import com.metrolist.spotify.models.SpotifyTrack
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap

class VkAccountIsolationTest {
    private lateinit var ownerPrefs: FakeSharedPreferences
    private lateinit var exclusionPrefs: FakeSharedPreferences
    private lateinit var copyPrefs: FakeSharedPreferences

    @Before
    fun setUp() {
        ownerPrefs = FakeSharedPreferences()
        exclusionPrefs = FakeSharedPreferences()
        copyPrefs = FakeSharedPreferences()
        setField(LikeOwners, "prefs", ownerPrefs)
        setField(VkExclusions, "prefs", exclusionPrefs)
        setField(VkExclusions, "copies", copyPrefs)
        setField(VkExclusions, "restoring", false)
        setField(VkExclusions, "activeTokenHash", null)
        setField(VkExclusions, "view", VkExclusionIndex.read("", emptyMap<String, String>()))
        setCatalogState(Catalog.State())
        SpotifyLikeCache.reset()
    }

    @After
    fun tearDown() {
        setField(VkExclusions, "restoring", false)
        setField(VkExclusions, "activeTokenHash", null)
        setField(VkExclusions, "view", VkExclusionIndex.read("", emptyMap<String, String>()))
        setField(LikeOwners, "prefs", null)
        setField(VkExclusions, "prefs", null)
        setField(VkExclusions, "copies", null)
        setCatalogState(Catalog.State())
        SpotifyLikeCache.reset()
    }

    @Test
    fun failedOwnerLookupAfterVk27NeverWritesLegacyVkOrAttributesToDefaultOwner() {
        setCatalogState(Catalog.State(vkConnected = true, preferred = MetadataSource.VK))
        ownerPrefs.edit().putString("legacy_song", "VK").apply()

        VkExclusions.selectAccount("27", true, "token-27")
        assertEquals("VK@27", ownerPrefs.getString(VkLibraryKey.LEGACY_OWNER, null))
        assertEquals("VK", LikeOwners.ownerOf("legacy_song", "src:VK:1_1"))

        LikeOwners.set("song_from_27", "VK")
        assertEquals("VK@27", ownerPrefs.getString("song_from_27", null))

        // Simulate switching to an unverified session (e.g., failed lookupOwnerId).
        VkExclusions.selectAccount(null, true, "token-72")
        assertEquals("v1:local:", VkExclusions.accountScope())

        LikeOwners.set("song_unknown_set", "VK")
        LikeOwners.setAll(listOf("song_unknown_batch", "song_from_27", "legacy_song"), MetadataSource.VK)
        LikeOwners.onHeart("src:VK:99_1", true)

        assertEquals(LikeOwners.UNKNOWN_VK_OWNER, ownerPrefs.getString("song_unknown_set", null))
        assertEquals(LikeOwners.UNKNOWN_VK_OWNER, ownerPrefs.getString("song_unknown_batch", null))
        assertEquals(LikeOwners.UNKNOWN_VK_OWNER, ownerPrefs.getString("src:VK:99_1", null))
        assertEquals("VK@27", ownerPrefs.getString("song_from_27", null))
        assertEquals("VK", ownerPrefs.getString("legacy_song", null))

        // Never attributed to the previous owner (__vk_default_owner = VK@27) or active login.
        assertEquals(LikeOwners.UNKNOWN_VK_OWNER, LikeOwners.ownerOf("song_unknown_set", "src:VK:2_2"))
        assertEquals(LikeOwners.UNKNOWN_VK_OWNER, LikeOwners.ownerOf("src:VK:55_1", "src:VK:55_1"))
        assertEquals("VK@27", LikeOwners.ownerOf("legacy_song", "src:VK:1_1"))

        VkExclusions.selectAccount("27", true, "token-27")
        assertEquals(LikeOwners.UNKNOWN_VK_OWNER, LikeOwners.ownerOf("song_unknown_set", "src:VK:2_2"))
        assertEquals(LikeOwners.UNKNOWN_VK_OWNER, LikeOwners.ownerOf("song_unknown_batch", "src:VK:3_3"))
        assertEquals(LikeOwners.UNKNOWN_VK_OWNER, LikeOwners.ownerOf("src:VK:99_1", "src:VK:99_1"))
        assertEquals("VK", LikeOwners.ownerOf("song_from_27", "src:VK:4_4"))
        assertEquals("VK", LikeOwners.ownerOf("legacy_song", "src:VK:1_1"))

        // Once VK@72 is confirmed, a sync match can claim its row without touching the other one.
        VkExclusions.selectAccount("72", true, "token-72")
        LikeOwners.setAll(listOf("song_unknown_set"), MetadataSource.VK)
        assertEquals("VK", LikeOwners.ownerOf("song_unknown_set", "src:VK:2_2"))
        assertEquals(LikeOwners.UNKNOWN_VK_OWNER, LikeOwners.ownerOf("song_unknown_batch", "src:VK:3_3"))
        assertEquals("VK@27", LikeOwners.ownerOf("legacy_song", "src:VK:1_1"))
    }

    @Test
    fun unknownOwnerWriteBeforeFirstBindIsNotClaimedByFirstKnownAccount() {
        setCatalogState(Catalog.State(vkConnected = true, preferred = MetadataSource.VK))

        VkExclusions.selectAccount(null, true)
        LikeOwners.set("early_unknown", "VK")
        assertEquals(LikeOwners.UNKNOWN_VK_OWNER, ownerPrefs.getString("early_unknown", null))

        VkExclusions.selectAccount("27", true)
        assertEquals("VK@27", ownerPrefs.getString(VkLibraryKey.LEGACY_OWNER, null))
        assertEquals(LikeOwners.UNKNOWN_VK_OWNER, LikeOwners.ownerOf("early_unknown", "src:VK:10_1"))
    }

    @Test
    fun tokenChangeInLocalScopeBumpsSessionAndClearsVkMusicCachesAndCopies() {
        copyPrefs.edit()
            .putString("-9_45_old", "27_12")
            .putString("-8_55_old", "72_34")
            .apply()

        VkExclusions.selectAccount(null, true, "token-a")
        val playlist = VkPlaylist(
            ownerId = 27L,
            id = 10L,
            accessKey = "secret_a",
            title = "Private",
            artist = "Artist",
            count = 1,
            coverUrl = null,
            year = 2026,
            isAlbum = false,
            libraryOwnerId = 27L,
            libraryId = 10L,
        )
        val match = ProviderMatch(AudioProviderId.VK, "27_100_secret", "Track", "Artist", 180_000L, 1.0)
        VkMusic.remember(listOf(playlist))
        trackCacheMap()[playlist.key] = System.currentTimeMillis() to listOf(match)
        savedCopiesMap()[playlist.key] = 27L to 10L
        VkMusic.savedKeys.value = setOf(playlist.key)
        setField(VkMusic, "libraryLoaded", true)
        val beforeSession = VkExclusions.session

        VkExclusions.selectAccount(null, true, "token-b")

        assertTrue(VkExclusions.session > beforeSession)
        assertNull(VkMusic.playlist(playlist.key))
        assertNull(VkMusic.cachedTracks(playlist))
        assertTrue(savedCopiesMap().isEmpty())
        assertTrue(VkMusic.savedKeys.value.isEmpty())
        assertFalse(VkMusic.libraryLoaded)
        assertTrue(VkMusic.savedTracks.value.isEmpty())
    }

    @Test
    fun switchingVkAccountsClearsCachesAndScopingOfSavedCopies() {
        copyPrefs.edit()
            .putString("-9_45_old", "27_12")
            .putString("-8_55_old", "72_34")
            .apply()

        VkExclusions.selectAccount("27", true, "token-27")
        assertEquals(setOf("-9_45"), VkMusic.savedTracks.value)
        val playlist = VkPlaylist(
            ownerId = -9L,
            id = 45L,
            accessKey = "k27",
            title = "Album",
            artist = "Artist",
            count = 1,
            coverUrl = null,
            year = 2026,
            isAlbum = true,
            libraryOwnerId = 27L,
            libraryId = 45L,
        )
        val match = ProviderMatch(AudioProviderId.VK, "-9_45_k27", "Song", "Artist", 200_000L, 1.0)
        VkMusic.remember(listOf(playlist))
        trackCacheMap()[playlist.key] = System.currentTimeMillis() to listOf(match)
        savedCopiesMap()[playlist.key] = 27L to 45L
        VkMusic.savedKeys.value = setOf(playlist.key)
        setField(VkMusic, "libraryLoaded", true)

        VkExclusions.selectAccount("72", true, "token-72")

        assertNull(VkMusic.playlist(playlist.key))
        assertNull(VkMusic.cachedTracks(playlist))
        assertTrue(savedCopiesMap().isEmpty())
        assertTrue(VkMusic.savedKeys.value.isEmpty())
        assertFalse(VkMusic.libraryLoaded)
        assertEquals(setOf("-8_55"), VkMusic.savedTracks.value)

        VkExclusions.selectAccount("72", false, null)
        assertTrue(VkMusic.savedTracks.value.isEmpty())
    }

    @Test
    fun switchingVkAccountsDoesNotResetSpotifyCacheButResetsWhenVkIsMain() {
        setCatalogState(Catalog.State(spotifyConnected = true, vkConnected = true, preferred = MetadataSource.SPOTIFY))
        VkExclusions.selectAccount("27", true, "token-27")
        SpotifyLikeCache.markLiked(listOf("sp_1", "src:VK:27_5_k"))
        SpotifyLikeCache.setLiked("src:VK:27_6_k", true)
        SpotifyLikeCache.noteSong("src:VK:27_6_k", "VK song", listOf("Artist"), 180)
        setField(SpotifyLikeCache, "libraryLoadedAt", 123_456L)
        val beforeGen = getField(SpotifyLikeCache, "generation") as Long

        VkExclusions.selectAccount("72", true, "token-72")

        assertEquals(beforeGen, getField(SpotifyLikeCache, "generation") as Long)
        assertEquals(123_456L, getField(SpotifyLikeCache, "libraryLoadedAt") as Long)
        assertTrue(SpotifyLikeCache.isLiked("sp_1"))
        assertFalse(SpotifyLikeCache.isLiked("src:VK:27_5_k"))
        assertFalse(SpotifyLikeCache.isLiked("src:VK:27_6_k"))
        assertNull(SpotifyLikeCache.recentChoice("src:VK:27_6_k"))

        SpotifyLikeCache.allowVkSync(setOf("27_6"))
        assertEquals(123_456L, getField(SpotifyLikeCache, "libraryLoadedAt") as Long)

        // When VK is the main account, switching VK accounts resets the whole cache and bumps generation.
        setCatalogState(Catalog.State(spotifyConnected = true, vkConnected = true, preferred = MetadataSource.VK))
        @Suppress("UNCHECKED_CAST")
        val tracksFlow = getField(SpotifyLikeCache, "_likedTracks") as MutableStateFlow<List<SpotifyTrack>>
        tracksFlow.value = listOf(SpotifyTrack(id = "src:VK:72_1", name = "Old VK"))
        val vkGenBefore = getField(SpotifyLikeCache, "generation") as Long

        VkExclusions.selectAccount("27", true, "token-27")

        assertNotEquals(vkGenBefore, getField(SpotifyLikeCache, "generation") as Long)
        assertEquals(0L, getField(SpotifyLikeCache, "libraryLoadedAt") as Long)
        assertTrue(SpotifyLikeCache.liked.value.isEmpty())
        assertTrue(SpotifyLikeCache.likedTracks.value.isEmpty())
    }

    @Suppress("UNCHECKED_CAST")
    private fun setCatalogState(state: Catalog.State) {
        (getField(Catalog, "_state") as MutableStateFlow<Catalog.State>).value = state
    }

    @Suppress("UNCHECKED_CAST")
    private fun trackCacheMap(): ConcurrentHashMap<String, Pair<Long, List<ProviderMatch>>> =
        getField(VkMusic, "trackCache") as ConcurrentHashMap<String, Pair<Long, List<ProviderMatch>>>

    @Suppress("UNCHECKED_CAST")
    private fun savedCopiesMap(): ConcurrentHashMap<String, Pair<Long, Long>> =
        getField(VkMusic, "savedCopies") as ConcurrentHashMap<String, Pair<Long, Long>>

    private fun getField(target: Any, name: String): Any? =
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target)

    private fun setField(target: Any, name: String, value: Any?) {
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(target, value)
    }

    private class FakeSharedPreferences : SharedPreferences {
        private val data = linkedMapOf<String, Any?>()

        override fun getAll(): MutableMap<String, *> = LinkedHashMap(data)
        override fun getString(key: String?, defValue: String?): String? = data[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (data[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = data[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = data[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = data[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = data[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)
        override fun edit(): SharedPreferences.Editor = Editor()
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        private inner class Editor : SharedPreferences.Editor {
            private var clearAll = false
            private val updates = linkedMapOf<String, Any?>()
            private val removals = linkedSetOf<String>()

            override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply {
                if (key != null) {
                    if (value == null) removals += key else { removals -= key; updates[key] = value }
                }
            }
            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = apply {
                if (key != null) {
                    if (values == null) removals += key else { removals -= key; updates[key] = LinkedHashSet(values) }
                }
            }
            override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply {
                if (key != null) { removals -= key; updates[key] = value }
            }
            override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply {
                if (key != null) { removals -= key; updates[key] = value }
            }
            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply {
                if (key != null) { removals -= key; updates[key] = value }
            }
            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply {
                if (key != null) { removals -= key; updates[key] = value }
            }
            override fun remove(key: String?): SharedPreferences.Editor = apply {
                if (key != null) { updates.remove(key); removals += key }
            }
            override fun clear(): SharedPreferences.Editor = apply { clearAll = true }
            override fun commit(): Boolean {
                if (clearAll) data.clear()
                removals.forEach(data::remove)
                data.putAll(updates)
                return true
            }
            override fun apply() {
                commit()
            }
        }
    }
}
