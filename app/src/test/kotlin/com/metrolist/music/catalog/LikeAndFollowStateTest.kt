package com.metrolist.music.catalog

import com.metrolist.music.playback.SpotifyLikeCache
import com.metrolist.spotify.models.SpotifySimpleArtist
import com.metrolist.spotify.models.SpotifyTrack
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class LikeAndFollowStateTest {
    @Before
    fun setUp() {
        SpotifyLikeCache.reset()
        artistFollowStateFlow().value = emptyMap()
        setField(Catalog, "spotifyFollowedArtists", null)
    }

    @After
    fun tearDown() {
        SpotifyLikeCache.reset()
        artistFollowStateFlow().value = emptyMap()
        setField(Catalog, "spotifyFollowedArtists", null)
    }

    @Test
    fun unlikeRemovesNotedSongAndDoesNotReappearAfterPublish() {
        val track = SpotifyTrack(
            id = "track_album_gnoezem",
            name = "Гноезём",
            artists = listOf(SpotifySimpleArtist(id = "art_1", name = "Овен Зло")),
            durationMs = 200_000,
        )
        SpotifyLikeCache.noteSong(track.id, track.name, listOf("Овен Зло"), 200)
        SpotifyLikeCache.setLiked(track.id, true)
        assertTrue(SpotifyLikeCache.isSongLiked(track))

        SpotifyLikeCache.setLiked(track.id, false)
        assertFalse(SpotifyLikeCache.isLiked(track.id))
        assertEquals(false, SpotifyLikeCache.recentChoice(track.id))
        assertTrue(notedSongsMap().isEmpty())

        // Re-opening a stale liked playlist must not re-light a recently removed heart.
        SpotifyLikeCache.markLiked(listOf(track.id, "another"))
        assertFalse(SpotifyLikeCache.isLiked(track.id))
        assertTrue(SpotifyLikeCache.isLiked("another"))

        // Simulated lagging remote list still contains the track right after unlike.
        publishLocked(listOf(track))
        assertFalse(SpotifyLikeCache.isLiked(track.id))
        assertFalse(SpotifyLikeCache.isSongLiked(track))
        assertTrue(notedSongsMap().isEmpty())
    }

    @Test
    fun setLikedManyClearsAllLikedVersionsOfSameSongAtOnce() {
        val single = SpotifyTrack(
            id = "track_single_gnoezem",
            name = "Гноезём",
            artists = listOf(SpotifySimpleArtist(id = "art_1", name = "Овен Зло")),
            durationMs = 200_000,
        )
        val albumVersion = SpotifyTrack(
            id = "track_album_gnoezem",
            name = "Гноезём",
            artists = listOf(SpotifySimpleArtist(id = "art_1", name = "Овен Зло")),
            durationMs = 200_000,
        )
        publishLocked(listOf(single, albumVersion))
        assertTrue(SpotifyLikeCache.isSongLiked(albumVersion))

        val versions = SpotifyLikeCache.likedVersionsOf(
            albumVersion.id,
            albumVersion.name,
            listOf("Овен Зло"),
            200,
        )
        assertEquals(setOf(albumVersion.id, single.id), versions.toSet())

        SpotifyLikeCache.setLikedMany(versions, false)
        assertFalse(SpotifyLikeCache.isSongLiked(albumVersion))
        assertFalse(SpotifyLikeCache.isSongLiked(single))
    }

    @Test
    fun unlikeTargetIdHandlesExactSingleMatchAndAmbiguousVersions() {
        val single = SpotifyTrack(
            id = "track_single_gnoezem",
            name = "Гноезём",
            artists = listOf(SpotifySimpleArtist(id = "art_1", name = "Овен Зло")),
            durationMs = 200_000,
        )
        val albumVersion = SpotifyTrack(
            id = "track_album_gnoezem",
            name = "Гноезём",
            artists = listOf(SpotifySimpleArtist(id = "art_1", name = "Овен Зло")),
            durationMs = 200_000,
        )
        val remaster = SpotifyTrack(
            id = "track_remaster_gnoezem",
            name = "Гноезём",
            artists = listOf(SpotifySimpleArtist(id = "art_1", name = "Овен Зло")),
            durationMs = 200_000,
        )

        // Exact id absent, single matching liked version -> targets that sole version.
        publishLocked(listOf(single))
        assertEquals(
            single.id,
            SpotifyLikeCache.unlikeTargetId(albumVersion.id, albumVersion.name, listOf("Овен Зло"), 200),
        )

        // Exact id present -> targets exact id even when another matching version is also liked.
        publishLocked(listOf(single, albumVersion))
        assertEquals(
            albumVersion.id,
            SpotifyLikeCache.unlikeTargetId(albumVersion.id, albumVersion.name, listOf("Овен Зло"), 200),
        )

        // Exact id absent, multiple matching liked versions -> null (do not delete unrelated versions).
        publishLocked(listOf(single, remaster))
        assertNull(
            SpotifyLikeCache.unlikeTargetId(albumVersion.id, albumVersion.name, listOf("Овен Зло"), 200),
        )
    }

    @Test
    fun catalogCachedFollowingArtistReadsReactiveStateAndSpotifySet() {
        val artistId = "1234567890123456789012"
        assertNull(Catalog.cachedFollowingArtist(artistId))

        setField(Catalog, "spotifyFollowedArtists", System.currentTimeMillis() to mutableSetOf(artistId))
        assertEquals(true, Catalog.cachedFollowingArtist(artistId))

        artistFollowStateFlow().value = mapOf(artistId to false)
        assertEquals(false, Catalog.cachedFollowingArtist(artistId))
        assertEquals(false, Catalog.artistFollowState.value[artistId])
    }

    @Suppress("UNCHECKED_CAST")
    private fun notedSongsMap(): MutableMap<String, *> =
        getField(SpotifyLikeCache, "notedSongs") as MutableMap<String, *>

    @Suppress("UNCHECKED_CAST")
    private fun artistFollowStateFlow(): MutableStateFlow<Map<String, Boolean>> =
        getField(Catalog, "_artistFollowState") as MutableStateFlow<Map<String, Boolean>>

    private fun publishLocked(tracks: List<SpotifyTrack>) {
        SpotifyLikeCache.javaClass.getDeclaredMethod("publishLocked", List::class.java)
            .apply { isAccessible = true }
            .invoke(SpotifyLikeCache, tracks)
    }

    private fun getField(target: Any, name: String): Any? =
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target)

    private fun setField(target: Any, name: String, value: Any?) {
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(target, value)
    }
}
