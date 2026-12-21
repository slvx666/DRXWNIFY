/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.ui.screens.playlist

import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import com.metrolist.music.ui.component.coverSource
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults.Indicator
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarScrollBehavior
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.only
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.navigation.NavController
import com.metrolist.music.LocalPlayerAwareWindowInsets
import com.metrolist.music.LocalPlayerConnection
import com.metrolist.music.R
import com.metrolist.music.constants.ListThumbnailSize
import com.metrolist.music.constants.SpotifyPlaylistSortDescendingKey
import com.metrolist.music.constants.SpotifyPlaylistSortTypeKey
import com.metrolist.music.constants.SpotifySortType
import com.metrolist.music.constants.ThumbnailCornerRadius
import com.metrolist.music.playback.queues.SpotifyPlaylistQueue
import com.metrolist.music.ui.component.DraggableScrollbar
import com.metrolist.music.ui.component.IconButton
import com.metrolist.music.ui.component.ItemThumbnail
import com.metrolist.music.ui.component.ListItem
import com.metrolist.music.ui.component.LocalMenuState
import com.metrolist.music.ui.component.SortHeader
import com.metrolist.music.ui.menu.SpotifyTrackMenu
import com.metrolist.music.ui.utils.backToMain
import com.metrolist.music.utils.joinByBullet
import com.metrolist.music.utils.makeTimeString
import com.metrolist.music.utils.rememberEnumPreference
import com.metrolist.music.utils.rememberPreference
import com.metrolist.music.LocalDatabase
import com.metrolist.music.constants.SwipeToRemoveSongKey
import com.metrolist.music.extensions.move
import com.metrolist.music.playback.SpotifyBatchDownload
import com.metrolist.music.playback.SpotifyYouTubeMapper
import com.metrolist.music.viewmodels.SpotifyPlaylistViewModel
import com.metrolist.spotify.SpotifyMapper
import com.metrolist.spotify.models.SpotifyPlaylistTrack

import androidx.core.net.toUri
import androidx.media3.exoplayer.offline.DownloadRequest
import androidx.media3.exoplayer.offline.DownloadService
import com.metrolist.music.playback.ExoDownloadService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import sh.calvin.reorderable.ReorderableItem
import com.metrolist.music.ui.component.dragScrollPadding
import sh.calvin.reorderable.rememberReorderableLazyListState

