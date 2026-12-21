/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.ui.screens.library

import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.graphics.luminance
import com.metrolist.music.ui.theme.AppThemePreset
import com.metrolist.music.ui.theme.LocalAppThemePreset
import com.metrolist.music.ui.theme.SatanicThemeConfig
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.navigation.NavController
import androidx.navigation.compose.currentBackStackEntryAsState
import coil3.compose.AsyncImage
import com.metrolist.music.LocalPlayerAwareWindowInsets
import com.metrolist.music.R
import com.metrolist.music.extensions.matchesNormalizedQuery
import com.metrolist.music.extensions.normalizeForSearch
import com.metrolist.music.ui.component.CreatePlaylistDialog
import com.metrolist.music.ui.component.LibrarySearchEmptyPlaceholder
import com.metrolist.music.ui.component.LibrarySearchHeader
import com.metrolist.music.utils.rememberPreference
import com.metrolist.music.viewmodels.SpotifyLibraryViewModel
import com.metrolist.music.viewmodels.SpotifyLibraryViewModel.Filter
import com.metrolist.music.viewmodels.SpotifyLibraryViewModel.Sort
import com.metrolist.spotify.models.SpotifyLibraryEntry
import java.net.URLEncoder
import com.metrolist.music.ui.theme.isDarkScheme

private val SpotifyGreen = Color(0xFF1ED760)

/**
 * The library's highlight (selected chips and tabs, the sort mark, pins) in the colour of the
 * account the library comes from — Spotify green, Yandex yellow, VK blue, each in the theme's own
 * shade ([com.metrolist.music.ui.theme.serviceColor]); with no account the theme's accent. A tab of
 * another account ([LocalLibrarySource]) takes that account's colour.
 */
data class LibraryAccent(val color: Color, val onColor: Color)

/** The account a library view shows when it isn't the main one (an account's own tab). */
val LocalLibrarySource = androidx.compose.runtime.compositionLocalOf<com.metrolist.music.constants.MetadataSource?> { null }

@Composable
fun libraryAccent(): LibraryAccent {
    val main = com.metrolist.music.catalog.Catalog.state.collectAsState().value.source
    val source = LocalLibrarySource.current ?: main
        ?: return LibraryAccent(MaterialTheme.colorScheme.primary, MaterialTheme.colorScheme.onPrimary)
    val color = com.metrolist.music.ui.theme.serviceColor(source)
    return LibraryAccent(color, com.metrolist.music.ui.theme.ServiceColors.onColor(color))
}
private const val REVIEWS_CHIP = "drxwnslvt's"
private val LibraryGridKey = booleanPreferencesKey("spotify_library_grid")

/**
 * Spotify-style "My Library": chips (Playlists / Albums / Artists / Local), a "Recents" sort row with
 * a list/grid toggle, then pinned items followed by everything else in Spotify's own order. Albums and
 * playlists use rounded squares, artists circles; the subtitle shows a green pin (if pinned) and
 * "Type • creator".
 */
@Composable
fun SpotifyLibraryScreen(
    navController: NavController,
    onLocalSelected: () -> Unit,
    onVkSelected: (() -> Unit)? = null,
    onReviewsSelected: (() -> Unit)? = null,
    onConcertsSelected: (() -> Unit)? = null,
    /** Other linked accounts shown as library tabs, and opening one. */
    accountTabs: List<com.metrolist.music.constants.MetadataSource> = emptyList(),
    onAccountTab: (com.metrolist.music.constants.MetadataSource) -> Unit = {},
    /** This library is the tab of another linked account (not the main one); [onCloseTab] leaves it. */
    tabSource: com.metrolist.music.constants.MetadataSource? = null,
    onCloseTab: () -> Unit = {},
    viewModel: SpotifyLibraryViewModel = hiltViewModel(key = "library_" + (tabSource?.name ?: "main")),
) {
    androidx.compose.runtime.LaunchedEffect(Unit) { viewModel.start(tabSource) }
    androidx.compose.runtime.CompositionLocalProvider(LocalLibrarySource provides tabSource) {
        SpotifyLibraryContent(navController, onLocalSelected, onVkSelected, onReviewsSelected, onConcertsSelected, accountTabs, onAccountTab, tabSource, onCloseTab, viewModel)
    }
}

