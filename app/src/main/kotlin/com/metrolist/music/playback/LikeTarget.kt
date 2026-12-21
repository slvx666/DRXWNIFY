/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.playback

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.ui.unit.dp
import com.metrolist.music.R
import com.metrolist.music.db.MusicDatabase
import com.metrolist.music.resolver.AudioProviderId
import com.metrolist.music.resolver.FallbackIds
import com.metrolist.music.resolver.SourceSearch
import com.metrolist.music.resolver.VkMusic
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.withContext

/**
 * Where a heart puts a track. Catalog tracks (Spotify / Yandex Music, and what plays for them) are
 * liked as usual — in the app and on the account. Tracks found in the audio sources themselves are
 * kept in the app's "Local" and get the heart with a plus, except VK tracks while VK likes go to the
 * user's VK music (Settings → Music sources).
 */
object LikeTarget {
    /** The catalog (Spotify / Yandex Music) id behind [mediaId], from memory only. */
    fun catalogIdFast(mediaId: String?): String? {
        if (mediaId.isNullOrBlank()) return null
        if (SourceSearch.isSourceTrack(mediaId)) return null
        // YouTube Music the main account: a video is its own track there, whatever else it plays for.
        if (youTubeMain() && com.metrolist.music.catalog.YtmCatalog.isVideoId(mediaId)) return mediaId
        return SpotifyMetadataRegistry.get(mediaId)?.id?.takeIf { it.isNotBlank() }
            ?: FallbackIds.catalogIdOf(mediaId)
    }

    fun catalogId(database: MusicDatabase, mediaId: String?): String? {
        catalogIdFast(mediaId)?.let { return it }
        if (mediaId.isNullOrBlank() || SourceSearch.isSourceTrack(mediaId)) return null
        return runCatching { database.getSpotifyMatchByYouTubeId(mediaId)?.spotifyId }.getOrNull()
    }

    private fun youTubeMain(): Boolean =
        com.metrolist.music.catalog.Catalog.source == com.metrolist.music.constants.MetadataSource.YOUTUBE

    /** The VK track id ("owner_audio[_key]") of a VK source track, else null. */
    fun vkTrackIdOf(mediaId: String?): String? {
        if (SourceSearch.providerOf(mediaId) != AudioProviderId.VK) return null
        return FallbackIds.catalogIdOf(mediaId ?: return null)?.substringAfter("VK:")
    }

    /** False only for the tracks whose heart keeps them in the app alone (the heart with a plus). */
    fun syncsToAccount(mediaId: String?): Boolean {
        if (mediaId.isNullOrBlank() || !SourceSearch.isSourceTrack(mediaId)) return true
        return vkTrackIdOf(mediaId) != null && VkMusic.isReady && VkMusic.likesToAccount
    }

    /**
     * [syncsToAccount] that also asks the database: a plain YouTube video with no catalog track
     * behind it (found by a YouTube search) is kept in the app alone too. It used to get the usual
     * heart and then sat in no list at all: not on the account, not among "Saved in the app".
     */
    fun syncsToAccount(database: MusicDatabase, mediaId: String?): Boolean {
        if (!syncsToAccount(mediaId)) return false
        if (mediaId.isNullOrBlank() || SourceSearch.isSourceTrack(mediaId) || !isPlainVideoId(mediaId)) return true
        return catalogId(database, mediaId) != null
    }

    /** The ids among [mediaIds] that a heart keeps in the app alone: [syncsToAccount] for a whole list at once. */
    fun localOnlyAmong(database: MusicDatabase, mediaIds: List<String>): Set<String> {
        val local = mediaIds.filterTo(HashSet()) { !syncsToAccount(it) }
        val videos = mediaIds.filter { it !in local && isPlainVideoId(it) && catalogIdFast(it) == null }
        val matched = videos.chunked(400).flatMapTo(HashSet()) { chunk ->
            runCatching { database.getSpotifyMatchesByYouTubeIds(chunk) }.getOrElse { emptyList() }.map { it.youtubeId }
        }
        videos.filterTo(local) { it !in matched }
        return local
    }

    /** A YouTube video id (11 chars of [A-Za-z0-9_-]), not a source/catalog/local-file id. */
    private fun isPlainVideoId(mediaId: String): Boolean =
        mediaId.length == 11 && mediaId.all { it.isLetterOrDigit() || it == '_' || it == '-' }

