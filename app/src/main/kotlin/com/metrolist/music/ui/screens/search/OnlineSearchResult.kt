/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.ui.screens.search

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.navigation.NavController
import com.metrolist.innertube.YouTube.SearchFilter.Companion.FILTER_ALBUM
import com.metrolist.innertube.YouTube.SearchFilter.Companion.FILTER_ARTIST
import com.metrolist.innertube.YouTube.SearchFilter.Companion.FILTER_COMMUNITY_PLAYLIST
import com.metrolist.innertube.YouTube.SearchFilter.Companion.FILTER_EPISODE
import com.metrolist.innertube.YouTube.SearchFilter.Companion.FILTER_FEATURED_PLAYLIST
import com.metrolist.innertube.YouTube.SearchFilter.Companion.FILTER_PODCAST
import com.metrolist.innertube.YouTube.SearchFilter.Companion.FILTER_PROFILE
import com.metrolist.innertube.YouTube.SearchFilter.Companion.FILTER_SONG
import com.metrolist.innertube.YouTube.SearchFilter.Companion.FILTER_VIDEO
import com.metrolist.innertube.models.AlbumItem
import com.metrolist.innertube.models.ArtistItem
import com.metrolist.innertube.models.EpisodeItem
import com.metrolist.innertube.models.PlaylistItem
import com.metrolist.innertube.models.PodcastItem
import com.metrolist.innertube.models.SongItem
import com.metrolist.music.extensions.toMediaItem
import com.metrolist.innertube.models.WatchEndpoint
import com.metrolist.innertube.models.YTItem
import com.metrolist.music.LocalDatabase
import com.metrolist.music.LocalPlayerAwareWindowInsets
import com.metrolist.music.LocalPlayerConnection
import com.metrolist.music.R
import com.metrolist.music.constants.HideVideoSongsKey
import com.metrolist.music.constants.MiniPlayerBottomSpacing
import com.metrolist.music.constants.MiniPlayerHeight
import com.metrolist.music.constants.NavigationBarHeight
import com.metrolist.music.constants.PauseSearchHistoryKey
import com.metrolist.music.db.entities.SearchHistory
import com.metrolist.music.models.toMediaMetadata
import com.metrolist.music.playback.queues.SpotifyQueue
import com.metrolist.music.playback.queues.YouTubeQueue
import com.metrolist.music.ui.component.ChipsRow
import com.metrolist.music.ui.component.EmptyPlaceholder
import com.metrolist.music.ui.component.HideOnScrollFAB
import com.metrolist.music.ui.component.LocalMenuState
import com.metrolist.music.ui.component.NavigationTitle
import com.metrolist.music.ui.component.YouTubeListItem
import com.metrolist.music.ui.component.shimmer.ListItemPlaceHolder
import com.metrolist.music.ui.component.shimmer.ShimmerHost
import com.metrolist.music.ui.menu.YouTubeAlbumMenu
import com.metrolist.music.ui.menu.YouTubeArtistMenu
import com.metrolist.music.ui.menu.YouTubePlaylistMenu
import com.metrolist.music.ui.menu.YouTubeSongMenu
import com.metrolist.music.utils.rememberPreference
import com.metrolist.music.utils.isSpotifyId
import com.metrolist.music.utils.stripSpotifyPrefix
import com.metrolist.music.utils.toSpotifyTrackStub
import com.metrolist.music.viewmodels.OnlineSearchViewModel
import com.metrolist.innertube.YouTube
import com.metrolist.spotify.Spotify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.net.URLDecoder
import java.net.URLEncoder

@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)
/** How long a tapped search result waits for the catalog's full track before playing the list's data. */
private const val FULL_TRACK_WAIT_MS = 400L