@Composable
private fun SpotifyLibraryContent(
    navController: NavController,
    onLocalSelected: () -> Unit,
    onVkSelected: (() -> Unit)?,
    onReviewsSelected: (() -> Unit)?,
    onConcertsSelected: (() -> Unit)?,
    accountTabs: List<com.metrolist.music.constants.MetadataSource>,
    onAccountTab: (com.metrolist.music.constants.MetadataSource) -> Unit,
    tabSource: com.metrolist.music.constants.MetadataSource?,
    onCloseTab: () -> Unit,
    viewModel: SpotifyLibraryViewModel,
) {
    val entries by viewModel.entries.collectAsState()
    val filter by viewModel.filter.collectAsState()
    val sort by viewModel.sort.collectAsState()
    val sortReversed by viewModel.reversed.collectAsState()
    val loading by viewModel.loading.collectAsState()
    val yearSort by viewModel.yearSortActive.collectAsState()
    val years by viewModel.availableYears.collectAsState()
    val yearFilter by viewModel.yearFilter.collectAsState()
    var grid by rememberPreference(LibraryGridKey, false)
    val keyboardController = LocalSoftwareKeyboardController.current

    var showCreatePlaylistDialog by rememberSaveable { mutableStateOf(false) }

    if (showCreatePlaylistDialog) {
        CreatePlaylistDialog(
            onDismiss = { showCreatePlaylistDialog = false },
            onPlaylistCreated = { playlistId ->
                showCreatePlaylistDialog = false
                navController.navigate("local_playlist/$playlistId")
            },
        )
    }

    var isSearchActive by rememberSaveable { mutableStateOf(false) }
    val searchQuery by viewModel.searchQuery.collectAsState()
    val normalizedQuery = remember(searchQuery) { searchQuery.normalizeForSearch() }
    // Pinned with a long press come first, in the order they were pinned.
    val pins by com.metrolist.music.catalog.LibraryPins.pinned.collectAsState()
    val pinOrder = remember(pins) { pins.withIndex().associate { (i, key) -> key to i } }
    val accent = libraryAccent()
    val filteredEntries = remember(entries, normalizedQuery, pinOrder) {
        val found = if (normalizedQuery.isBlank()) {
            entries
        } else {
            entries.filter { entry ->
                matchesNormalizedQuery(normalizedQuery, entry.name, entry.creator)
            }
        }
        // "Liked songs" (every heart) holds the first place for everyone, before one's own pins.
        found.sortedBy { if (it.uri == SpotifyLibraryViewModel.APP_LIKED_URI) -1 else pinOrder[pinKey(it)] ?: Int.MAX_VALUE }
    }
    val context = androidx.compose.ui.platform.LocalContext.current
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    val togglePin: (SpotifyLibraryEntry) -> Unit = { entry ->
        haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress)
        val nowPinned = com.metrolist.music.catalog.LibraryPins.toggle(pinKey(entry))
        android.widget.Toast.makeText(context, if (nowPinned) R.string.library_pinned else R.string.library_unpinned, android.widget.Toast.LENGTH_SHORT).show()
    }

    androidx.activity.compose.BackHandler(enabled = isSearchActive || filter != Filter.ALL) {
        if (isSearchActive) {
            isSearchActive = false
            viewModel.updateSearchQuery("")
        } else {
            viewModel.clearFilter()
        }
    }

    // Tapping the Library tab again: back to the unfiltered list, scrolled to the top.
    val gridState = androidx.compose.foundation.lazy.grid.rememberLazyGridState()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val resetRequested = backStackEntry?.savedStateHandle
        ?.getStateFlow("scrollToTop", false)
        ?.collectAsState()
    androidx.compose.runtime.LaunchedEffect(resetRequested?.value) {
        if (resetRequested?.value == true) {
            if (isSearchActive) {
                isSearchActive = false
                viewModel.updateSearchQuery("")
            }
            viewModel.clearFilter()
            gridState.animateScrollToItem(0)
            backStackEntry?.savedStateHandle?.set("scrollToTop", false)
        }
    }

    LazyVerticalGrid(
        state = gridState,
        columns = if (grid) GridCells.Fixed(3) else GridCells.Fixed(1),
        contentPadding = LocalPlayerAwareWindowInsets.current.asPaddingValues(),
        modifier = Modifier.fillMaxSize(),
    ) {
        item(key = "chips", span = { GridItemSpan(maxLineSpan) }) {
            if (tabSource != null) {
                AccountTabChips(tabSource, filter, onSelect = { viewModel.toggleFilter(it) }, onClose = onCloseTab)
            } else {
                LibraryChips(
                    selected = filter,
                    localSelected = false,
                    onSelect = { viewModel.toggleFilter(it) },
                    onClear = { viewModel.clearFilter() },
                    onLocal = onLocalSelected,
                    onCreatePlaylist = { showCreatePlaylistDialog = true },
                    onImportPlaylist = { navController.navigate("import_playlist") },
                    onVk = onVkSelected,
                    onReviews = onReviewsSelected,
                    onConcerts = onConcertsSelected,
                    accountTabs = accountTabs,
                    onAccountTab = onAccountTab,
                )
            }
        }
        item(key = "sort", span = { GridItemSpan(maxLineSpan) }) {
            SortRow(
                sort = sort,
                albumsShown = filter == Filter.ALBUMS,
                years = if (yearSort) years else emptyList(),
                selectedYear = yearFilter,
                onYear = viewModel::setYearFilter,
                reversed = sortReversed,
                grid = grid,
                isSearchActive = isSearchActive,
                searchQuery = searchQuery,
                onSearchQueryChange = viewModel::updateSearchQuery,
                onSearchActiveChange = { isSearchActive = it },
                keyboardController = keyboardController,
                onSort = viewModel::setSort,
                onToggleReversed = viewModel::toggleReversed,
                onToggleGrid = { grid = !grid },
                accent = accent,
            )
        }

        if (filteredEntries.isEmpty() && isSearchActive && normalizedQuery.isNotBlank()) {
            item(key = "empty_search", span = { GridItemSpan(maxLineSpan) }) {
                LibrarySearchEmptyPlaceholder(
                    text = stringResource(R.string.no_results_found),
                    modifier = Modifier.fillMaxWidth().padding(32.dp),
                )
            }
        }
        // The Year order in the list view: a year heading where each year begins.
        val yearHeadings = yearSort && !grid && yearFilter == null
        // Pinned albums sit on top out of order: a year is headed once (a repeated key would crash the list).
        val headedYears = HashSet<Int>()
        filteredEntries.forEachIndexed { index, entry ->
            val year = entry.year
            if (yearHeadings && year != null && (index == 0 || filteredEntries[index - 1].year != year) && headedYears.add(year)) {
                item(key = "year_$year", span = { GridItemSpan(maxLineSpan) }) {
                    Text(
                        text = year.toString(),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
                        color = accent.color,
                        modifier = Modifier.padding(start = 16.dp, top = 12.dp, bottom = 2.dp),
                    )
                }
            }
            item(key = entry.uri.ifBlank { entry.id }) {
            val onClick = remember(entry.uri, entry.id, tabSource) { { openEntry(navController, entry, tabSource) } }
            // Switching filters fades rows in/out and slides the ones that stay into place,
            // instead of the list snapping to its new contents.
            Box(
                Modifier.animateItem(
                    fadeInSpec = androidx.compose.animation.core.tween(260),
                    placementSpec = androidx.compose.animation.core.spring(
                        stiffness = androidx.compose.animation.core.Spring.StiffnessMediumLow,
                    ),
                    fadeOutSpec = androidx.compose.animation.core.tween(160),
                ),
            ) {
                val pinnedHere = pinKey(entry) in pinOrder
                if (grid) LibraryGridCell(entry, pinnedHere, onClick, accent = accent, showYear = yearSort) { togglePin(entry) }
                else LibraryRow(entry, pinnedHere, onClick, accent = accent, showYear = yearSort) { togglePin(entry) }
            }
            }
        }
        // The app's own playlists show at once; the account's library arrives later. Until it has,
        // a spinner under the list says more is coming.
        if (loading) {
            item(key = "loading", span = { GridItemSpan(maxLineSpan) }) {
                Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            }
        }
    }
}