    fun icon(liked: Boolean, syncs: Boolean): Int = when {
        // An experimental theme draws the heart its own way (a pentagram, a cross, a crown...).
        syncs -> com.metrolist.music.ui.theme.ThemeIcons.like(liked) ?: if (liked) R.drawable.favorite else R.drawable.favorite_border
        liked -> R.drawable.favorite_local
        else -> R.drawable.favorite_local_border
    }
}

/** Whether the heart for [mediaId] is the usual one (see [LikeTarget]); false = the heart with a plus. */
@Composable
fun rememberLikeSyncs(database: MusicDatabase, mediaId: String?, catalogId: String? = null): Boolean {
    val fast = LikeTarget.syncsToAccount(mediaId)
    if (catalogId != null || !fast) return fast
    val syncs by produceState(fast, mediaId) {
        value = withContext(Dispatchers.IO) { LikeTarget.syncsToAccount(database, mediaId) }
    }
    return syncs
}

/**
 * The one answer to "is this track liked", shared by every heart (full player, mini player, menus):
 * liked in the app, on the account that owns it (a like made in Spotify itself has no flag in the
 * app), or — for a VK track — in the user's VK music. Episodes show whether they are saved.
 */
@Composable
fun rememberTrackLiked(database: MusicDatabase, mediaId: String?, catalogId: String? = null): Boolean =
    androidx.compose.runtime.key(database, mediaId, catalogId) {
        trackLikedState(database, mediaId, catalogId)
    }

@Composable
private fun trackLikedState(database: MusicDatabase, mediaId: String?, catalogId: String?): Boolean {
    val song by remember(mediaId) { mediaId?.let { database.song(it) } ?: flowOf(null) }
        .collectAsState(initial = null)
    val resolvedCatalogId by produceState(catalogId ?: LikeTarget.catalogIdFast(mediaId), mediaId, catalogId) {
        value = catalogId ?: withContext(Dispatchers.IO) { LikeTarget.catalogId(database, mediaId) }
    }
    LaunchedEffect(resolvedCatalogId) {
        resolvedCatalogId?.let { SpotifyLikeCache.ensureLoaded(listOf(it)) }
    }
    val likedOnAccount by SpotifyLikeCache.liked.collectAsState()
    val vkSaved by VkMusic.savedTracks.collectAsState()
    val entity = song?.song
    if (entity?.isEpisode == true) return entity.inLibrary != null
    val vkTrackId = LikeTarget.vkTrackIdOf(mediaId)
    val vkCatalog = resolvedCatalogId?.takeIf { it.startsWith("src:VK:") } ?: vkTrackId?.let { "src:VK:" + it }
    if (vkCatalog != null) {
        val excluded by com.metrolist.music.catalog.VkExclusions.entries.collectAsState()
        if (excluded.isNotEmpty() && com.metrolist.music.catalog.VkExclusions.contains(vkCatalog)) return false
    }
    val savedInVk = vkTrackId != null && VkMusic.likesToAccount && VkMusic.isTrackSaved(vkTrackId, vkSaved)
    if (entity?.liked == true || savedInVk || resolvedCatalogId?.let { it in likedOnAccount } == true) return true
    // Another version of the song liked on the account (the single, for the album's track).
    val row = song ?: return false
    return resolvedCatalogId != null &&
        SpotifyLikeCache.isSongLiked(resolvedCatalogId, row.song.title, row.artists.map { it.name }, row.song.duration, likedOnAccount)
}

/** The small heart next to a liked track in a list (with the plus when it is kept in the app only). */
@Composable
fun LikedBadge(mediaId: String) {
    val database = com.metrolist.music.LocalDatabase.current
    if (!rememberTrackLiked(database, mediaId)) return
    androidx.compose.material3.Icon(
        painter = androidx.compose.ui.res.painterResource(LikeTarget.icon(true, LikeTarget.syncsToAccount(mediaId))),
        contentDescription = null,
        tint = androidx.compose.material3.MaterialTheme.colorScheme.error,
        modifier = androidx.compose.ui.Modifier
            .padding(end = 2.dp)
            .size(18.dp),
    )
}

/**
 * [rememberTrackLiked] for a catalog row in a list (album, playlist): the row has no single media id,
 * the track may have been liked while playing as its "mfb:" item or as its YouTube video. Same answer
 * as the players' hearts, so a list and the mini player no longer disagree.
 */
@Composable
fun rememberCatalogTrackLiked(database: MusicDatabase, catalogId: String, youtubeId: String?): Boolean {
    val viaFallback = rememberTrackLiked(database, FallbackIds.of(catalogId), catalogId)
    val viaYouTube = youtubeId != null && rememberTrackLiked(database, youtubeId, catalogId)
    return viaFallback || viaYouTube
}
