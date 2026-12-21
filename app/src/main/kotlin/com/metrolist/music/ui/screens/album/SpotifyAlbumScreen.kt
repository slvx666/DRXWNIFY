/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.ui.screens.album

import androidx.compose.foundation.clickable
import com.metrolist.music.ui.theme.tui
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarScrollBehavior
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import com.metrolist.music.ui.component.dragScrollPadding
import sh.calvin.reorderable.ReorderableItem
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.animation.core.tween
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import com.metrolist.music.ui.component.coverSource
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.only
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.navigation.NavController
import coil3.compose.AsyncImage
import com.metrolist.music.LocalDownloadUtil
import com.metrolist.music.LocalPlayerAwareWindowInsets
import com.metrolist.music.LocalPlayerConnection
import com.metrolist.music.R
import com.metrolist.music.constants.ListThumbnailSize
import com.metrolist.music.constants.ThumbnailCornerRadius
import com.metrolist.music.playback.SpotifyBatchDownload
import com.metrolist.music.playback.queues.SpotifyPlaylistQueue
import com.metrolist.music.ui.component.IconButton
import com.metrolist.music.ui.component.ItemThumbnail
import com.metrolist.music.ui.component.ListItem
import com.metrolist.music.ui.utils.backToMain
import com.metrolist.music.utils.joinByBullet
import com.metrolist.music.utils.makeTimeString
import com.metrolist.music.LocalDatabase
import com.metrolist.music.viewmodels.SpotifyAlbumViewModel
import com.metrolist.spotify.SpotifyMapper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