@Composable
fun OnlineSearchResult(
    navController: NavController,
    viewModel: OnlineSearchViewModel = hiltViewModel(),
    pureBlack: Boolean = false,
    savedStateHandle: SavedStateHandle? = null
) {
    val database = LocalDatabase.current
    val menuState = LocalMenuState.current
    val playerConnection = LocalPlayerConnection.current ?: return
    val haptic = LocalHapticFeedback.current
    val isPlaying by playerConnection.isEffectivelyPlaying.collectAsState()
    val mediaMetadata by playerConnection.mediaMetadata.collectAsState()

    val coroutineScope = rememberCoroutineScope()
    val lazyListState = rememberLazyListState()
    val focusManager = LocalFocusManager.current
    val focusRequester = remember { FocusRequester() }
    val scrollToTopCount by savedStateHandle
        ?.getStateFlow("scrollToTopCount", 0)
        ?.collectAsState(initial = 0) ?: remember { mutableIntStateOf(0) }

    var lastHandledCount by rememberSaveable { mutableIntStateOf(0) }
    var isSearchFocused by remember { mutableStateOf(false) }
    val isSpotifySearch by viewModel.isSpotifySearch.collectAsState()
    val searchTarget by viewModel.searchTarget.collectAsState()
    val keyboardController = LocalSoftwareKeyboardController.current

    LaunchedEffect(scrollToTopCount) {
        if (scrollToTopCount > lastHandledCount) {
            lastHandledCount = scrollToTopCount
            kotlinx.coroutines.delay(100)
            try {
                focusRequester.requestFocus()
                keyboardController?.show()
            } catch (e: Exception) {
            }
            // Set focused AFTER requesting focus, not before

            isSearchFocused = true
        }
    }

    val pauseSearchHistory by rememberPreference(PauseSearchHistoryKey, defaultValue = false)
    val hideVideoSongs by rememberPreference(HideVideoSongsKey, defaultValue = false)

    // The source can be changed without going back to the search box; the results are then loaded
    // again from the new source. The navigation waits for the preference to be written, otherwise
    // the new screen would read the old value.
    var searchSource by com.metrolist.music.utils.rememberEnumPreference(
        com.metrolist.music.constants.SearchSourceKey,
        com.metrolist.music.constants.SearchSource.ONLINE,
    )
    var pendingSource by remember { mutableStateOf<com.metrolist.music.constants.SearchSource?>(null) }

    BackHandler(enabled = isSearchFocused) {
        isSearchFocused = false
        focusManager.clearFocus()
    }

    // Extract query from navigation arguments
    val encodedQuery = navController.currentBackStackEntry?.arguments?.getString("query") ?: ""
    val decodedQuery =
        remember(encodedQuery) {
            try {
                URLDecoder.decode(encodedQuery, "UTF-8")
            } catch (e: Exception) {
                encodedQuery
            }
        }

    var query by rememberSaveable(stateSaver = TextFieldValue.Saver) {
        mutableStateOf(TextFieldValue(decodedQuery, TextRange(decodedQuery.length)))
    }

    LaunchedEffect(searchSource, pendingSource) {
        val target = pendingSource ?: return@LaunchedEffect
        if (searchSource != target) return@LaunchedEffect
        pendingSource = null
        if (target == com.metrolist.music.constants.SearchSource.LOCAL) {
            navController.navigateUp()
        } else {
            val encoded = URLEncoder.encode(decodedQuery, "UTF-8")
            navController.navigate("search/$encoded") {
                popUpTo("search/$encoded") { inclusive = true }
            }
        }
    }

    val onSearch: (String) -> Unit =
        remember {
            { searchQuery ->
                if (searchQuery.isNotEmpty()) {
                    isSearchFocused = false
                    focusManager.clearFocus()

                    navController.navigate("search/${URLEncoder.encode(searchQuery, "UTF-8")}") {
                        popUpTo("search/${URLEncoder.encode(decodedQuery, "UTF-8")}") {
                            inclusive = true
                        }

                        if (!pauseSearchHistory) {
                            coroutineScope.launch(Dispatchers.IO) {
                                database.query {
                                    insert(SearchHistory(query = searchQuery))
                                }
                            }
                        }
                    }
                }
            }
        }

    // Update query when decodedQuery changes
    LaunchedEffect(decodedQuery) {
        query = TextFieldValue(decodedQuery, TextRange(decodedQuery.length))
    }

    // Clear video filter if hideVideoSongs setting is enabled and filter is set to FILTER_VIDEO
    LaunchedEffect(hideVideoSongs) {
        if (hideVideoSongs && viewModel.filter.value == FILTER_VIDEO) {
            viewModel.filter.value = null
        }
    }

    val searchFilter by viewModel.filter.collectAsState()
    val spotifyFilterValue by viewModel.spotifyFilter.collectAsState()
    val searchSummary = viewModel.summaryPage

    val itemsPage by remember(searchFilter, spotifyFilterValue, isSpotifySearch) {
        derivedStateOf {
            if (isSpotifySearch) {
                spotifyFilterValue?.let { viewModel.viewStateMap[it] }
            } else {
                searchFilter?.value?.let { viewModel.viewStateMap[it] }
            }
        }
    }

    // Unified "no active filter" check: YouTube uses `searchFilter`, Spotify uses `spotifyFilterValue`.
    // When null, the summary page is rendered; otherwise the filtered `itemsPage`.
    val isShowingSummary = if (isSpotifySearch) spotifyFilterValue == null else searchFilter == null

    LaunchedEffect(lazyListState) {
        snapshotFlow {
            lazyListState.layoutInfo.visibleItemsInfo.any { it.key == "loading" }
        }.collect { shouldLoadMore ->
            if (!shouldLoadMore) return@collect
            viewModel.loadMore()
        }
    }

    // The songs the search shows, in the order shown: a tap plays them from the one tapped.
    fun shownSongs(): List<SongItem> =
        (if (isShowingSummary) searchSummary?.summaries?.flatMap { it.items } else itemsPage?.items)
            .orEmpty().filterIsInstance<SongItem>().distinctBy { it.id }

    val ytItemContent: @Composable LazyItemScope.(YTItem) -> Unit = { item: YTItem ->
        val longClick = {
            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
            menuState.show {
                when (item) {
                    is SongItem -> {
                        YouTubeSongMenu(
                            song = item,
                            navController = navController,
                            onDismiss = menuState::dismiss,
                        )
                    }

                    is AlbumItem -> {
                        YouTubeAlbumMenu(
                            albumItem = item,
                            navController = navController,
                            onDismiss = menuState::dismiss,
                        )
                    }

                    is ArtistItem -> {
                        YouTubeArtistMenu(
                            artist = item,
                            onDismiss = menuState::dismiss,
                        )
                    }

                    is PlaylistItem -> {
                        YouTubePlaylistMenu(
                            playlist = item,
                            coroutineScope = coroutineScope,
                            onDismiss = menuState::dismiss,
                        )
                    }

                    is PodcastItem -> {
                        YouTubePlaylistMenu(
                            playlist = item.asPlaylistItem(),
                            coroutineScope = coroutineScope,
                            onDismiss = menuState::dismiss,
                        )
                    }

                    is EpisodeItem -> {
                        YouTubeSongMenu(
                            song = item.asSongItem(),
                            navController = navController,
                            onDismiss = menuState::dismiss,
                        )
                    }
                }
            }
        }
        YouTubeListItem(
            item = item,
            isActive =
                when (item) {
                    is SongItem -> mediaMetadata?.id == item.id
                    is AlbumItem -> mediaMetadata?.album?.id == item.id
                    is EpisodeItem -> mediaMetadata?.id == item.id
                    else -> false
                },
            isPlaying = isPlaying,
            trailingContent = {
                IconButton(
                    onClick = longClick,
                ) {
                    Icon(
                        painter = painterResource(R.drawable.more_vert),
                        contentDescription = null,
                    )
                }
            },
            modifier =
                Modifier
                    .combinedClickable(
                        onClick = {
                            when (item) {
                                is SongItem -> {
                                    if (item.id == mediaMetadata?.id) {
                                        playerConnection.togglePlayPause()
                                    } else if (item.id.isSpotifyId()) {
                                        // Spotify search result: upgrade the lossy list stub into a
                                        // full track (duration + ISRC) before resolving, so a tap
                                        // matches as accurately as playing from an album. Falls back
                                        // to the stub if the fetch fails.
                                        coroutineScope.launch {
                                            // Not waited for long: when Spotify's lookup is slow or
                                            // rate-limited the stub (with its cover) plays at once.
                                            val full = kotlinx.coroutines.withTimeoutOrNull(FULL_TRACK_WAIT_MS) {
                                                com.metrolist.music.catalog.Catalog.getTrack(item.id.stripSpotifyPrefix()).getOrNull()
                                            }
                                            val spotifyTrack = full ?: item.toSpotifyTrackStub()
                                            if (spotifyTrack != null) {
                                                // The search's songs from this one on; then (repeat
                                                // off) recommendations from the last one played.
                                                val songs = shownSongs().filter { it.id.isSpotifyId() }
                                                val tracks = songs.mapNotNull { s ->
                                                    if (s.id == item.id) spotifyTrack else s.toSpotifyTrackStub()
                                                }
                                                val index = tracks.indexOfFirst { it.id == spotifyTrack.id }
                                                playerConnection.playQueue(
                                                    if (index >= 0) {
                                                        com.metrolist.music.playback.queues.SearchResultsQueue(
                                                            tracks = tracks,
                                                            startIndex = index,
                                                            mapper = viewModel.spotifyYouTubeMapper,
                                                        )
                                                    } else {
                                                        SpotifyQueue(
                                                            initialTrack = spotifyTrack,
                                                            mapper = viewModel.spotifyYouTubeMapper,
                                                        )
                                                    },
                                                )
                                            }
                                        }
                                    } else {
                                        val songs = shownSongs().filterNot { it.id.isSpotifyId() }
                                        val index = songs.indexOfFirst { it.id == item.id }
                                        if (songs.size > 1 && index >= 0) {
                                            playerConnection.playQueue(
                                                com.metrolist.music.playback.queues.ListQueue(
                                                    items = songs.map { it.toMediaItem() },
                                                    startIndex = index,
                                                    endsWithRadio = true,
                                                ),
                                            )
                                        } else {
                                            playerConnection.playQueue(
                                                YouTubeQueue(
                                                    WatchEndpoint(videoId = item.id),
                                                    item.toMediaMetadata(),
                                                ),
                                            )
                                        }
                                    }
                                }

                                is AlbumItem -> {
                                    if (item.id.isSpotifyId()) {
                                        // Open the exact Spotify album (per-track resolution works
                                        // there) rather than a YouTube name-search guess.
                                        navController.navigate("spotify_album/${item.id.stripSpotifyPrefix()}")
                                    } else {
                                        navController.navigate("album/${item.id}")
                                    }
                                }

                                is ArtistItem -> {
                                    if (item.id.isSpotifyId()) {
                                        // Route by the exact Spotify artist id, not a YouTube name
                                        // search — the old "open first result named X" opened the
                                        // wrong same-named artist (e.g. every "Prado").
                                        navController.navigate("spotify_artist/${item.id.stripSpotifyPrefix()}")
                                    } else {
                                        navController.navigate("artist/${item.id}")
                                    }
                                }

                                is PlaylistItem -> {
                                    if (item.id.isSpotifyId()) {
                                        navController.navigate("spotify_playlist/${item.id.stripSpotifyPrefix()}")
                                    } else {
                                        navController.navigate("online_playlist/${item.id}")
                                    }
                                }

                                is PodcastItem -> {
                                    navController.navigate("online_podcast/${item.id}")
                                }

                                is EpisodeItem -> {
                                    if (item.id == mediaMetadata?.id) {
                                        playerConnection.togglePlayPause()
                                    } else {
                                        playerConnection.playQueue(
                                            YouTubeQueue(
                                                WatchEndpoint(videoId = item.id),
                                                item.toMediaMetadata(),
                                            ),
                                        )
                                    }
                                }
                            }
                        },
                        onLongClick = longClick,
                    ).animateItem(),
        )
    }

    Column(
        modifier =
            Modifier
                .fillMaxSize()
                .background(if (pureBlack) Color.Black else MaterialTheme.colorScheme.background)
                .windowInsetsPadding(WindowInsets.systemBars.only(WindowInsetsSides.Top)),
    ) {
        // Google-style SearchBar with Material 3 design
        OutlinedTextField(
            value = query,
            onValueChange = { newQuery ->
                query = newQuery
            },
            placeholder = {
                Text(
                    text = if (!isSpotifySearch) stringResource(R.string.search_yt_music) else if (searchTarget == com.metrolist.music.constants.MetadataSource.YANDEX) stringResource(R.string.search_yandex) else stringResource(R.string.search_catalog),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
            leadingIcon = {
                IconButton(
                    onClick = { navController.navigateUp() },
                ) {
                    Icon(
                        painter = painterResource(R.drawable.arrow_back),
                        contentDescription = stringResource(R.string.dismiss),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            trailingIcon = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (query.text.isNotEmpty()) {
                        IconButton(
                            onClick = {
                                query = TextFieldValue("")
                            },
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.close),
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    com.metrolist.music.ui.component.SearchSourceButton(
                        current = searchSource,
                        onSelect = { source ->
                            if (source != searchSource) {
                                searchSource = source
                                pendingSource = source
                            }
                        },
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            keyboardOptions =
                KeyboardOptions(
                    imeAction = ImeAction.Search,
                ),
            keyboardActions =
                KeyboardActions(
                    onSearch = {
                        onSearch(query.text)
                    },
                ),
            singleLine = true,
            shape = RoundedCornerShape(28.dp),
            colors =
                OutlinedTextFieldDefaults.colors(
                    focusedContainerColor =
                        if (pureBlack) {
                            MaterialTheme.colorScheme.surface
                        } else {
                            MaterialTheme.colorScheme.surfaceContainerHigh
                        },
                    unfocusedContainerColor =
                        if (pureBlack) {
                            MaterialTheme.colorScheme.surface
                        } else {
                            MaterialTheme.colorScheme.surfaceContainerHigh
                        },
                    focusedBorderColor = Color.Transparent,
                    unfocusedBorderColor = Color.Transparent,
                ),
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp)
                    .focusRequester(focusRequester)
                    .onFocusChanged { focusState ->
                        if (focusState.isFocused) {
                            isSearchFocused = true
                        }
                    },
        )

        // Which service answered this search — the same question the placeholder answers while the
        // box is still empty.
        SearchSourceLine(isSpotifySearch = isSpotifySearch, target = searchTarget)

        // Filter chips always on top of any overlay so they remain clickable while
        // the suggestion overlay is visible (see #69).
        if (isSpotifySearch) {
            ChipsRow(
                chips = listOf(
                    null to stringResource(R.string.filter_all),
                    "track" to stringResource(R.string.filter_songs),
                    "album" to stringResource(R.string.filter_albums),
                    "artist" to stringResource(R.string.filter_artists),
                    "playlist" to stringResource(R.string.filter_playlists),
                ),
                currentValue = spotifyFilterValue,
                onValueUpdate = { newFilter ->
                    viewModel.spotifyFilter.value = newFilter
                    if (isSearchFocused) {
                        isSearchFocused = false
                        focusManager.clearFocus()
                    }
                    coroutineScope.launch {
                        lazyListState.animateScrollToItem(0)
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )
        } else {
            val visibleChips =
                listOf(
                    null to stringResource(R.string.filter_all),
                    FILTER_SONG to stringResource(R.string.filter_songs),
                ).let { baseChips ->
                    if (!hideVideoSongs) {
                        baseChips + (FILTER_VIDEO to stringResource(R.string.filter_videos))
                    } else {
                        baseChips
                    }
                } +
                listOf(
                    FILTER_ALBUM to stringResource(R.string.filter_albums),
                    FILTER_ARTIST to stringResource(R.string.filter_artists),
                    FILTER_COMMUNITY_PLAYLIST to stringResource(R.string.filter_community_playlists),
                    FILTER_FEATURED_PLAYLIST to stringResource(R.string.filter_featured_playlists),
                    FILTER_PODCAST to stringResource(R.string.filter_podcasts),
                    FILTER_EPISODE to stringResource(R.string.filter_episodes),
                    FILTER_PROFILE to stringResource(R.string.filter_profiles),
                )

            ChipsRow(
                chips = visibleChips,
                currentValue = searchFilter,
                onValueUpdate = {
                    if (viewModel.filter.value != it) {
                        viewModel.filter.value = it
                    }
                    if (isSearchFocused) {
                        isSearchFocused = false
                        focusManager.clearFocus()
                    }
                    coroutineScope.launch {
                        lazyListState.animateScrollToItem(0)
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )
        }

        // Main content area below search bar and filters
        Box(modifier = Modifier.weight(1f)) {
            Column(
                modifier = Modifier.fillMaxWidth(),
            ) {
                LazyColumn(
                    state = lazyListState,
                    // Bottom only — the top inset is already handled above and would show up as a
                    // gap between the filter chips and the first result.
                    contentPadding = LocalPlayerAwareWindowInsets.current
                        .only(WindowInsetsSides.Bottom)
                        .asPaddingValues(),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    if (isShowingSummary) {
                        searchSummary?.summaries?.forEach { summary ->
                            item {
                                NavigationTitle(summary.title)
                            }

                            items(
                                items = summary.items,
                                key = { "${summary.title}/${it.id}/${summary.items.indexOf(it)}" },
                                itemContent = ytItemContent,
                            )
                        }

                        if (searchSummary?.summaries?.isEmpty() == true) {
                            item {
                                EmptyPlaceholder(
                                    icon = R.drawable.search,
                                    text = stringResource(R.string.no_results_found),
                                )
                            }
                        }
                    } else {
                        items(
                            items = itemsPage?.items.orEmpty().distinctBy { it.id },
                            key = { "filtered_${it.id}" },
                            itemContent = ytItemContent,
                        )

                        if (itemsPage?.continuation != null) {
                            item(key = "loading") {
                                ShimmerHost {
                                    repeat(3) {
                                        ListItemPlaceHolder()
                                    }
                                }
                            }
                        }

                        if (itemsPage?.items?.isEmpty() == true) {
                            item {
                                EmptyPlaceholder(
                                    icon = R.drawable.search,
                                    text = stringResource(R.string.no_results_found),
                                )
                            }
                        }
                    }

                    if (isShowingSummary && searchSummary == null || !isShowingSummary && itemsPage == null) {
                        item {
                            ShimmerHost {
                                repeat(8) {
                                    ListItemPlaceHolder()
                                }
                            }
                        }
                    }

                    item(key = "bottom_spacer") {
                        Spacer(modifier = Modifier.height(MiniPlayerHeight + MiniPlayerBottomSpacing + NavigationBarHeight))
                    }
                }
            }
            if (isSearchFocused) {
                OnlineSearchScreen(
                    query = query.text,
                    onQueryChange = { query = it },
                    navController = navController,
                    onSearch = onSearch,
                    onDismiss = {
                        isSearchFocused = false
                        focusManager.clearFocus()
                    },
                    pureBlack = pureBlack,
                )
            }
            HideOnScrollFAB(
                lazyListState = lazyListState,
                icon = R.drawable.mic,
                onClick = { navController.navigate("recognition") },
            )
        }
    }
}

/** The "Searching in X" line under the search box. */
@Composable
private fun SearchSourceLine(isSpotifySearch: Boolean, target: com.metrolist.music.constants.MetadataSource) {
    val name = if (isSpotifySearch) {
        when (target) {
            com.metrolist.music.constants.MetadataSource.YANDEX -> "Yandex Music"
            com.metrolist.music.constants.MetadataSource.VK -> "VK"
            com.metrolist.music.constants.MetadataSource.YOUTUBE -> "YouTube Music"
            else -> "Spotify"
        }
    } else {
        "YouTube Music"
    }
    Text(
        text = stringResource(R.string.search_in_source, name),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 2.dp),
    )
}