/** Chip row. With nothing selected all chips show; once one is selected the others slide away and a
 *  close chip appears — tapping the selected chip (or the close chip) returns to everything. */
@Composable
fun LibraryChips(
    selected: Filter,
    localSelected: Boolean,
    onSelect: (Filter) -> Unit,
    onClear: () -> Unit,
    onLocal: () -> Unit,
    onCreatePlaylist: (() -> Unit)? = null,
    onImportPlaylist: (() -> Unit)? = null,
    vkSelected: Boolean = false,
    /** Shows the "VK" chip (the account's VK playlists); null while VK isn't connected. */
    onVk: (() -> Unit)? = null,
    reviewsSelected: Boolean = false,
    /** Shows the "drxwnslvt's" chip (his album reviews); null for profiles he hasn't marked. */
    onReviews: (() -> Unit)? = null,
    concertsSelected: Boolean = false,
    /** Shows the "Афиша" chip (the concert poster); null while the poster is switched off. */
    onConcerts: (() -> Unit)? = null,
    /** Other linked accounts the user wants as tabs (Spotify / Yandex Music; VK has [onVk]). */
    accountTabs: List<com.metrolist.music.constants.MetadataSource> = emptyList(),
    onAccountTab: (com.metrolist.music.constants.MetadataSource) -> Unit = {},
) {
    val accent = libraryAccent()
    val labels = listOf(
        Filter.PLAYLISTS to stringResource(R.string.filter_playlists),
        Filter.ALBUMS to stringResource(R.string.filter_albums),
        Filter.ARTISTS to stringResource(R.string.filter_artists),
    )
    val localLabel = stringResource(R.string.filter_local)
    val concertsLabel = stringResource(R.string.concerts_chip)
    val state = when {
        concertsSelected -> "concerts"
        reviewsSelected -> "reviews"
        vkSelected -> "vk"
        localSelected -> "local"
        else -> selected.name
    }
    AnimatedContent(
        targetState = state,
        transitionSpec = { (fadeIn() + slideInHorizontally { it / 6 }) togetherWith fadeOut() },
        label = "libraryChips",
    ) { current ->
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
        ) {
            if (current == Filter.ALL.name) {
                // Order: Albums, Artists, Local, Playlists, VK.
                labels.filter { it.first != Filter.PLAYLISTS }
                    .forEach { (f, label) -> Chip(label, selected = false, accent = accent) { onSelect(f) } }
                Chip(localLabel, selected = false, accent = accent, onClick = onLocal)
                labels.first { it.first == Filter.PLAYLISTS }.let { (f, label) ->
                    Chip(label, selected = false, accent = accent) { onSelect(f) }
                }
                onConcerts?.let { Chip(concertsLabel, selected = false, accent = accent, onClick = it) }
                onReviews?.let { Chip(REVIEWS_CHIP, selected = false, accent = accent, onClick = it) }
                onVk?.let { Chip("VK", selected = false, accent = accent, onClick = it) }
                accountTabs.forEach { tab -> Chip(accountTabLabel(tab), selected = false, accent = accent) { onAccountTab(tab) } }
            } else {
                CloseChip(onClick = onClear)
                if (current == "concerts") {
                    Chip(concertsLabel, selected = true, accent = accent, onClick = onClear)
                } else if (current == "reviews") {
                    Chip(REVIEWS_CHIP, selected = true, accent = accent, onClick = onClear)
                } else if (current == "vk") {
                    Chip("VK", selected = true, accent = accent, onClick = onClear)
                } else if (current == "local") {
                    Chip(localLabel, selected = true, accent = accent, onClick = onClear)
                } else {
                    val f = Filter.valueOf(current)
                    Chip(labels.first { it.first == f }.second, selected = true, accent = accent) { onSelect(f) }
                    if (f == Filter.PLAYLISTS && onCreatePlaylist != null) {
                        IconButton(
                            onClick = onCreatePlaylist,
                            modifier = Modifier.size(36.dp),
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.add),
                                contentDescription = stringResource(R.string.create_playlist),
                                modifier = Modifier.size(20.dp),
                            )
                        }
                        onImportPlaylist?.let { import ->
                            IconButton(onClick = import, modifier = Modifier.size(36.dp)) {
                                Icon(
                                    painter = painterResource(R.drawable.download),
                                    contentDescription = stringResource(R.string.import_playlist),
                                    modifier = Modifier.size(20.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Chip(text: String, selected: Boolean, accent: LibraryAccent = libraryAccent(), onClick: () -> Unit) {
    val isSatanic = LocalAppThemePreset.current == AppThemePreset.SATANIC
    if (isSatanic) {
        val isDark = MaterialTheme.colorScheme.isDarkScheme()
        val activeFramePainter =
            if (selected) SatanicThemeConfig.rememberPainter(SatanicThemeConfig.PATH_ACTIVE_TAB_DECORATION) else null
        Box(
            modifier =
                Modifier
                    .clip(RoundedCornerShape(50))
                    .background(if (selected) SatanicThemeConfig.getElevated(isDark) else SatanicThemeConfig.getSurface(isDark))
                    .then(
                        if (!selected) {
                            Modifier.border(1.dp, SatanicThemeConfig.getBorder(isDark), RoundedCornerShape(50))
                        } else {
                            Modifier
                        },
                    )
                    .clickable(onClick = onClick),
            contentAlignment = Alignment.Center,
        ) {
            if (selected) {
                activeFramePainter?.let {
                    Image(
                        painter = it,
                        contentDescription = null,
                        modifier = Modifier.matchParentSize(),
                        contentScale = ContentScale.FillBounds,
                        // Light lines for the dark page; ink on the light one.
                        colorFilter = if (!isDark) androidx.compose.ui.graphics.ColorFilter.tint(SatanicThemeConfig.LightPrimaryText) else null,
                    )
                }
            }
            Text(
                text = text,
                color = if (selected) SatanicThemeConfig.getPrimaryText(isDark) else SatanicThemeConfig.getSecondaryText(isDark),
                fontFamily = SatanicThemeConfig.SerifFont,
                style = MaterialTheme.typography.labelLarge,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
        }
    } else {
        Surface(
            shape = RoundedCornerShape(50),
            color = if (selected) accent.color else MaterialTheme.colorScheme.surfaceContainerHighest,
            modifier = Modifier.clip(RoundedCornerShape(50)).clickable(onClick = onClick),
        ) {
            Text(
                text = text,
                color = if (selected) accent.onColor else MaterialTheme.colorScheme.onSurface,
                style = MaterialTheme.typography.labelLarge,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
        }
    }
}

@Composable
private fun CloseChip(onClick: () -> Unit) {
    val isSatanic = LocalAppThemePreset.current == AppThemePreset.SATANIC
    val isDark = MaterialTheme.colorScheme.isDarkScheme()
    Surface(
        shape = CircleShape,
        color = if (isSatanic) SatanicThemeConfig.getSurface(isDark) else MaterialTheme.colorScheme.surfaceContainerHighest,
        modifier =
            Modifier
                .size(36.dp)
                .clip(CircleShape)
                .then(if (isSatanic) Modifier.border(1.dp, SatanicThemeConfig.getBorder(isDark), CircleShape) else Modifier)
                .clickable(onClick = onClick),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                painter = painterResource(R.drawable.close),
                contentDescription = null,
                tint = if (isSatanic) SatanicThemeConfig.getPrimaryText(isDark) else MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

@Composable
private fun SortRow(
    sort: Sort,
    /** Albums are on screen: the Year order is offered. */
    albumsShown: Boolean,
    /** The years to filter by (the Year order is on); empty hides the filter button. */
    years: List<Int>,
    selectedYear: Int?,
    onYear: (Int?) -> Unit,
    reversed: Boolean,
    grid: Boolean,
    isSearchActive: Boolean,
    searchQuery: String,
    onSearchQueryChange: (String) -> Unit,
    onSearchActiveChange: (Boolean) -> Unit,
    keyboardController: androidx.compose.ui.platform.SoftwareKeyboardController?,
    onSort: (Sort) -> Unit,
    onToggleReversed: () -> Unit,
    onToggleGrid: () -> Unit,
    accent: LibraryAccent = libraryAccent(),
) {
    var menu by remember { mutableStateOf(false) }
    var yearMenu by remember { mutableStateOf(false) }
    // Spotify's four orders, and release year on Albums.
    val options = listOfNotNull(
        Sort.RECENTS to R.string.lib_sort_recents,
        Sort.DATE_ADDED to R.string.lib_sort_recently_added,
        Sort.NAME to R.string.lib_sort_alphabetical,
        Sort.CREATOR to R.string.lib_sort_creator,
        (Sort.YEAR to R.string.lib_sort_year).takeIf { albumsShown },
    )
    // The arrow turns over smoothly when the order is flipped.
    val arrowRotation by androidx.compose.animation.core.animateFloatAsState(
        targetValue = if (reversed) 180f else 0f,
        animationSpec = androidx.compose.animation.core.tween(220),
        label = "sortArrow",
    )
    LibrarySearchHeader(
        isSearchActive = isSearchActive,
        searchQuery = searchQuery,
        onSearchQueryChange = onSearchQueryChange,
        onBack = {
            onSearchActiveChange(false)
            onSearchQueryChange("")
        },
        keyboardController = keyboardController,
        modifier = Modifier.padding(start = 12.dp),
    ) {
        // "Recents · ↓": the name opens the list of orders, the arrow after the dot flips the order.
        Box {
            Text(
                // Year chosen on Albums but another chip open: the list is in the usual recents order.
                text = stringResource((options.firstOrNull { it.first == sort } ?: options.first()).second),
                style = MaterialTheme.typography.labelLarge,
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .clickable { menu = true }
                    .padding(vertical = 8.dp, horizontal = 4.dp),
            )
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                options.forEach { (s, res) ->
                    DropdownMenuItem(
                        text = {
                            Text(
                                stringResource(res),
                                color = if (s == sort) accent.color else MaterialTheme.colorScheme.onSurface,
                            )
                        },
                        onClick = { onSort(s); menu = false },
                    )
                }
            }
        }
        Text(
            text = "·",
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        IconButton(onClick = onToggleReversed, modifier = Modifier.size(32.dp)) {
            Icon(
                painter = painterResource(R.drawable.arrow_downward),
                contentDescription = null,
                modifier = Modifier
                    .size(16.dp)
                    .graphicsLayer { rotationZ = arrowRotation },
            )
        }
        // The Year order: a filter button with the years the albums come from.
        if (years.isNotEmpty()) {
            Box {
                androidx.compose.material3.FilterChip(
                    selected = selectedYear != null,
                    onClick = { yearMenu = true },
                    label = { Text(selectedYear?.toString() ?: stringResource(R.string.lib_year_filter)) },
                    leadingIcon = { Icon(painterResource(R.drawable.tune), null, Modifier.size(16.dp)) },
                    colors = androidx.compose.material3.FilterChipDefaults.filterChipColors(
                        selectedContainerColor = accent.color,
                        selectedLabelColor = accent.onColor,
                        selectedLeadingIconColor = accent.onColor,
                    ),
                    modifier = Modifier.padding(start = 4.dp),
                )
                DropdownMenu(expanded = yearMenu, onDismissRequest = { yearMenu = false }) {
                    DropdownMenuItem(
                        text = {
                            Text(
                                stringResource(R.string.lib_year_all),
                                color = if (selectedYear == null) accent.color else MaterialTheme.colorScheme.onSurface,
                            )
                        },
                        onClick = { onYear(null); yearMenu = false },
                    )
                    years.forEach { y ->
                        DropdownMenuItem(
                            text = {
                                Text(
                                    y.toString(),
                                    color = if (y == selectedYear) accent.color else MaterialTheme.colorScheme.onSurface,
                                )
                            },
                            onClick = { onYear(y); yearMenu = false },
                        )
                    }
                }
            }
        }
        Spacer(Modifier.weight(1f))
        IconButton(
            onClick = { onSearchActiveChange(true) },
            modifier = Modifier.padding(start = 8.dp).size(40.dp),
        ) {
            Icon(
                painter = painterResource(R.drawable.search),
                contentDescription = stringResource(R.string.search),
            )
        }
        IconButton(
            onClick = onToggleGrid,
            modifier = Modifier.padding(end = 8.dp).size(40.dp),
        ) {
            Icon(
                painter = painterResource(if (grid) R.drawable.list else R.drawable.grid_view),
                contentDescription = stringResource(
                    if (grid) R.string.switch_to_list_view else R.string.switch_to_grid_view,
                ),
            )
        }
    }
}

@Composable
private fun entrySubtitle(entry: SpotifyLibraryEntry, showYear: Boolean = false): String {
    val type = when (entry.kind) {
        SpotifyLibraryEntry.Kind.PLAYLIST, SpotifyLibraryEntry.Kind.LIKED_SONGS -> stringResource(R.string.lib_type_playlist)
        SpotifyLibraryEntry.Kind.ARTIST -> stringResource(R.string.lib_type_artist)
        SpotifyLibraryEntry.Kind.FOLDER -> stringResource(R.string.lib_type_folder)
        SpotifyLibraryEntry.Kind.ALBUM -> stringResource(
            when (entry.albumType) {
                "single" -> R.string.lib_type_single
                "ep" -> R.string.lib_type_ep
                "compilation" -> R.string.lib_type_compilation
                else -> R.string.lib_type_album
            },
        )
    }
    val creator = when {
        // Own playlist: its size says more than an owner name it does not have.
        entry.uri.startsWith(SpotifyLibraryViewModel.LOCAL_PLAYLIST_URI_PREFIX) ||
            entry.uri == SpotifyLibraryViewModel.APP_LIKED_URI ->
            pluralStringResource(R.plurals.n_song, entry.totalCount, entry.totalCount)
        else -> when (entry.kind) {
        SpotifyLibraryEntry.Kind.FOLDER ->
            entry.totalCount.takeIf { it > 0 }?.let { stringResource(R.string.lib_folder_count, it) }
        // Only set for an artist the account's catalog doesn't have ("Not on Yandex Music").
        SpotifyLibraryEntry.Kind.ARTIST -> entry.creator
        else -> entry.creator
        }
    }
    val base = if (creator.isNullOrBlank()) type else "$type • $creator"
    return if (showYear && entry.year != null) "$base • ${entry.year}" else base
}

@Composable
private fun EntryArtwork(entry: SpotifyLibraryEntry, modifier: Modifier) {
    val shape: Shape = if (entry.kind == SpotifyLibraryEntry.Kind.ARTIST) CircleShape else RoundedCornerShape(4.dp)
    when (entry.kind) {
        SpotifyLibraryEntry.Kind.LIKED_SONGS -> Box(
            contentAlignment = Alignment.Center,
            modifier = modifier.clip(shape).background(
                Brush.linearGradient(listOf(Color(0xFF4A11F5), Color(0xFFC4EFD9))),
            ),
        ) {
            Icon(painterResource(R.drawable.favorite), null, tint = Color.White, modifier = Modifier.fillMaxSize(0.4f))
        }
        SpotifyLibraryEntry.Kind.FOLDER -> Box(
            contentAlignment = Alignment.Center,
            modifier = modifier.clip(shape).background(MaterialTheme.colorScheme.surfaceContainerHighest),
        ) {
            Icon(painterResource(R.drawable.folder), null, modifier = Modifier.fillMaxSize(0.4f))
        }
        // A playlist with no cover of its own falls back to an icon; its artwork (the last track
        // added to it) arrives as imageUrl like any other entry's.
        else -> if (entry.imageUrl == null && entry.kind == SpotifyLibraryEntry.Kind.PLAYLIST) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = modifier.clip(shape).background(MaterialTheme.colorScheme.surfaceContainerHighest),
            ) {
                Icon(painterResource(R.drawable.queue_music), null, modifier = Modifier.fillMaxSize(0.4f))
            }
        } else {
            AsyncImage(
                model = entry.imageUrl,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = modifier.clip(shape).background(MaterialTheme.colorScheme.surfaceContainerHighest),
            )
        }
    }
}

/** What a library entry is pinned by (the uri, stable across catalogs and the app's own playlists). */
private fun pinKey(entry: SpotifyLibraryEntry): String = entry.uri.ifBlank { entry.id }

@Composable
private fun PinnedSubtitle(entry: SpotifyLibraryEntry, pinnedHere: Boolean = false, maxLines: Int = 1, showYear: Boolean = false, accent: LibraryAccent = libraryAccent()) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (entry.pinned || pinnedHere) {
            Icon(
                painterResource(R.drawable.ic_push_pin),
                contentDescription = null,
                tint = accent.color,
                modifier = Modifier.size(14.dp),
            )
            Spacer(Modifier.width(4.dp))
        }
        Text(
            text = entrySubtitle(entry, showYear),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = maxLines,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun LibraryRow(entry: SpotifyLibraryEntry, pinnedHere: Boolean, onClick: () -> Unit, accent: LibraryAccent = libraryAccent(), showYear: Boolean = false, onLongClick: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        EntryArtwork(entry, Modifier.size(64.dp))
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                text = entry.name,
                style = MaterialTheme.typography.titleMedium.copy(fontSize = 16.sp),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(2.dp))
            PinnedSubtitle(entry, pinnedHere, showYear = showYear, accent = accent)
        }
    }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun LibraryGridCell(entry: SpotifyLibraryEntry, pinnedHere: Boolean, onClick: () -> Unit, accent: LibraryAccent = libraryAccent(), showYear: Boolean = false, onLongClick: () -> Unit) {
    Column(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(8.dp),
    ) {
        EntryArtwork(entry, Modifier.fillMaxWidth().aspectRatio(1f))
        Spacer(Modifier.height(6.dp))
        Text(entry.name, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        PinnedSubtitle(entry, pinnedHere, showYear = showYear, accent = accent)
    }
}

/** The short name of an account's library tab. */
@Composable
fun accountTabLabel(source: com.metrolist.music.constants.MetadataSource): String = when (source) {
    com.metrolist.music.constants.MetadataSource.SPOTIFY -> "Spotify"
    com.metrolist.music.constants.MetadataSource.YANDEX -> stringResource(R.string.yandex_tab_short)
    com.metrolist.music.constants.MetadataSource.VK -> "VK"
    com.metrolist.music.constants.MetadataSource.YOUTUBE -> "YouTube"
}

/**
 * Chip row of another account's tab: "Spotify ×" (or Yandex, VK) leaving it, then its albums,
 * artists and playlists, in that account's colour.
 */
@Composable
private fun AccountTabChips(source: com.metrolist.music.constants.MetadataSource, selected: Filter, onSelect: (Filter) -> Unit, onClose: () -> Unit) {
    val accent = libraryAccent()
    val tabs = listOf(
        Filter.ALBUMS to stringResource(R.string.filter_albums),
        Filter.ARTISTS to stringResource(R.string.filter_artists),
        Filter.PLAYLISTS to stringResource(R.string.filter_playlists),
    )
    Row(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Surface(
            shape = RoundedCornerShape(50),
            color = accent.color,
            modifier = Modifier.clip(RoundedCornerShape(50)).clickable(onClick = onClose),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(start = 12.dp, end = 8.dp, top = 8.dp, bottom = 8.dp)) {
                Text(accountTabLabel(source), style = MaterialTheme.typography.labelLarge, color = accent.onColor)
                Spacer(Modifier.width(4.dp))
                Icon(painterResource(R.drawable.close), contentDescription = null, modifier = Modifier.size(16.dp), tint = accent.onColor)
            }
        }
        tabs.forEach { (value, label) -> Chip(label, selected = value == selected, accent = accent) { onSelect(value) } }
    }
}

/** The liked songs of an account opened from its tab (not the main account's list). */
private fun likedIdOf(source: com.metrolist.music.constants.MetadataSource): String = when (source) {
    com.metrolist.music.constants.MetadataSource.SPOTIFY -> com.metrolist.music.catalog.Catalog.SPOTIFY_LIKED_ID
    com.metrolist.music.constants.MetadataSource.YANDEX -> com.metrolist.yandex.YandexIds.LIKED_SONGS_ID
    com.metrolist.music.constants.MetadataSource.VK -> com.metrolist.music.catalog.VkCatalog.LIKED_SONGS_ID
    com.metrolist.music.constants.MetadataSource.YOUTUBE -> com.metrolist.music.catalog.YtmCatalog.LIKED_SONGS_ID
}

private fun openEntry(navController: NavController, entry: SpotifyLibraryEntry, tabSource: com.metrolist.music.constants.MetadataSource? = null) {
    if (tabSource != null && entry.kind == SpotifyLibraryEntry.Kind.LIKED_SONGS) {
        navController.navigate("spotify_playlist/${likedIdOf(tabSource)}")
        return
    }
    // Playlists made inside the app live in the local database, not in the connected account.
    if (entry.uri.startsWith(SpotifyLibraryViewModel.LOCAL_PLAYLIST_URI_PREFIX)) {
        navController.navigate("local_playlist/${entry.id}")
        return
    }
    // What is saved in the app itself (the library without a music account).
    when {
        entry.uri == SpotifyLibraryViewModel.APP_LIKED_URI -> {
            navController.navigate("auto_playlist/liked")
            return
        }
        entry.uri.startsWith(SpotifyLibraryViewModel.APP_ALBUM_URI_PREFIX) -> {
            navController.navigate("album/${entry.id}")
            return
        }
        entry.uri.startsWith(SpotifyLibraryViewModel.APP_ARTIST_URI_PREFIX) -> {
            navController.navigate("artist/${entry.id}")
            return
        }
    }
    when (entry.kind) {
        SpotifyLibraryEntry.Kind.LIKED_SONGS -> navController.navigate("spotify_liked_songs")
        SpotifyLibraryEntry.Kind.PLAYLIST -> navController.navigate("spotify_playlist/${entry.id}")
        SpotifyLibraryEntry.Kind.ALBUM -> navController.navigate("spotify_album/${entry.id}")
        SpotifyLibraryEntry.Kind.ARTIST -> navController.navigate("spotify_artist/${entry.id}")
        SpotifyLibraryEntry.Kind.FOLDER -> navController.navigate(
            "spotify_folder/${URLEncoder.encode(entry.uri, "UTF-8")}?name=${URLEncoder.encode(entry.name, "UTF-8")}",
        )
    }
}


/**
 * Chip row of the library's VK section: a "VK ×" pill that leaves it, then what VK offers —
 * tracks, albums, playlists. Compact on purpose, so the whole row fits one line on a phone.
 */
@Composable
fun VkLibraryChips(
    tab: com.metrolist.music.viewmodels.VkLibraryTab,
    onTab: (com.metrolist.music.viewmodels.VkLibraryTab) -> Unit,
    onClose: () -> Unit,
) {
    val accent = libraryAccent()
    val tabs = listOf(
        com.metrolist.music.viewmodels.VkLibraryTab.TRACKS to stringResource(R.string.vk_tab_tracks),
        com.metrolist.music.viewmodels.VkLibraryTab.ALBUMS to stringResource(R.string.filter_albums),
        com.metrolist.music.viewmodels.VkLibraryTab.PLAYLISTS to stringResource(R.string.filter_playlists),
    )
    Row(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Surface(
            shape = RoundedCornerShape(50),
            color = MaterialTheme.colorScheme.surfaceContainerHighest,
            modifier = Modifier.clip(RoundedCornerShape(50)).clickable(onClick = onClose),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(start = 12.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
            ) {
                Text("VK", style = MaterialTheme.typography.labelLarge)
                Spacer(Modifier.width(4.dp))
                Icon(painterResource(R.drawable.close), contentDescription = null, modifier = Modifier.size(16.dp))
            }
        }
        tabs.forEach { (value, label) ->
            val selected = value == tab
            Surface(
                shape = RoundedCornerShape(50),
                color = if (selected) accent.color else MaterialTheme.colorScheme.surfaceContainerHighest,
                modifier = Modifier.clip(RoundedCornerShape(50)).clickable { onTab(value) },
            ) {
                Text(
                    text = label,
                    color = if (selected) accent.onColor else MaterialTheme.colorScheme.onSurface,
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                )
            }
        }
    }
}