import com.metrolist.music.models.toMediaMetadata
import com.metrolist.music.ui.menu.PlayerMenu
import com.metrolist.music.utils.toSongItem

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun SpotifyPlaylistScreen(
    navController: NavController,
    scrollBehavior: TopAppBarScrollBehavior,
    viewModel: SpotifyPlaylistViewModel = hiltViewModel(),
) {
    val context = LocalContext.current
    val downloadUtil = com.metrolist.music.LocalDownloadUtil.current
    val playerConnection = LocalPlayerConnection.current ?: return
    val database = LocalDatabase.current
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    val menuState = LocalMenuState.current

    val playlist by viewModel.playlist.collectAsState()
    val tracks by viewModel.tracks.collectAsState()
    val likedTracks by com.metrolist.music.playback.SpotifyLikeCache.liked.collectAsState()
    // Downloaded state per track: the track's own download, or the one under its matched YouTube id.
    // The playlist rows used to show none, so nobody could see which tracks were already on the phone.
    val downloads by downloadUtil.visibleDownloads.collectAsState()
    val spotifyToYt by androidx.compose.runtime.produceState<Map<String, String>>(initialValue = emptyMap(), tracks, downloads.size) {
        value = if (tracks.isEmpty()) {
            emptyMap()
        } else {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                tracks.chunked(400).flatMap { chunk -> database.getSpotifyMatchesBySpotifyIds(chunk.map { it.id }) }
                    .associate { it.spotifyId to it.youtubeId }
            }
        }
    }
    val isLoading by viewModel.isLoading.collectAsState()
    val allLoaded by viewModel.allLoaded.collectAsState()
    val isRefreshing by viewModel.isRefreshing.collectAsState()
    val error by viewModel.error.collectAsState()
    val mutationError by viewModel.mutationError.collectAsState()

    val mediaMetadata by playerConnection.mediaMetadata.collectAsState()
    val isPlaying by playerConnection.isPlaying.collectAsState()
    val currentSpotifyId by produceState<String?>(initialValue = null, mediaMetadata?.id) {
        value = com.metrolist.music.playback.SpotifyMetadataRegistry.catalogIdOf(database, mediaMetadata?.id)
    }

    val (sortType, onSortTypeChange) = rememberEnumPreference(
        SpotifyPlaylistSortTypeKey,
        SpotifySortType.ORIGINAL,
    )
    val (sortDescending, onSortDescendingChange) = rememberPreference(
        SpotifyPlaylistSortDescendingKey,
        true,
    )

    var locked by rememberSaveable { mutableStateOf(true) }

    val coroutineScope = rememberCoroutineScope()
    val lazyListState = rememberLazyListState()
    val pullRefreshState = rememberPullToRefreshState()

    val mapper = remember { SpotifyYouTubeMapper(database) }

    var isSearching by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable(stateSaver = TextFieldValue.Saver) {
        mutableStateOf(TextFieldValue())
    }

    var showRenameDialog by rememberSaveable { mutableStateOf(false) }
    var showOverflowMenu by remember { mutableStateOf(false) }
    val snackbarHostState = remember { SnackbarHostState() }

    // Per-playlist batch download (progress/cancel scoped to this playlist only).
    val allDownloadProgress by SpotifyBatchDownload.progressBySource.collectAsState()
    val playlistDownloadSourceId = "playlist_${viewModel.playlistId}"
    val playlistDownloadProgress = allDownloadProgress[playlistDownloadSourceId]
    val selection = com.metrolist.music.ui.component.rememberTrackSelection()
    fun downloadTracks(toDownload: List<com.metrolist.spotify.models.SpotifyTrack>) {
        if (toDownload.isNotEmpty()) {
            Timber.d("SpotifyPlaylistDownload: started, ${toDownload.size} tracks")
            Toast.makeText(
                context,
                context.getString(R.string.spotify_download_started, toDownload.size),
                Toast.LENGTH_SHORT,
            ).show()
            val appContext = context.applicationContext
            SpotifyBatchDownload.start(
                appContext = appContext,
                sourceId = playlistDownloadSourceId,
                tracks = toDownload,
                mapper = mapper,
                label = playlist?.name.orEmpty(),
                downloads = downloadUtil.downloads,
                database = database,
                // Everything from a playlist lands together in one folder named after it.
                folderName = playlist?.name?.takeIf { it.isNotBlank() } ?: "Playlist",
                onFinished = { result ->
                    Toast.makeText(
                        appContext,
                        appContext.getString(
                            R.string.spotify_dl_finished,
                            result.current, result.skipped, result.failed,
                        ),
                        Toast.LENGTH_LONG,
                    ).show()
                },
            )
        }
    }
    val startPlaylistDownload: () -> Unit = {
        if (allLoaded) {
            com.metrolist.music.ui.component.BatchMarks.started(context, playlistDownloadSourceId)
            downloadTracks(tracks)
        }
    }
    val swipeRemoveEnabled by rememberPreference(SwipeToRemoveSongKey, defaultValue = false)

    LaunchedEffect(mutationError) {
        mutationError?.let { msg ->
            snackbarHostState.showSnackbar(
                message = msg,
                duration = SnackbarDuration.Short,
            )
            viewModel.clearMutationError()
        }
    }

    val playlistItems by viewModel.playlistItems.collectAsState()

    val sortedItems = remember(playlistItems, sortType, sortDescending) {
        val sorted = when (sortType) {
            SpotifySortType.ORIGINAL -> playlistItems
            SpotifySortType.NAME -> playlistItems.sortedBy { it.track?.name?.lowercase() ?: "" }
            SpotifySortType.ARTIST -> playlistItems.sortedBy {
                it.track?.artists?.firstOrNull()?.name?.lowercase() ?: ""
            }
            SpotifySortType.DURATION -> playlistItems.sortedBy { it.track?.durationMs ?: 0 }
        }
        if (sortDescending) sorted.reversed() else sorted
    }

    val mutableItems = remember { mutableStateListOf<SpotifyPlaylistTrack>() }
    // While this list is open, a track of it queued by hand goes on with the list once the queue runs out on it.
    com.metrolist.music.playback.OpenListEffect { mediaId ->
        val list = mutableItems.mapNotNull { it.track }
        val id = com.metrolist.music.playback.OpenAlbum.catalogIdOf(mediaId, spotifyToYt)
        val index = list.indexOfFirst { it.id == id }
        if (index < 0) null else SpotifyPlaylistQueue(playlistId = viewModel.playlistId, initialTracks = list, startIndex = index, mapper = viewModel.mapper)
    }
    LaunchedEffect(sortedItems) {
        if (sortedItems.isEmpty() && mutableItems.isEmpty()) return@LaunchedEffect
        val currentUids = mutableItems.map { it.uid }
        val newUids = sortedItems.map { it.uid }
        if (currentUids != newUids) {
            mutableItems.clear()
            mutableItems.addAll(sortedItems)
        }
    }

    val filteredItems = remember(mutableItems.toList(), query) {
        if (query.text.isEmpty()) {
            mutableItems.toList()
        } else {
            mutableItems.filter { item ->
                val t = item.track ?: return@filter false
                t.name.contains(query.text, ignoreCase = true) ||
                    t.artists.any { it.name.contains(query.text, ignoreCase = true) }
            }
        }
    }

    val headerItems = 2
    var dragInfo by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    val reorderableState = rememberReorderableLazyListState(
        lazyListState = lazyListState,
        scrollThresholdPadding = selection.dragScrollPadding(LocalPlayerAwareWindowInsets.current.asPaddingValues()),
    ) { from, to ->
        if (to.index >= headerItems && from.index >= headerItems) {
            val currentDragInfo = dragInfo
            dragInfo = if (currentDragInfo == null) {
                (from.index - headerItems) to (to.index - headerItems)
            } else {
                currentDragInfo.first to (to.index - headerItems)
            }
            mutableItems.move(from.index - headerItems, to.index - headerItems)
        }
    }

    LaunchedEffect(reorderableState.isAnyItemDragging) {
        if (!reorderableState.isAnyItemDragging) {
            dragInfo?.let { (from, to) ->
                // Positions on screen; the playlist itself runs the other way when shown reversed.
                val last = mutableItems.size - 1
                if (sortDescending) viewModel.moveTrack(last - from, last - to) else viewModel.moveTrack(from, to)
                dragInfo = null
            }
        }
    }

    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(isSearching) {
        if (isSearching) {
            focusRequester.requestFocus()
        }
    }

    BackHandler(enabled = isSearching) {
        isSearching = false
        query = TextFieldValue()
    }

    PullToRefreshBox(
        state = pullRefreshState,
        isRefreshing = isRefreshing,
        onRefresh = viewModel::refresh,
        indicator = {
            Indicator(
                isRefreshing = isRefreshing,
                state = pullRefreshState,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(LocalPlayerAwareWindowInsets.current.asPaddingValues()),
            )
        },
        modifier = Modifier.fillMaxSize(),
    ) {
        LazyColumn(
            state = lazyListState,
            contentPadding = LocalPlayerAwareWindowInsets.current.asPaddingValues(),
        ) {
            // Playlist header
            item(key = "header") {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                ) {
                    val coverUrl = playlist?.images
                        ?.firstOrNull { (it.width ?: 0) >= 300 }?.url
                        ?: playlist?.images?.firstOrNull()?.url
                    if (coverUrl != null) {
                        // As on an album: tap opens it full screen (zoomable), long press saves it.
                        val coverViewer = com.metrolist.music.ui.component.rememberCoverViewerState()
                        val coverName = playlist?.name.orEmpty()
                        val largestUrl = playlist?.images?.maxByOrNull { it.width ?: 0 }?.url ?: coverUrl
                        coverViewer.Content()
                        coil3.compose.AsyncImage(
                            model = coverUrl,
                            contentDescription = playlist?.name,
                            contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                            modifier = Modifier
                                .align(Alignment.CenterHorizontally)
                                .size(240.dp)
                                .coverSource(coverViewer)
                                .clip(androidx.compose.foundation.shape.RoundedCornerShape(com.metrolist.music.constants.ThumbnailCornerRadius))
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
                        text = playlist?.name ?: "",
                        style = MaterialTheme.typography.headlineSmall,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = playlist?.owner?.displayName ?: "",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    val totalDurationMs = remember(tracks) { tracks.sumOf { it.durationMs.toLong() } }
                    Text(
                        text = buildString {
                            append(pluralStringResource(R.plurals.n_song, tracks.size, tracks.size))
                            if (totalDurationMs > 0) {
                                append(" • ")
                                append(makeTimeString(totalDurationMs))
                            }
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    val downloadedCount = com.metrolist.music.ui.component.rememberDownloadedCount(tracks)
                    if (!isLoading && tracks.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(12.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            // Play all button
                            androidx.compose.material3.Button(
                                onClick = {
                    playerConnection.playQueue(
                        SpotifyPlaylistQueue(
                            playlistId = viewModel.playlistId,
                            initialTracks = sortedItems.mapNotNull { it.track },
                            startIndex = 0,
                            mapper = viewModel.mapper,
                        )
                    )
                                },
                            ) {
                                Icon(
                                    painterResource(R.drawable.play),
                                    contentDescription = null,
                                    modifier = Modifier.size(20.dp),
                                )
                                Spacer(modifier = Modifier.size(8.dp))
                                Text(stringResource(R.string.play))
                            }
                            Spacer(modifier = Modifier.size(8.dp))
                            // "Download all" for this playlist; turns into Cancel while it runs.
                            if (playlistDownloadProgress != null) {
                                androidx.compose.material3.OutlinedButton(
                                    onClick = { SpotifyBatchDownload.cancel(playlistDownloadSourceId) },
                                ) {
                                    Icon(painterResource(R.drawable.close), null, Modifier.size(20.dp))
                                    Spacer(modifier = Modifier.size(8.dp))
                                    Text(stringResource(R.string.cancel))
                                }
                            } else {
                                com.metrolist.music.ui.component.DownloadOrShare(
                                    downloaded = downloadedCount,
                                    total = tracks.size,
                                    downloadedIds = { SpotifyBatchDownload.downloadedMediaIds(database, tracks) },
                                    onDownloadRest = { startPlaylistDownload() },
                                    card = playlist?.takeIf { it.id.isNotBlank() && it.id != com.metrolist.yandex.YandexIds.LIKED_SONGS_ID }?.let { p ->
                                        com.metrolist.music.friends.ChatMusic(
                                            com.metrolist.music.utils.AppLinks.Kind.PLAYLIST, p.id, p.name, p.owner?.displayName.orEmpty(),
                                            p.images.firstOrNull()?.url, count = p.tracks?.total ?: 0,
                                        )
                                    },
                                ) {
                                    androidx.compose.material3.OutlinedButton(
                                        onClick = { startPlaylistDownload() },
                                        enabled = allLoaded && downloadedCount < tracks.size,
                                    ) {
                                        Icon(painterResource(R.drawable.download), null, Modifier.size(20.dp))
                                        Spacer(modifier = Modifier.size(8.dp))
                                        Text(com.metrolist.music.ui.component.batchDownloadLabel(downloadedCount, tracks.size))
                                    }
                                }
                            }
                            // Someone else's Spotify playlist (found in search): a heart puts it in the
                            // library or takes it out, as on an album. Not on the user's own ones —
                            // taking those "out of the library" would unfollow them.
                            val savableId = playlist?.id?.takeIf { it.isNotBlank() && it != com.metrolist.music.catalog.Catalog.SPOTIFY_LIKED_ID }
                            var playlistSaved by androidx.compose.runtime.remember(savableId) { mutableStateOf<Boolean?>(null) }
                            LaunchedEffect(savableId) {
                                if (savableId == null) return@LaunchedEffect
                                val mine = com.metrolist.music.catalog.Catalog.spotifyMyId()
                                val own = mine != null && mine == playlist?.owner?.id
                                playlistSaved = if (own) null else com.metrolist.music.catalog.Catalog.isPlaylistSaved(savableId)?.getOrNull()
                            }
                            playlistSaved?.let { saved ->
                                val heartTint by androidx.compose.animation.animateColorAsState(
                                    if (saved) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                                    label = "playlistHeart",
                                )
                                androidx.compose.material3.IconButton(
                                    onClick = {
                                        val id = savableId ?: return@IconButton
                                        playlistSaved = !saved
                                        coroutineScope.launch {
                                            com.metrolist.music.catalog.Catalog.setPlaylistSaved(id, !saved)
                                                .onFailure { playlistSaved = saved }
                                        }
                                    },
                                ) {
                                    Icon(
                                        painterResource(if (saved) R.drawable.favorite else R.drawable.favorite_border),
                                        contentDescription = null,
                                        tint = heartTint,
                                    )
                                }
                            }
                            // A link to the playlist, beside the download button (it used to sit in the top bar).
                            com.metrolist.music.ui.component.ShareLinkButton(
                                com.metrolist.music.utils.AppLinks.Kind.PLAYLIST,
                                playlist?.id?.takeIf { it.isNotBlank() && it != com.metrolist.yandex.YandexIds.LIKED_SONGS_ID },
                                playlist?.name,
                                playlist?.owner?.displayName,
                                files = { SpotifyBatchDownload.downloadedMediaIds(database, tracks) },
                            )
                        }
                        com.metrolist.music.ui.component.BatchDownloadProgress(
                            progress = playlistDownloadProgress,
                            downloaded = downloadedCount,
                            total = tracks.size,
                        )
                        if (playlistDownloadProgress == null) com.metrolist.music.ui.component.DownloadIssuesLink(tracks)
                        if (allLoaded) com.metrolist.music.ui.component.ResumeUnfinishedBatch(playlistDownloadSourceId, tracks, playlistDownloadProgress != null, downloads, spotifyToYt) { startPlaylistDownload() }
                    }
                }
            }

            if (!isLoading && tracks.isNotEmpty()) {
                item(key = "sort") {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(horizontal = 16.dp),
                    ) {
                        SortHeader(
                            sortType = sortType,
                            sortDescending = sortDescending,
                            onSortTypeChange = onSortTypeChange,
                            onSortDescendingChange = onSortDescendingChange,
                            sortTypeText = { type ->
                                when (type) {
                                    SpotifySortType.ORIGINAL -> R.string.sort_by_original
                                    SpotifySortType.NAME -> R.string.sort_by_name
                                    SpotifySortType.ARTIST -> R.string.sort_by_artist
                                    SpotifySortType.DURATION -> R.string.sort_by_duration
                                }
                            },
                            modifier = Modifier.weight(1f),
                        )
                        androidx.compose.material3.IconButton(
                            onClick = { locked = !locked },
                            modifier = Modifier.padding(horizontal = 6.dp),
                        ) {
                            Icon(
                                painter = painterResource(
                                    if (locked) R.drawable.lock else R.drawable.lock_open,
                                ),
                                contentDescription = null,
                            )
                        }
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
                        androidx.compose.material3.OutlinedButton(
                            onClick = { viewModel.retry() },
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

            val displayItems = if (isSearching) filteredItems else mutableItems.toList()
            // Tracks can be dragged in the playlist's own order: with the lock open, or while picking
            // tracks (as on an album).
            // Either way round: the list opens newest first ("original order", reversed).
            val orderable = sortType == SpotifySortType.ORIGINAL && !isSearching
            val reorderEnabled = orderable && (!locked || selection.active)
            itemsIndexed(
                items = displayItems,
                key = { index, item -> item.uid ?: "item_${item.track?.id}_$index" },
            ) { index, item ->
                val track = item.track ?: return@itemsIndexed
                ReorderableItem(
                    state = reorderableState,
                    key = item.uid ?: "item_${track.id}_$index",
                ) {
                    val currentTrack by rememberUpdatedState(track)
                    val thumbnailUrl = SpotifyMapper.getTrackThumbnail(track)
                    val originalIndex = if (isSearching) {
                        mutableItems.indexOfFirst { it.uid == item.uid }.coerceAtLeast(0)
                    } else {
                        index
                    }

                    val dismissBoxState = rememberSwipeToDismissBoxState(
                        positionalThreshold = { totalDistance -> totalDistance },
                    )
                    var processedDismiss by remember { mutableStateOf(false) }
                    LaunchedEffect(dismissBoxState.currentValue) {
                        val dv = dismissBoxState.currentValue
                        if (swipeRemoveEnabled && !processedDismiss && (
                                dv == SwipeToDismissBoxValue.StartToEnd ||
                                    dv == SwipeToDismissBoxValue.EndToStart
                                )
                        ) {
                            processedDismiss = true
                            viewModel.removeTrack(currentTrack)
                            coroutineScope.launch {
                                val result = snackbarHostState.showSnackbar(
                                    message = context.getString(R.string.spotify_track_removed),
                                    actionLabel = context.getString(R.string.undo),
                                    duration = SnackbarDuration.Short,
                                )
                                if (result == SnackbarResult.ActionPerformed) {
                                    viewModel.addTracks(
                                        listOf(currentTrack.uri ?: "spotify:track:${currentTrack.id}"),
                                    )
                                }
                            }
                        }
                        if (dv == SwipeToDismissBoxValue.Settled) {
                            processedDismiss = false
                        }
                    }

                    val isActive = currentSpotifyId != null && currentSpotifyId == track.id
                    // A heart before the artist for liked tracks, as on an album.
                    val trackLiked = com.metrolist.music.playback.SpotifyLikeCache.isSongLiked(track, likedTracks) ||
                        com.metrolist.music.playback.rememberCatalogTrackLiked(database, track.id, spotifyToYt[track.id])
                    val content: @Composable () -> Unit = {
                        com.metrolist.music.ui.component.BlockedAware(track.id) { ListItem(
                            title = track.name,
                            subtitle = joinByBullet(
                                track.artists.joinToString { it.name },
                                makeTimeString((track.durationMs).toLong()),
                            ),
                            isActive = isActive,
                            badges = {
                                if (trackLiked) {
                                    Icon(
                                        painterResource(R.drawable.favorite),
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.error,
                                        modifier = Modifier.size(18.dp).padding(end = 2.dp),
                                    )
                                }
                            },
                            thumbnailContent = {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    // While tracks are being picked, a handle to drag them, as on an album.
                                    com.metrolist.music.ui.component.SelectionDragHandle(
                                        visible = selection.active && orderable,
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
                                        shape = RoundedCornerShape(ThumbnailCornerRadius),
                                        modifier = Modifier.size(ListThumbnailSize),
                                    )
                                }
                            },
                            trailingContent = {
                                if (reorderEnabled && !selection.active) {
                                    com.metrolist.music.ui.component.IconButton(
                                        onClick = { },
                                        onLongClick = { },
                                        modifier = Modifier.draggableHandle(),
                                    ) {
                                        Icon(
                                            painter = painterResource(R.drawable.drag_handle),
                                            contentDescription = null,
                                        )
                                    }
                                } else {
                                    val trackDownloadState = com.metrolist.music.ui.component.bestDownloadState(
                                        downloads[com.metrolist.music.resolver.FallbackIds.of(track.id)],
                                        spotifyToYt[track.id]?.let { downloads[it] },
                                    )
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        // Play counts make room for the ticks while tracks are being picked.
                                        track.playCount?.takeIf { it > 0 }?.let { plays ->
                                            androidx.compose.animation.AnimatedVisibility(
                                                visible = !selection.active,
                                                enter = androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(200)) +
                                                    androidx.compose.animation.expandHorizontally(androidx.compose.animation.core.tween(240)),
                                                exit = androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(150)) +
                                                    androidx.compose.animation.shrinkHorizontally(androidx.compose.animation.core.tween(220)),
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
                                        com.metrolist.music.ui.component.Icon.Download(trackDownloadState)
                                        com.metrolist.music.ui.component.TrackSelectionCheck(selection.active, selection.isSelected(track.id)) {
                                            selection.toggle(track.id)
                                        }
                                    }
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
                                        val found = if (isSearching) displayItems.mapNotNull { it.track } else null
                                        playerConnection.playQueue(
                                            if (found != null) {
                                                com.metrolist.music.playback.queues.SearchResultsQueue(tracks = found, startIndex = found.indexOfFirst { it.id == track.id }.coerceAtLeast(0), mapper = viewModel.mapper)
                                            } else {
                                                SpotifyPlaylistQueue(
                                                    playlistId = viewModel.playlistId,
                                                    initialTracks = mutableItems.mapNotNull { it.track },
                                                    startIndex = originalIndex,
                                                    mapper = viewModel.mapper,
                                                )
                                            },
                                        )
                                    },
                                    onLongClick = {
                                        menuState.show {
                                            PlayerMenu(
                                                mediaMetadata = track.toSongItem().toMediaMetadata(),
                                                spotifyTrack = track,
                                                navController = navController,
                                                isCurrentTrack = false,
                                                onRemoveFromPlaylist = {
                                                    viewModel.removeTrack(track)
                                                    Toast.makeText(
                                                        context,
                                                        context.getString(R.string.spotify_track_removed),
                                                        Toast.LENGTH_SHORT,
                                                    ).show()
                                                },
                                                onDismiss = menuState::dismiss,
                                            )
                                        }
                                    },
                                ),
                        ) }
                    }

                    if (locked || !swipeRemoveEnabled) {
                        Box(modifier = Modifier.animateItem()) {
                            content()
                        }
                    } else {
                        SwipeToDismissBox(
                            state = dismissBoxState,
                            backgroundContent = {},
                            modifier = Modifier.animateItem(),
                        ) {
                            content()
                        }
                    }
                }
            }
            item(key = "selection_space") { com.metrolist.music.ui.component.TrackSelectionSpacer(selection) }
        }

        DraggableScrollbar(
            modifier = Modifier
                .padding(LocalPlayerAwareWindowInsets.current.asPaddingValues())
                .align(Alignment.CenterEnd),
            scrollState = lazyListState,
            headerItems = headerItems,
        )

        TopAppBar(
            title = {
                if (isSearching) {
                    TextField(
                        value = query,
                        onValueChange = { query = it },
                        placeholder = {
                            Text(
                                text = stringResource(R.string.search),
                                style = MaterialTheme.typography.titleLarge,
                            )
                        },
                        singleLine = true,
                        textStyle = MaterialTheme.typography.titleLarge,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        colors = TextFieldDefaults.colors(
                            focusedContainerColor = Color.Transparent,
                            unfocusedContainerColor = Color.Transparent,
                            focusedIndicatorColor = Color.Transparent,
                            unfocusedIndicatorColor = Color.Transparent,
                            disabledIndicatorColor = Color.Transparent,
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .focusRequester(focusRequester),
                    )
                } else {
                    Text(playlist?.name ?: stringResource(R.string.playlists))
                }
            },
            navigationIcon = {
                IconButton(
                    onClick = {
                        if (isSearching) {
                            isSearching = false
                            query = TextFieldValue()
                        } else {
                            navController.navigateUp()
                        }
                    },
                    onLongClick = {
                        if (!isSearching) {
                            navController.backToMain()
                        }
                    },
                ) {
                    Icon(
                        painterResource(R.drawable.arrow_back),
                        contentDescription = null,
                    )
                }
            },
            actions = {
                if (!isSearching) {
                    com.metrolist.music.ui.component.TrackSelectionActions(selection, tracks.map { it.id })
                }
                if (!isSearching && !selection.active) {
                    IconButton(
                        onClick = { isSearching = true },
                        onLongClick = {},
                    ) {
                        Icon(
                            painterResource(R.drawable.search),
                            contentDescription = null,
                        )
                    }

                    Box {
                        IconButton(
                            onClick = { showOverflowMenu = true },
                            onLongClick = {},
                        ) {
                            Icon(
                                painterResource(R.drawable.more_vert),
                                contentDescription = null,
                            )
                        }
                        DropdownMenu(
                            expanded = showOverflowMenu,
                            onDismissRequest = { showOverflowMenu = false },
                        ) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.spotify_rename_playlist)) },
                                leadingIcon = {
                                    Icon(
                                        painterResource(R.drawable.edit),
                                        contentDescription = null,
                                    )
                                },
                                onClick = {
                                    showOverflowMenu = false
                                    showRenameDialog = true
                                },
                            )
                        }
                    }
                }
            },
        )

        com.metrolist.music.ui.component.TrackSelectionBar(
            selection = selection,
            onDownload = { keys -> downloadTracks(tracks.filter { it.id in keys }); selection.stop() },
            songIdsForPlaylist = { keys -> com.metrolist.music.ui.component.SelectedTracks.songIdsOf(database, mapper, tracks.filter { it.id in keys }) },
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

        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier.align(Alignment.BottomCenter),
        )
    }

    if (showRenameDialog) {
        RenamePlaylistDialog(
            currentName = playlist?.name ?: "",
            onConfirm = { newName ->
                viewModel.renamePlaylist(newName)
                showRenameDialog = false
            },
            onDismiss = { showRenameDialog = false },
        )
    }
}

@Composable
private fun RenamePlaylistDialog(
    currentName: String,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var name by rememberSaveable { mutableStateOf(currentName) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.spotify_rename_playlist)) },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text(stringResource(R.string.spotify_playlist_name_label)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(name) },
                enabled = name.isNotBlank() && name != currentName,
                shape = com.metrolist.music.ui.theme.tuiButtonShape(),
            ) {
                Text(stringResource(android.R.string.ok))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, shape = com.metrolist.music.ui.theme.tuiButtonShape()) {
                Text(stringResource(android.R.string.cancel))
            }
        },
    )
}