import com.metrolist.music.models.toMediaMetadata
import com.metrolist.music.ui.menu.PlayerMenu
import com.metrolist.music.utils.toSongItem

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SpotifyAlbumScreen(
    navController: NavController,
    scrollBehavior: TopAppBarScrollBehavior,
    viewModel: SpotifyAlbumViewModel = hiltViewModel(),
) {
    val playerConnection = LocalPlayerConnection.current ?: return
    val menuState = com.metrolist.music.ui.component.LocalMenuState.current
    val database = LocalDatabase.current
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    val downloadUtil = LocalDownloadUtil.current
    // Only THIS album's batch — the progress bar used to appear on every album.
    val allDownloadProgress by SpotifyBatchDownload.progressBySource.collectAsState()
    val downloadSourceId = "album_${viewModel.albumId}"
    val downloadProgress = allDownloadProgress[downloadSourceId]

    val album by viewModel.album.collectAsState()
    val catalogTracks by viewModel.tracks.collectAsState()
    // The album in the user's own order when tracks were dragged around (kept on this phone).
    val orderKey = "album_${viewModel.albumId}"
    var tracks by remember { mutableStateOf<List<com.metrolist.spotify.models.SpotifyTrack>>(emptyList()) }
    LaunchedEffect(catalogTracks) {
        tracks = com.metrolist.music.playback.TrackOrderStore.apply(context, orderKey, catalogTracks.distinctBy { it.id }) { it.id }
    }
    val isLoading by viewModel.isLoading.collectAsState()
    val error by viewModel.error.collectAsState()

    val mediaMetadata by playerConnection.mediaMetadata.collectAsState()
    val isPlaying by playerConnection.isPlaying.collectAsState()

    // Downloaded state per track: SpotifyTrack has no YT id, so map spotifyId → resolved youtubeId
    // via the spotify_match cache, then observe the live download map keyed on youtube id.
    val downloads by downloadUtil.visibleDownloads.collectAsState()
    val spotifyToYt by produceState<Map<String, String>>(initialValue = emptyMap(), tracks, downloadProgress) {
        value = if (tracks.isEmpty()) {
            emptyMap()
        } else {
            withContext(Dispatchers.IO) {
                database.getSpotifyMatchesBySpotifyIds(tracks.map { it.id })
                    .associate { it.spotifyId to it.youtubeId }
            }
        }
    }

    // While this album is open, a track of it queued by hand (a menu, a swipe, a selection) goes
    // on with the album once the queue runs out on it.
    val openTracks by androidx.compose.runtime.rememberUpdatedState(tracks)
    val openAlbumId by androidx.compose.runtime.rememberUpdatedState(album?.id)
    val openMatches by androidx.compose.runtime.rememberUpdatedState(spotifyToYt)
    androidx.compose.runtime.DisposableEffect(Unit) {
        val token = Any()
        com.metrolist.music.playback.OpenAlbum.open(token) { mediaId ->
            val albumId = openAlbumId ?: return@open null
            val list = openTracks
            val catalogId = com.metrolist.music.playback.SpotifyMetadataRegistry.get(mediaId)?.id
                ?: com.metrolist.music.resolver.FallbackIds.catalogIdOf(mediaId)
                ?: openMatches.entries.firstOrNull { it.value == mediaId }?.key
                ?: mediaId
            val index = list.indexOfFirst { it.id == catalogId }
            if (index < 0) null else SpotifyPlaylistQueue(
                playlistId = "album_$albumId",
                initialTracks = list,
                startIndex = index,
                mapper = viewModel.mapper,
            )
        }
        onDispose { com.metrolist.music.playback.OpenAlbum.close(token) }
    }

    // Which album tracks are in the user's Spotify likes (for the heart badge).
    val likedTracks by com.metrolist.music.playback.SpotifyLikeCache.liked.collectAsState()
    LaunchedEffect(tracks) {
        if (tracks.isNotEmpty()) {
            com.metrolist.music.playback.SpotifyLikeCache.ensureLoaded(tracks.map { it.id })
        }
    }

    val currentSpotifyId by produceState<String?>(initialValue = null, mediaMetadata?.id) {
        value = com.metrolist.music.playback.SpotifyMetadataRegistry.catalogIdOf(database, mediaMetadata?.id)
    }

    val lazyListState = rememberLazyListState()
    val selection = com.metrolist.music.ui.component.rememberTrackSelection()
    // Rows are dragged by the handle that slides in while tracks are being picked.
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    var dragged by remember { mutableStateOf(false) }
    val reorderableState = sh.calvin.reorderable.rememberReorderableLazyListState(
        lazyListState = lazyListState,
        scrollThresholdPadding = selection.dragScrollPadding(LocalPlayerAwareWindowInsets.current.asPaddingValues()),
    ) { from, to ->
        val fromIndex = tracks.indexOfFirst { "track_${it.id}" == from.key }
        val toIndex = tracks.indexOfFirst { "track_${it.id}" == to.key }
        if (fromIndex >= 0 && toIndex >= 0) {
            tracks = tracks.toMutableList().apply { add(toIndex, removeAt(fromIndex)) }
            dragged = true
        }
    }
    LaunchedEffect(reorderableState.isAnyItemDragging) {
        if (!reorderableState.isAnyItemDragging && dragged) {
            dragged = false
            com.metrolist.music.playback.TrackOrderStore.save(context, orderKey, tracks.map { it.id })
        }
    }

    /** Downloads [toDownload] (the whole album, or the tracks ticked in the selection). */
    fun downloadTracks(toDownload: List<com.metrolist.spotify.models.SpotifyTrack>) {
        if (toDownload.isEmpty()) return
        android.widget.Toast.makeText(
            context,
            context.getString(R.string.spotify_download_started, toDownload.size),
            android.widget.Toast.LENGTH_SHORT,
        ).show()
        // Background scope: keep downloading even after the user opens
        // another album (previously this was cancelled on navigation).
        val appContext = context.applicationContext
        // Its page is kept with the files, so the album opens offline later.
        album?.let { shown ->
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                com.metrolist.music.catalog.Catalog.pinAlbum(viewModel.albumId, shown)
            }
        }
        SpotifyBatchDownload.start(
            appContext = appContext,
            sourceId = downloadSourceId,
            tracks = toDownload,
            mapper = viewModel.mapper,
            label = album?.name ?: "",
            downloads = downloadUtil.downloads,
            database = database,
            onFinished = { result ->
                android.widget.Toast.makeText(
                    appContext,
                    appContext.getString(R.string.spotify_dl_finished, result.current, result.skipped, result.failed),
                    android.widget.Toast.LENGTH_LONG,
                ).show()
            },
        )
    }

    Box(modifier = Modifier.fillMaxSize()) {
        LazyColumn(
            state = lazyListState,
            contentPadding = LocalPlayerAwareWindowInsets.current.asPaddingValues(),
        ) {
            item(key = "header") {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                ) {
                    val thumbnailUrl = album?.images
                        ?.firstOrNull { (it.width ?: 0) >= 300 }?.url
                        ?: album?.images?.firstOrNull()?.url

                    if (thumbnailUrl != null) {
                        // Tap: full screen (zoomable). Long press: saved to the gallery.
                        val coverViewer = com.metrolist.music.ui.component.rememberCoverViewerState()
                        val coverName = listOfNotNull(album?.artists?.firstOrNull()?.name, album?.name).joinToString(" - ")
                        val largestUrl = album?.images?.maxByOrNull { it.width ?: 0 }?.url ?: thumbnailUrl
                        coverViewer.Content()
                        AsyncImage(
                            model = thumbnailUrl,
                            contentDescription = album?.name,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .size(240.dp)
                                .coverSource(coverViewer)
                                .clip(RoundedCornerShape(ThumbnailCornerRadius).tui())
                                .pointerInput(Unit) {
                                    detectTapGestures(
                                        onTap = { coverViewer.open(largestUrl, coverName) },
                                        onLongPress = { coverViewer.showActions(largestUrl, coverName) },
                                    )
                                },
                        )
                        Spacer(modifier = Modifier.height(16.dp))
                    }

                    Text(
                        text = album?.name ?: "",
                        style = MaterialTheme.typography.headlineSmall,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(modifier = Modifier.height(4.dp))

                    val headerArtists = album?.artists.orEmpty()
                    if (headerArtists.isNotEmpty()) {
                        Text(
                            text = buildAnnotatedString {
                                withStyle(
                                    style = MaterialTheme.typography.bodyMedium
                                        .copy(color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        .toSpanStyle(),
                                ) {
                                    headerArtists.forEachIndexed { index, artist ->
                                        val artistId = artist.id
                                        if (!artistId.isNullOrBlank()) {
                                            val link = LinkAnnotation.Clickable(artistId) {
                                                navController.navigate("spotify_artist/$artistId")
                                            }
                                            withLink(link) {
                                                append(artist.name)
                                            }
                                        } else {
                                            append(artist.name)
                                        }
                                        if (index != headerArtists.lastIndex) {
                                            append(", ")
                                        }
                                    }
                                }
                            },
                            textAlign = TextAlign.Center,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Spacer(modifier = Modifier.height(4.dp))

                    val totalDurationMs = remember(tracks) { tracks.sumOf { it.durationMs.toLong() } }
                    val metaInfo = buildList {
                        album?.albumType?.replaceFirstChar { it.uppercase() }?.let { add(it) }
                        com.metrolist.music.playback.SpotifyPlays.releaseDate(album?.releaseDate)?.let { add(it) }
                        if (tracks.isNotEmpty()) {
                            add(pluralStringResource(R.plurals.n_song, tracks.size, tracks.size))
                            if (totalDurationMs > 0) {
                                add(makeTimeString(totalDurationMs))
                            }
                        }
                    }
                    if (metaInfo.isNotEmpty()) {
                        Text(
                            text = metaInfo.joinToString(" · "),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    // The album's genres (a tap opens the genre's playlist).
                    com.metrolist.music.ui.screens.friends.AlbumGenreTags(
                        artistName = album?.artists?.firstOrNull()?.name?.takeIf { it.isNotBlank() }
                            ?: tracks.firstOrNull()?.artists?.firstOrNull()?.name,
                        albumName = album?.name,
                        artistId = album?.artists?.firstOrNull()?.id?.takeIf { it.isNotBlank() }
                            ?: tracks.firstOrNull()?.artists?.firstOrNull()?.id,
                        year = album?.releaseDate?.take(4)?.takeIf { it.toIntOrNull() != null },
                        modifier = Modifier.padding(top = 8.dp),
                    )

                    val downloadedCount = com.metrolist.music.ui.component.rememberDownloadedCount(tracks)
                    if (!isLoading && tracks.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(12.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Button(
                                onClick = {
                                    val albumId = album?.id ?: return@Button
                                    if (tracks.isEmpty()) return@Button
                                    playerConnection.playQueue(
                                        SpotifyPlaylistQueue(
                                            playlistId = "album_$albumId",
                                            initialTracks = tracks,
                                            startIndex = 0,
                                            mapper = viewModel.mapper,
                                        )
                                    )
                                },
                                shape = com.metrolist.music.ui.theme.tuiButtonShape(),
                            ) {
                                Icon(
                                    painterResource(R.drawable.play),
                                    contentDescription = null,
                                    modifier = Modifier.size(20.dp),
                                )
                                Spacer(modifier = Modifier.size(8.dp))
                                Text(stringResource(R.string.play))
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            val isDownloading = downloadProgress != null
                            val startAlbumDownload: () -> Unit = {
                                com.metrolist.music.ui.component.BatchMarks.started(context, downloadSourceId)
                                downloadTracks(tracks)
                            }
                            if (isDownloading) {
                                // Cancel this album's batch download.
                                OutlinedButton(onClick = { SpotifyBatchDownload.cancel(downloadSourceId) }, shape = com.metrolist.music.ui.theme.tuiButtonShape()) {
                                    Icon(painterResource(R.drawable.close), null, Modifier.size(20.dp))
                                    Spacer(modifier = Modifier.size(8.dp))
                                    Text(stringResource(R.string.cancel))
                                }
                            } else com.metrolist.music.ui.component.DownloadOrShare(
                                downloaded = downloadedCount,
                                total = tracks.size,
                                downloadedIds = { SpotifyBatchDownload.downloadedMediaIds(database, tracks) },
                                onDownloadRest = startAlbumDownload,
                                card = album?.let { a ->
                                    com.metrolist.music.friends.ChatMusic(
                                        com.metrolist.music.utils.AppLinks.Kind.ALBUM, a.id, a.name, a.artists.joinToString { it.name },
                                        a.images.firstOrNull()?.url, count = a.totalTracks,
                                    )
                                },
                            ) { OutlinedButton(
                                onClick = startAlbumDownload,
                                shape = com.metrolist.music.ui.theme.tuiButtonShape(),
                            ) {
                                Icon(
                                    painterResource(R.drawable.download),
                                    contentDescription = null,
                                    modifier = Modifier.size(20.dp),
                                )
                                Spacer(modifier = Modifier.size(8.dp))
                                Text(stringResource(R.string.action_download))
                            } }

                            // Like = album saved in the account's library (Spotify "Your Library" /
                            // Yandex likes). State is read from the account, so saving elsewhere shows here.
                            val albumSaved by viewModel.isSaved.collectAsState()
                            if (viewModel.canSave) {
                                Spacer(modifier = Modifier.width(4.dp))
                                val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
                                val heartScale = remember { androidx.compose.animation.core.Animatable(1f) }
                                val heartScope = rememberCoroutineScope()
                                // Always tappable: the heart answers the tap at once, even while the
                                // account's state is still loading (it used to ignore taps until then).
                                androidx.compose.material3.IconButton(
                                    onClick = {
                                        haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.TextHandleMove)
                                        heartScope.launch {
                                            heartScale.snapTo(0.75f)
                                            heartScale.animateTo(1f, androidx.compose.animation.core.spring(dampingRatio = 0.4f, stiffness = 600f))
                                        }
                                        viewModel.toggleSaved { error ->
                                            android.widget.Toast.makeText(context, error, android.widget.Toast.LENGTH_SHORT).show()
                                        }
                                    },
                                ) {
                                    val heartTint by androidx.compose.animation.animateColorAsState(
                                        if (albumSaved == true) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                                        animationSpec = tween(150),
                                        label = "albumHeart",
                                    )
                                    Icon(
                                        painterResource(if (albumSaved == true) R.drawable.favorite else R.drawable.favorite_border),
                                        contentDescription = stringResource(
                                            if (albumSaved == true) R.string.remove_from_library else R.string.add_to_library,
                                        ),
                                        tint = heartTint,
                                        modifier = Modifier.graphicsLayer { scaleX = heartScale.value; scaleY = heartScale.value },
                                    )
                                }
                            }
                        }

                        // What is on the device already, and what the running batch is doing.
                        com.metrolist.music.ui.component.BatchDownloadProgress(
                            progress = downloadProgress,
                            downloaded = downloadedCount,
                            total = tracks.size,
                        )
                        if (downloadProgress == null) com.metrolist.music.ui.component.DownloadIssuesLink(tracks)
                        com.metrolist.music.ui.component.ResumeUnfinishedBatch(downloadSourceId, tracks, downloadProgress != null, downloads, spotifyToYt) { downloadTracks(tracks) }
                    }
                }
            }

            if (isLoading) {
                item(key = "loading") {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(32.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator()
                    }
                }
            }

            if (error != null) {
                item(key = "error") {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(32.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(
                            text = error ?: "",
                            color = MaterialTheme.colorScheme.error,
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                        OutlinedButton(
                            onClick = { viewModel.retry() },
                            shape = com.metrolist.music.ui.theme.tuiButtonShape(),
                        ) {
                            Text(stringResource(R.string.retry_button))
                        }
                    }
                }
            }

            if (!isLoading && error == null && tracks.isEmpty()) {
                item(key = "empty") {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(32.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = stringResource(R.string.spotify_no_tracks),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            itemsIndexed(
                items = tracks,
                key = { _, track -> "track_${track.id}" },
            ) { index, track ->
              ReorderableItem(reorderableState, key = "track_${track.id}") {
                val thumbnailUrl = SpotifyMapper.getTrackThumbnail(track)

                val isActive = currentSpotifyId != null && currentSpotifyId == track.id
                val trackDownloadState = com.metrolist.music.ui.component.bestDownloadState(
                    downloads[com.metrolist.music.resolver.FallbackIds.of(track.id)],
                    spotifyToYt[track.id]?.let { downloads[it] },
                )
                val trackLiked = com.metrolist.music.playback.SpotifyLikeCache.isSongLiked(track, likedTracks) ||
                    com.metrolist.music.playback.rememberCatalogTrackLiked(database, track.id, spotifyToYt[track.id])
                com.metrolist.music.ui.component.BlockedAware(track.id) { ListItem(
                    title = track.name,
                    subtitle = joinByBullet(
                        track.artists.joinToString { it.name },
                        makeTimeString(track.durationMs.toLong()),
                    ),
                    isActive = isActive,
                    badges = {
                        // Heart before the artist name if the track is in the user's Spotify likes.
                        if (trackLiked) {
                            Icon(
                                painterResource(R.drawable.favorite),
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.error,
                                modifier = Modifier.size(18.dp).padding(end = 2.dp),
                            )
                        }
                    },
                    trailingContent = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            // Play counts make room for the ticks while tracks are being picked.
                            track.playCount?.takeIf { it > 0 }?.let { plays ->
                                androidx.compose.animation.AnimatedVisibility(
                                    visible = !selection.active,
                                    enter = androidx.compose.animation.fadeIn(tween(200)) + androidx.compose.animation.expandHorizontally(tween(240)),
                                    exit = androidx.compose.animation.fadeOut(tween(150)) + androidx.compose.animation.shrinkHorizontally(tween(220)),
                                ) {
                                    Text(
                                        text = com.metrolist.music.playback.SpotifyPlays.format(plays),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        modifier = Modifier.padding(end = 6.dp),
                                    )
                                }
                            }
                            // The slot of the downloaded-mark is always reserved, so the counts line up either way.
                            Box(modifier = Modifier.width(20.dp), contentAlignment = Alignment.CenterEnd) {
                                com.metrolist.music.ui.component.Icon.Download(trackDownloadState)
                            }
                            com.metrolist.music.ui.component.TrackSelectionCheck(selection.active, selection.isSelected(track.id)) {
                                selection.toggle(track.id)
                            }
                        }
                    },
                    thumbnailContent = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            com.metrolist.music.ui.component.SelectionDragHandle(
                                visible = selection.active,
                                handleModifier = Modifier.draggableHandle(
                                    onDragStarted = {
                                        haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress)
                                    },
                                ),
                            )
                            ItemThumbnail(
                                thumbnailUrl = thumbnailUrl,
                                isActive = isActive,
                                isPlaying = isPlaying,
                                shape = RoundedCornerShape(ThumbnailCornerRadius).tui(),
                                modifier = Modifier.size(ListThumbnailSize),
                            )
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .combinedClickable(
                            onClick = {
                                if (selection.active) {
                                    selection.toggle(track.id)
                                    return@combinedClickable
                                }
                                if (com.metrolist.music.playback.BlockedTracks.isBlocked(track.id)) return@combinedClickable
                                val albumId = album?.id ?: return@combinedClickable
                                playerConnection.playQueue(
                                    SpotifyPlaylistQueue(
                                        playlistId = "album_$albumId",
                                        initialTracks = tracks,
                                        startIndex = index,
                                        mapper = viewModel.mapper,
                                    )
                                )
                            },
                            onLongClick = {
                                menuState.show {
                                    PlayerMenu(
                                        mediaMetadata = track.toSongItem().toMediaMetadata(),
                                        spotifyTrack = track,
                                        albumQueue = album?.id?.let { albumId ->
                                            {
                                                SpotifyPlaylistQueue(
                                                    playlistId = "album_$albumId",
                                                    initialTracks = tracks,
                                                    startIndex = index,
                                                    mapper = viewModel.mapper,
                                                )
                                            }
                                        },
                                        navController = navController,
                                        isCurrentTrack = false,
                                        onDismiss = menuState::dismiss,
                                    )
                                }
                            },
                        )
                        .animateItem(),
                ) }
              }
            }
            item(key = "selection_space") { com.metrolist.music.ui.component.TrackSelectionSpacer(selection) }
        }

        com.metrolist.music.ui.component.TrackSelectionBar(
            selection = selection,
            onDownload = { keys -> downloadTracks(tracks.filter { it.id in keys }); selection.stop() },
            songIdsForPlaylist = { keys -> com.metrolist.music.ui.component.SelectedTracks.songIdsOf(database, viewModel.mapper, tracks.filter { it.id in keys }) },
            shareMediaIds = { keys ->
                com.metrolist.music.ui.component.SelectedTracks.mediaIdsOf(database, tracks.filter { it.id in keys })
            },
            onDelete = { keys ->
                val picked = tracks.filter { it.id in keys }
                com.metrolist.music.ui.component.SelectedTracks.delete(context, downloadUtil) {
                    com.metrolist.music.ui.component.SelectedTracks.mediaIdsOf(database, picked)
                }
            },
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(LocalPlayerAwareWindowInsets.current.only(androidx.compose.foundation.layout.WindowInsetsSides.Bottom).asPaddingValues()),
        )

        TopAppBar(
            title = { Text(album?.name ?: stringResource(R.string.albums)) },
            actions = {
                com.metrolist.music.ui.component.TrackSelectionActions(selection, tracks.map { it.id })
                if (!selection.active) {
                    com.metrolist.music.ui.component.ShareLinkButton(
                        com.metrolist.music.utils.AppLinks.Kind.ALBUM,
                        album?.id,
                        album?.name,
                        album?.artists?.joinToString { it.name },
                        files = { SpotifyBatchDownload.downloadedMediaIds(database, tracks) },
                    )
                }
            },
            navigationIcon = {
                IconButton(
                    onClick = navController::navigateUp,
                    onLongClick = navController::backToMain,
                ) {
                    Icon(
                        painterResource(R.drawable.arrow_back),
                        contentDescription = null,
                    )
                }
            },
        )
    }
}
