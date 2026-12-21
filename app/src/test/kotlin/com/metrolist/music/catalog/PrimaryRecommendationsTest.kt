package com.metrolist.music.catalog

import com.metrolist.music.constants.MetadataSource
import com.metrolist.spotify.models.SpotifyTrack
import org.junit.Assert.*
import org.junit.Test
import kotlin.io.path.createTempDirectory

class PrimaryRecommendationsTest {
    @Test fun resolvesMainWithoutUsingDisconnectedPreference() {
        val both = Catalog.State(spotifyConnected = true, vkConnected = true)
        assertEquals(MetadataSource.SPOTIFY, both.source)
        val vk = both.copy(preferred = MetadataSource.VK)
        assertEquals(MetadataSource.VK, vk.source)
        assertEquals(MetadataSource.SPOTIFY, vk.copy(vkConnected = false).source)
        assertNull(Catalog.State().source)
    }

    @Test fun separateLibrariesSurviveSwitchesAndRejectWrongProviderRows() {
        val cache = LikedSongsCache
        cache.setDir(createTempDirectory("drx-recs").toFile())
        val sp = SpotifyTrack(id = "1234567890123456789012")
        val vk = SpotifyTrack(id = "src:VK:123_456")
        val local = sp.copy(isLocal = true)
        val mixed = listOf(vk, sp, local, SpotifyTrack(id = "ym_12"), SpotifyTrack(id = "ytm_abc"))
        cache.put("SPOTIFY", mixed, mixed.size)
        assertEquals(listOf(sp), cache.recommendationTracks(MetadataSource.SPOTIFY))
        assertTrue(cache.recommendationTracks(MetadataSource.VK).isEmpty())
        VkExclusions.selectAccount("123", true)
        try {
            cache.put("VK", listOf(vk, sp), 2)
            assertEquals(listOf(vk), cache.recommendationTracks(MetadataSource.VK))
        } finally {
            VkExclusions.selectAccount(null, false)
        }
        assertEquals(listOf(sp), cache.recommendationTracks(MetadataSource.SPOTIFY))
        cache.put("SPOTIFY", emptyList(), 0)
        assertTrue(cache.recommendationTracks(MetadataSource.SPOTIFY).isEmpty())
    }
}
