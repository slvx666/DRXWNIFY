/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.viewmodels

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.metrolist.innertube.YouTube
import com.metrolist.innertube.models.AlbumItem
import com.metrolist.innertube.models.Artist
import com.metrolist.innertube.models.PlaylistItem
import com.metrolist.innertube.models.SongItem
import kotlinx.coroutines.flow.combine
import com.metrolist.innertube.models.WatchEndpoint
import com.metrolist.innertube.models.BrowseEndpoint
import com.metrolist.innertube.models.YTItem
import com.metrolist.innertube.models.filterExplicit
import com.metrolist.innertube.models.filterVideoSongs
import com.metrolist.innertube.models.filterYoutubeShorts
import com.metrolist.innertube.pages.ExplorePage
import com.metrolist.innertube.pages.HomePage
import com.metrolist.innertube.utils.completed
import com.metrolist.music.constants.EnableSpotifyKey
import com.metrolist.music.constants.SpotifyHomeOnlyKey
import com.metrolist.music.constants.HideExplicitKey
import com.metrolist.music.constants.HideVideoSongsKey
import com.metrolist.music.constants.HideYoutubeShortsKey
import com.metrolist.music.constants.InnerTubeCookieKey
import com.metrolist.music.constants.QuickPicks
import com.metrolist.music.constants.QuickPicksKey
import com.metrolist.music.constants.SpotifyAccessTokenKey
import com.metrolist.music.utils.SpotifyTokenManager
import com.metrolist.music.constants.SpotifyTokenExpiryKey
import com.metrolist.music.constants.UseSpotifyHomeKey
import com.metrolist.music.R
import com.metrolist.music.constants.YandexAccessTokenKey
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.withTimeoutOrNull
import com.metrolist.music.catalog.Catalog
import com.metrolist.music.constants.MetadataSource
import com.metrolist.music.constants.ArtistSortType
import com.metrolist.music.constants.SongSortType
import com.metrolist.music.db.MusicDatabase
import com.metrolist.music.db.entities.Album
import com.metrolist.music.db.entities.LocalItem
import com.metrolist.music.db.entities.Song
import com.metrolist.music.db.entities.SpeedDialItem
import com.metrolist.spotify.models.SpotifyAlbum
import com.metrolist.spotify.models.SpotifyArtist
import com.metrolist.spotify.models.SpotifyHomeFeedItem
import com.metrolist.spotify.models.SpotifyHomeFeedSection
import com.metrolist.spotify.models.SpotifyImage
import com.metrolist.spotify.models.SpotifyPlaylist
import com.metrolist.spotify.models.SpotifyPlaylistOwner
import com.metrolist.spotify.models.SpotifyPlaylistTracksRef
import com.metrolist.spotify.models.SpotifyTrack
import com.metrolist.music.extensions.filterVideoSongs
import com.metrolist.music.extensions.toEnum
import com.metrolist.music.models.SectionType
import com.metrolist.music.models.SimilarRecommendation
import com.metrolist.music.models.SpotifyHomeSection
import com.metrolist.music.utils.SyncUtils
import com.metrolist.music.utils.dataStore
import com.metrolist.music.utils.get
import com.metrolist.music.utils.reportException
import com.metrolist.spotify.Spotify
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import timber.log.Timber
import java.time.LocalDate
import javax.inject.Inject
import kotlin.random.Random

data class DailyDiscoverItem(
    val seed: Song,
    val recommendation: YTItem,
    val relatedEndpoint: BrowseEndpoint?
)

data class CommunityPlaylistItem(
    val playlist: PlaylistItem,
    val songs: List<SongItem>
)

@HiltViewModel
class HomeViewModel @Inject constructor(
    @ApplicationContext val context: Context,
    val database: MusicDatabase,
    val syncUtils: SyncUtils,
) : ViewModel() {
    val isRefreshing = MutableStateFlow(false)
    val isLoading = MutableStateFlow(false)

    /**
     * Rows still on their way. [isLoading] ends after a few seconds by design (the launch intro waits
     * on it) while a slow source (YouTube without a VPN) can take much longer; an empty page says so.
     */
    val sectionsLoading = MutableStateFlow(true)
    val isRandomizing = MutableStateFlow(false)

    private val quickPicksEnum = context.dataStore.data.map {
        it[QuickPicksKey].toEnum(QuickPicks.QUICK_PICKS)
    }.distinctUntilChanged()

    val quickPicks = MutableStateFlow<List<Song>?>(null)
    val recentlyPlayed = MutableStateFlow<List<Song>?>(null)
    val dailyDiscover = MutableStateFlow<List<DailyDiscoverItem>?>(null)
    val forgottenFavorites = MutableStateFlow<List<Song>?>(null)
    val keepListening = MutableStateFlow<List<LocalItem>?>(null)
    val similarRecommendations = MutableStateFlow<List<SimilarRecommendation>?>(null)

    /**
     * "For you": the section that replaced the speed dial. Tracks by artists close to the ones the
     * user already likes — taken from the connected account's likes when there is one, and from what
     * was liked or followed inside the app when there is not (the public catalog answers either way).
     */
    val forYou = MutableStateFlow<List<SpotifyTrack>?>(null)
    val accountPlaylists = MutableStateFlow<List<PlaylistItem>?>(null)
    val homePage = MutableStateFlow<HomePage?>(null)
    val explorePage = MutableStateFlow<ExplorePage?>(null)
    val communityPlaylists = MutableStateFlow<List<CommunityPlaylistItem>?>(null)
    val selectedChip = MutableStateFlow<HomePage.Chip?>(null)
    private val previousHomePage = MutableStateFlow<HomePage?>(null)

    // Official API data for podcast sections
    val savedPodcastShows = MutableStateFlow<List<com.metrolist.innertube.models.PodcastItem>>(emptyList())
    val episodesForLater = MutableStateFlow<List<SongItem>>(emptyList())

    val allLocalItems = MutableStateFlow<List<LocalItem>>(emptyList())
    val allYtItems = MutableStateFlow<List<YTItem>>(emptyList())

    suspend fun getRandomItem(): YTItem? {
        try {
            isRandomizing.value = true
            // Visual feedback for the animation
            kotlinx.coroutines.delay(1000)

            val userSongs = mutableListOf<YTItem>()
            val otherSources = mutableListOf<YTItem>()

            quickPicks.value?.let { songs ->
                userSongs.addAll(songs.map { song ->
                    SongItem(
                        id = song.id,
                        title = song.title,
                        artists = song.artists.map { Artist(name = it.name, id = it.id) },
                        thumbnail = song.thumbnailUrl ?: "",
                        explicit = false
                    )
                })
            }

            keepListening.value?.let { items ->
                items.forEach { item ->
                    when (item) {
                        is Song -> userSongs.add(SongItem(
                            id = item.id,
                            title = item.title,
                            artists = item.artists.map { Artist(name = it.name, id = it.id) },
                            thumbnail = item.thumbnailUrl ?: "",
                            explicit = false
                        ))
                        is Album -> otherSources.add(AlbumItem(
                            browseId = item.id,
                            playlistId = item.album.playlistId ?: "",
                            title = item.title,
                            artists = item.artists.map { Artist(name = it.name, id = it.id) },
                            year = item.album.year,
                            thumbnail = item.thumbnailUrl ?: ""
                        ))
                        else -> {}
                    }
                }
            }

            otherSources.addAll(allYtItems.value)

            // Probability: 80% User Songs, 20% Other Sources
            val item = if (userSongs.isNotEmpty() && (otherSources.isEmpty() || Random.nextFloat() < 0.8f)) {
                userSongs.distinctBy { it.id }.shuffled().firstOrNull()
            } else {
                otherSources.distinctBy { it.id }.shuffled().firstOrNull()
            } ?: userSongs.firstOrNull() ?: otherSources.firstOrNull()

            return item
        } finally {
            isRandomizing.value = false
        }
    }

    val accountName = MutableStateFlow("Guest")
    val accountImageUrl = MutableStateFlow<String?>(null)

    // Spotify home sections: populated when UseSpotifyHomeKey is enabled
    val spotifyHomeSections = MutableStateFlow<List<SpotifyHomeSection>?>(null)

    /** Spotify's personal mixes, filtered to the listener's (see [loadSpotifyHome]). */
    val spotifyMixes = MutableStateFlow<List<SpotifyPlaylist>?>(null)

    /** The personal rows of the home page (new releases, "More like", genres…). */
    val homeFeed = com.metrolist.music.home.HomeFeed.feed

    /** True when the page is the classic YouTube one (no Spotify or Yandex account). */
    val youtubeHome = MutableStateFlow(false)
    val useSpotifyHome: StateFlow<Boolean> = context.dataStore.data.map { prefs ->
        val enabled = prefs[EnableSpotifyKey] ?: false
        val useForHome = prefs[UseSpotifyHomeKey] ?: false
        val hasToken = (prefs[SpotifyAccessTokenKey] ?: "").isNotEmpty()
        enabled && useForHome && hasToken
    }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.Lazily, false)

    val spotifyHomeOnly: StateFlow<Boolean> = context.dataStore.data.map { prefs ->
        val enabled = prefs[EnableSpotifyKey] ?: false
        val useForHome = prefs[UseSpotifyHomeKey] ?: false
        val homeOnly = prefs[SpotifyHomeOnlyKey] ?: false
        val hasToken = (prefs[SpotifyAccessTokenKey] ?: "").isNotEmpty()
        enabled && useForHome && homeOnly && hasToken
    }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.Lazily, false)

    /** Set of speed dial item ids (used to show Pin/Unpin for Spotify playlists in home section). */
    val pinnedSpeedDialIds: StateFlow<Set<String>> = database.speedDialDao.getAll()
        .map { list -> list.map { it.id }.toSet() }
        .stateIn(viewModelScope, SharingStarted.Lazily, emptySet())

    fun togglePin(item: YTItem) {
        viewModelScope.launch(Dispatchers.IO) {
            val speedDialItem = SpeedDialItem.fromYTItem(item)
            val isPinned = database.speedDialDao.isPinned(speedDialItem.id).first()
            if (isPinned) {
                database.speedDialDao.delete(speedDialItem.id)
            } else {
                database.speedDialDao.insert(speedDialItem)
            }
        }
    }

    /**
     * Toggles pin state for a Spotify playlist (e.g. Made for You, Discover Weekly).
     * Works when Spotify-only home is enabled so that playlists can be pinned from the Spotify section.
     */
    fun togglePin(spotifyPlaylist: SpotifyPlaylist) {
        viewModelScope.launch(Dispatchers.IO) {
            val speedDialItem = SpeedDialItem.fromSpotifyPlaylist(spotifyPlaylist)
            val isPinned = database.speedDialDao.isPinned(speedDialItem.id).first()
            if (isPinned) {
                database.speedDialDao.delete(speedDialItem.id)
            } else {
                database.speedDialDao.insert(speedDialItem)
            }
        }
    }

    // Track last processed cookie to avoid unnecessary updates
    private var lastProcessedCookie: String? = null
    // Track if we're currently processing account data
    private var isProcessingAccountData = false

    private suspend fun getDailyDiscover() {
        val hideVideoSongs = context.dataStore.get(HideVideoSongsKey, false)
        val likedSongs = com.metrolist.music.catalog.LikedView.recommendationLikes(database, com.metrolist.music.constants.SongSortType.CREATE_DATE, false).first()
        if (likedSongs.isEmpty()) return

        val seeds = likedSongs.shuffled().distinctBy { it.id }.take(5)
        
        // Use a synchronized list to collect results safely from concurrent coroutines
        val items = java.util.Collections.synchronizedList(mutableListOf<DailyDiscoverItem>())

        kotlinx.coroutines.coroutineScope {
            seeds.map { seed ->
                launch(Dispatchers.IO) {
                    val endpoint = YouTube.next(WatchEndpoint(videoId = seed.id)).getOrNull()?.relatedEndpoint
                    if (endpoint != null) {
                        YouTube.related(endpoint).onSuccess { page ->
                            val recommendations = page.songs
                                .filter { item ->
                                    if (hideVideoSongs && item.isVideoSong) return@filter false
                                    if (item.explicit) return@filter false
                                    true
                                }
                                .shuffled()

                            // Simple check to avoid immediate duplicate of seed
                            val recommendation = recommendations.firstOrNull { rec ->
                                rec.id != seed.id
                            }

                            if (recommendation != null) {
                                items.add(
                                    DailyDiscoverItem(
                                        seed = seed,
                                        recommendation = recommendation,
                                        relatedEndpoint = endpoint
                                    )
                                )
                            }
                        }
                    }
                }
            }.forEach { it.join() }
        }
        
        // Final deduplication just in case multiple seeds recommended the same song
        dailyDiscover.value = items.toList().distinctBy { it.recommendation.id }.shuffled()
    }

    private suspend fun getQuickPicks() {
        val hideVideoSongs = context.dataStore.get(HideVideoSongsKey, false)
        when (quickPicksEnum.first()) {
            QuickPicks.QUICK_PICKS -> {
                val relatedSongs = database.quickPicks().first().filterVideoSongs(hideVideoSongs)
                val forgotten = database.forgottenFavorites().first().filterVideoSongs(hideVideoSongs).take(8)

                // Get similar songs from YouTube based on recent listening
                val recentSong = database.events().first().firstOrNull()?.song
                val ytSimilarSongs = mutableListOf<Song>()

                if (recentSong != null) {
                    val endpoint = YouTube.next(WatchEndpoint(videoId = recentSong.id)).getOrNull()?.relatedEndpoint
                    if (endpoint != null) {
                        YouTube.related(endpoint).onSuccess { page ->
                            // Convert YouTube songs to local Song format if they exist in database
                            val ids = page.songs.take(10).map { it.id }
                            if (ids.isNotEmpty()) {
                                val local = database.getSongsByIds(ids).associateBy { it.id }
                                // IN does not preserve the provider's ranking.
                                ids.mapNotNull(local::get).filterTo(ytSimilarSongs) {
                                    !hideVideoSongs || !it.song.isVideo
                                }
                            }
                        }
                    }
                }

                // Combine all sources and remove duplicates
                val combined = (relatedSongs + forgotten + ytSimilarSongs)
                    .distinctBy { it.id }
                    .shuffled()
                    .take(20)

                quickPicks.value = combined.ifEmpty { relatedSongs.shuffled().take(20) }
            }
            QuickPicks.LAST_LISTEN -> {
                val song = database.events().first().firstOrNull()?.song
                if (song != null && database.hasRelatedSongs(song.id)) {
                    quickPicks.value = database.getRelatedSongs(song.id).first().filterVideoSongs(hideVideoSongs).shuffled().take(20)
                }
            }
        }
    }

    private suspend fun getCommunityPlaylists() {
        val fromTimeStamp = System.currentTimeMillis() - 86400000L * 7 * 4
        val artistSeeds = database.mostPlayedArtists(fromTimeStamp, limit = 10).first()
            .filter { it.artist.isYouTubeArtist }
            .shuffled().take(3)
        val songSeeds = database.mostPlayedSongs(fromTimeStamp, limit = 5).first()
            .shuffled().take(2)

        val candidatePlaylists = java.util.Collections.synchronizedList(mutableListOf<PlaylistItem>())

        kotlinx.coroutines.coroutineScope {
            artistSeeds.map { seed ->
                launch(Dispatchers.IO) {
                    YouTube.artist(seed.id).onSuccess { page ->
                        page.sections.forEach { section ->
                            section.items.filterIsInstance<PlaylistItem>().forEach { playlist ->
                                if (playlist.author?.name != "YouTube Music" && 
                                    playlist.author?.name != "YouTube" && 
                                    playlist.author?.name != "Playlist" &&
                                    playlist.author?.name != seed.artist.name &&
                                    !playlist.id.startsWith("RD") &&
                                    !playlist.id.startsWith("OLAK")
                                ) {
                                    candidatePlaylists.add(playlist)
                                }
                            }
                        }
                    }
                }
            }
            
            songSeeds.map { seed ->
                launch(Dispatchers.IO) {
                    val endpoint = YouTube.next(WatchEndpoint(videoId = seed.id)).getOrNull()?.relatedEndpoint
                    if (endpoint != null) {
                        YouTube.related(endpoint).onSuccess { page ->
                            page.playlists.forEach { playlist ->
                                if (playlist.author?.name != "YouTube Music" && 
                                    playlist.author?.name != "YouTube" && 
                                    playlist.author?.name != "Playlist" &&
                                    !playlist.id.startsWith("RD") &&
                                    !playlist.id.startsWith("OLAK")
                                ) {
                                    candidatePlaylists.add(playlist)
                                }
                            }
                        }
                    }
                }
            }
        }

        val uniqueCandidates = candidatePlaylists.distinctBy { it.id }.shuffled().take(5)

        val playlists = java.util.Collections.synchronizedList(mutableListOf<CommunityPlaylistItem>())

        kotlinx.coroutines.coroutineScope {
            uniqueCandidates.map { playlist ->
                launch(Dispatchers.IO) {
                    YouTube.playlist(playlist.id).onSuccess { page ->
                        val songs = page.songs.take(10)
                        if (songs.isNotEmpty()) {
                            // Use song count from the playlist page if available, otherwise use original
                            val songCountText = page.playlist.songCountText ?: playlist.songCountText
                            val updatedPlaylist = playlist.copy(songCountText = songCountText)
                            playlists.add(CommunityPlaylistItem(updatedPlaylist, songs))
                        }
                    }
                }
            }.forEach { it.join() }
        }

        communityPlaylists.value = playlists.shuffled()
    }

    /**
     * Runs one home section loader in isolation: a failing section (network error, blocked YouTube,
     * unexpected payload, a queue item that isn't a YouTube id…) must never wipe out the whole home page.
     */
    /**
     * Builds [forYou]. Seeds are artists the user demonstrably likes; each seed contributes a few
     * top tracks of artists close to it, so the row is "more of this", not a global chart. Runs off
     * the catalog, which answers even with no account connected (public access).
     */
    /** True while the "For you" radio's first tracks are being picked (the dice spins). */
    val forYouStarting = MutableStateFlow(false)

    /**
     * The next dice's session, finding its first tracks in the background since the page opened:
     * the dice then starts at once instead of working a radio out from scratch.
     */
    @Volatile
    private var preparedSession: com.metrolist.music.playback.ForYouRecommender.Session? = null

    private fun newRadioSession() =
        com.metrolist.music.playback.ForYouRecommender.Session(
            database,
            context.dataStore.get(HideExplicitKey, false),
            // The covers on the page are left out: the radio should bring something new.
            exclude = forYou.value.orEmpty().map { it.id },
        )

    private fun prepareRadio() {
        if (preparedSession != null) return
        preparedSession = newRadioSession().also { it.warm(PREPARED_RADIO_TRACKS) }
    }

    /** The covers changed: the prepared session (which leaves them out) is made again. */
    private fun renewPreparedRadio() {
        preparedSession?.close()
        preparedSession = null
        prepareRadio()
    }

    /**
     * The radio from a tapped cover: that track plays at once, then songs of artists similar to it,
     * and on from those — not the dice's general mix.
     */
    fun forYouRadioFrom(
        start: SpotifyTrack,
        mapper: com.metrolist.music.playback.SpotifyYouTubeMapper,
    ): com.metrolist.music.playback.queues.SpotifyPagedQueue {
        starterRadio(start, mapper)?.let { return it }
        return com.metrolist.music.playback.queues.TrackRadioQueue(
            start = start,
            mapper = mapper,
            preload = mapper.quickMetadata(start),
        )
    }

    /**
     * The dice: recommendations from the listener's likes (see ForYouRecommender). Prepared in the
     * background, so usually instant; never more than [DICE_WAIT_MS] of thinking — then it plays
     * what it has, or covers not on the first page, or liked songs, while the radio catches up.
     */
    suspend fun forYouRadio(
        mapper: com.metrolist.music.playback.SpotifyYouTubeMapper,
    ): com.metrolist.music.playback.queues.SpotifyPagedQueue? {
        starterRadio(null, mapper)?.let { return it }
        val source = Catalog.source
        if (source != homeSource) return null
        val session = preparedSession?.also { preparedSession = null } ?: newRadioSession()
        val first = if (session.ready() >= DICE_FIRST_TRACKS) {
            session.next(DICE_FIRST_TRACKS, waitMs = 0)
        } else {
            forYouStarting.value = true
            try {
                kotlinx.coroutines.withContext(Dispatchers.IO) {
                    kotlinx.coroutines.withTimeoutOrNull(DICE_WAIT_MS + 500) { session.next(DICE_FIRST_TRACKS, waitMs = DICE_WAIT_MS) }
                }.orEmpty()
            } finally {
                forYouStarting.value = false
            }
        }
        if (source != Catalog.source) { session.close(); return null }
        prepareRadio()
        val start = first.ifEmpty { diceFallback() }.ifEmpty {
            session.close()
            return null
        }
        return com.metrolist.music.playback.queues.ForYouQueue(
            startTracks = start,
            sessionFactory = { session },
            mapper = mapper,
            preload = mapper.quickMetadata(start.first()),
        )
    }

    /**
     * The catalog didn't answer in time: the music starts anyway — with covers from the later
     * pages (recommendations too, just not new), else a few liked songs.
     */
    private fun diceFallback(): List<SpotifyTrack> {
        val covers = forYou.value.orEmpty().drop(DICE_FIRST_PAGE).shuffled().take(DICE_FIRST_TRACKS)
        if (covers.isNotEmpty()) return covers
        val source = com.metrolist.music.catalog.Catalog.source ?: return emptyList()
        return com.metrolist.music.catalog.LikedSongsCache.peek(source.name)?.tracks.orEmpty().filter { Catalog.sourceOf(it.id) == source }
            .filter { it.id.isNotEmpty() && !it.isLocal }
            .shuffled().take(DICE_FIRST_TRACKS)
    }

    /**
     * A listener the app knows next to nothing about: the home page is only the starter rows (and
     * friends), until their own history is enough for the usual one.
     */
    // Remembered from the last time: right after a start the page doesn't show the usual rows (built
    // from a history too short for them) for a moment before the starter ones replace them.
    private val homePrefs = context.getSharedPreferences("home_state", Context.MODE_PRIVATE)
    val newcomer = MutableStateFlow(homePrefs.getBoolean("newcomer", false))

    /** The starter rows for a [newcomer] (see [com.metrolist.music.home.StarterPicks]). */
    val starterPicks = MutableStateFlow<com.metrolist.music.home.StarterPicks.Shown?>(null)

    /**
     * A newcomer's "For you" radio (the covers and the dice): the app has no history to pick from,
     * so it plays the starter picks — squares and rows — in a new order, the tapped one first.
     */
    private fun starterRadio(
        start: SpotifyTrack?,
        mapper: com.metrolist.music.playback.SpotifyYouTubeMapper,
    ): com.metrolist.music.playback.queues.SpotifyPagedQueue? {
        if (!newcomer.value) return null
        val picks = starterPicks.value ?: return null
        val pool = (picks.grid + picks.genreRows.flatMap { it.tracks } + picks.artistRows.flatMap { it.tracks })
            .shuffled().filter { it.id != start?.id }
        val tracks = (listOfNotNull(start) + pool).distinctBy { it.id }.ifEmpty { return null }
        return com.metrolist.music.playback.queues.SpotifyPlaylistQueue(
            playlistId = "starter_radio_${System.currentTimeMillis()}",
            initialTracks = tracks,
            startIndex = 0,
            mapper = mapper,
        )
    }

    private suspend fun loadStarterPicks(hideExplicit: Boolean) {
        // Starter picks serve guests only. A linked account owns the entire feed.
        if (Catalog.source != null) return
        val starter = com.metrolist.music.home.StarterPicks
        val plays = database.eventCount().first()
        // This path is only for guests.
        val account = withTimeoutOrNull(ACCOUNT_LIKES_WAIT_MS) { com.metrolist.music.catalog.AccountLikes.all() }
            ?: com.metrolist.music.catalog.AccountLikes.lastKnown()
        val likes = com.metrolist.music.catalog.AccountLikes
        val likedKeys = HashSet<String>()
        com.metrolist.music.catalog.LikedView.recommendationLikes(database, com.metrolist.music.constants.SongSortType.CREATE_DATE, true).first().forEach {
            likedKeys += likes.trackKey(it.artists.firstOrNull()?.name.orEmpty(), it.song.title)
        }
        account.tracks.forEach { likedKeys += likes.trackKey(it.artist, it.title) }
        val followedKeys = HashSet<String>()
        database.artistsBookmarkedByCreateDateAsc().first().forEach { followedKeys += likes.artistKey(it.artist.name) }
        account.artists.forEach { followedKeys += likes.artistKey(it) }
        val isNewcomer = starter.isNewcomer(plays = plays, liked = likedKeys.size, followed = followedKeys.size)
        Timber.i("home: %d listens, %d liked, %d followed → newcomer %s", plays, likedKeys.size, followedKeys.size, isNewcomer)
        if (Catalog.source != null) return
        val wasNewcomer = newcomer.value
        newcomer.value = isNewcomer
        homePrefs.edit().putBoolean("newcomer", isNewcomer).apply()
        // Just grown out of it: loadForYou skipped its squares this time, so they come now.
        if (wasNewcomer && !isNewcomer) loadForYou(hideExplicit)
        val shown = if (isNewcomer) starter.build(context, hideExplicit) else null
        if (Catalog.source != null) return
        starterPicks.value = shown
        // A newcomer's "For you" is the site's squares, in the usual grid with its dice.
        if (shown != null) forYou.value = withOwnPicks(shown.grid, starter.personalShare(plays), hideExplicit).ifEmpty { null }
    }

    /**
     * [share] of the site's squares swapped for the listener's own recommendations, spread evenly
     * through the grid; the site's picks fill in whatever the recommender can't find yet.
     */
    private suspend fun withOwnPicks(site: List<SpotifyTrack>, share: Double, hideExplicit: Boolean): List<SpotifyTrack> {
        val wanted = kotlin.math.round(site.size * share).toInt()
        if (wanted <= 0) return site
        val own = runCatching {
            val session = com.metrolist.music.playback.ForYouRecommender.Session(database, hideExplicit, exclude = site.map { it.id })
            try {
                session.next(wanted)
            } finally {
                session.close()
            }
        }.onFailure { Timber.w(it, "home: own picks for a newcomer failed") }.getOrDefault(emptyList())
        if (own.isEmpty()) return site
        val out = site.toMutableList()
        val step = site.size.toDouble() / own.size
        own.forEachIndexed { i, track -> out[((i + 0.5) * step).toInt().coerceIn(0, out.lastIndex)] = track }
        return out
    }

    /** See [com.metrolist.music.playback.ForYouRecommender] for how the row is chosen. */
    private suspend fun loadForYou(hideExplicit: Boolean) {
        // A newcomer's squares are the starter ones (set by loadStarterPicks), not these.
        if (newcomer.value) return
        val main = Catalog.source
        // The squares from last time show at once: building new ones can take longer than the
        // section's time limit (Spotify's mixes, a slow network), and the grid then stayed missing.
        if (forYou.value == null) savedForYou(main)?.let { if (main == Catalog.source) forYou.value = it }
        // Right after launch the account often isn't signed in yet (the network or VPN still coming
        // up): the build came back empty and the squares stayed missing until a pull to refresh.
        // A few more tries, a little apart, while the old squares (if any) stay on screen.
        var built = com.metrolist.music.playback.ForYouRecommender.build(database, hideExplicit)
        for (waitMs in FOR_YOU_RETRY_MS) {
            if (Catalog.source != main) return
            if (built.isNotEmpty()) break
            kotlinx.coroutines.delay(waitMs)
            built = com.metrolist.music.playback.ForYouRecommender.build(database, hideExplicit)
        }
        if (Catalog.source != main) return
        if (built.isNotEmpty() || forYou.value == null) forYou.value = built.ifEmpty { null }
        if (built.isNotEmpty()) saveForYou(main, built)
        renewPreparedRadio()
        // The whole Liked Songs read in the background (for the next covers and dice), not only
        // for those who open the list.
        com.metrolist.music.catalog.LikedSongsSync.start()
    }

    private fun forYouFile(main: MetadataSource?) = java.io.File(context.filesDir, "for_you_v2_${main?.name ?: "guest"}.json")
    private val forYouJson = Json { ignoreUnknownKeys = true }

    private fun savedForYou(main: MetadataSource?): List<SpotifyTrack>? = runCatching {
        forYouJson.decodeFromString<List<SpotifyTrack>>(forYouFile(main).readText())
    }.getOrNull()?.takeIf { it.isNotEmpty() }

    private fun saveForYou(main: MetadataSource?, list: List<SpotifyTrack>) {
        runCatching { forYouFile(main).writeText(forYouJson.encodeToString(list)) }
    }

    private suspend fun <T> section(name: String, fallback: T, block: suspend () -> T): T =
        try {
            block()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            Timber.w(e, "home: section '$name' failed")
            fallback
        }

    private suspend fun load(force: Boolean = false) {
        try {
            // Superseding one load must not cancel the account-change collector.
            coroutineScope { launch { loadSections(force) }.join() }
        } finally {
            isLoading.value = false
            sectionsLoading.value = false
            firstLoadDone.value = true
        }
    }

    @Volatile private var homeSource: MetadataSource? = null
    private val sectionJob = java.util.concurrent.atomic.AtomicReference<kotlinx.coroutines.Job?>()

    private suspend fun loadSections(force: Boolean = false) = coroutineScope {
        Catalog.awaitAccounts()
        val current = coroutineContext[kotlinx.coroutines.Job]
        sectionJob.getAndSet(current)?.takeIf { it != current }?.cancel()
        val main = Catalog.source
        if (main != homeSource) {
            homeSource = main
            preparedSession?.close()
            preparedSession = null
            forYou.value = null
            starterPicks.value = null
            newcomer.value = false
            spotifyHomeSections.value = null
            spotifyMixes.value = null
            homePage.value = null
            selectedChip.value = null
            previousHomePage.value = null
            allLocalItems.value = emptyList()
            allYtItems.value = emptyList()
        }
        isLoading.value = true
        sectionsLoading.value = true
        val hideExplicit = context.dataStore.get(HideExplicitKey, false)
        val hideVideoSongs = context.dataStore.get(HideVideoSongsKey, false)
        val hideYoutubeShorts = context.dataStore.get(HideYoutubeShortsKey, false)
        val fromTimeStamp = System.currentTimeMillis() - 86400000L * 7 * 2

        // Read Spotify preferences directly from DataStore to avoid StateFlow race condition
        val prefs = context.dataStore.data.first()
        val spotifyEnabled = prefs[EnableSpotifyKey] ?: false
        val spotifyUseForHome = prefs[UseSpotifyHomeKey] ?: false
        val spotifyHasToken = (prefs[SpotifyAccessTokenKey] ?: "").isNotEmpty()
        val vkMain = main == MetadataSource.VK
        val isSpotifyHome = main == MetadataSource.SPOTIFY && spotifyEnabled && spotifyUseForHome && spotifyHasToken
        val withYouTube = main == null
        val useYouTubeHome = main == null || main == MetadataSource.YOUTUBE
        youtubeHome.value = useYouTubeHome

        // Local play history — always loaded regardless of Spotify mode
        recentlyPlayed.value = database.events().first()
            .distinctBy { it.song.id }
            .take(40)
            .map { it.song }
            .filterVideoSongs(hideVideoSongs)

        // Every row loads side by side and shows as soon as it is ready: one after another, a slow or
        // blocked source (YouTube without a VPN) kept the whole page on placeholders for minutes.
        val jobs = mutableListOf<kotlinx.coroutines.Job>()
        // No time limit: the saved squares stand in meanwhile (see loadForYou), and a build that took
        // over the limit used to be thrown away, leaving no grid at all.
        val forYouJob = launch { section("forYou", Unit) { loadForYou(hideExplicit) } }
        jobs += forYouJob
        // After "For you": the starter squares stand in for it only when the app has none of its own.
        jobs += launch {
            forYouJob.join()
            section("starterPicks", Unit) { withTimeoutOrNull(SECTION_TIMEOUT_MS) { loadStarterPicks(hideExplicit) } }
        }
        // The personal rows are rebuilt behind the page (their genre lookups can take a while) and
        // show row by row; the saved ones stay meanwhile. Not waited for, so a pull-to-refresh ends.
        viewModelScope.launch(Dispatchers.IO) {
            section("homeFeed", Unit) { com.metrolist.music.home.HomeFeed.refresh(database, hideExplicit, force) }
        }
        jobs += launch {
            val spotifyLoaded = isSpotifyHome && section("spotifyHome", false) {
                withTimeoutOrNull(SECTION_TIMEOUT_MS) {
                    if (SpotifyTokenManager.ensureAuthenticated()) loadSpotifyHome(hideExplicit) else false
                } ?: false
            }
            var vkLoaded = false
            if (!isSpotifyHome) {
                spotifyMixes.value = null
                vkLoaded = vkMain && section("vkHome", false) {
                    withTimeoutOrNull(SECTION_TIMEOUT_MS) { loadVkHome() } ?: false
                }
                if (!vkLoaded) spotifyHomeSections.value = null
            }
            // A failed main feed must not promote a secondary account.
            if (!spotifyLoaded && !vkLoaded && useYouTubeHome) {
                section("youtubeHome", Unit) {
                    withTimeoutOrNull(SECTION_TIMEOUT_MS) {
                        YouTube.home().onSuccess { page ->
                            homePage.value = page.copy(
                                sections = page.sections.mapNotNull { section ->
                                    val filteredItems = section.items.filterExplicit(hideExplicit).filterVideoSongs(hideVideoSongs).filterYoutubeShorts(hideYoutubeShorts)
                                    if (filteredItems.isEmpty()) null else section.copy(items = filteredItems)
                                }
                            )
                        }.onFailure { reportException(it) }
                    }
                }
            } else {
                homePage.value = null
            }
        }

        if (withYouTube) {
            jobs += launch { section("quickPicks", Unit) { withTimeoutOrNull(SECTION_TIMEOUT_MS) { getQuickPicks() } } }
            jobs += launch { section("dailyDiscover", Unit) { withTimeoutOrNull(SECTION_TIMEOUT_MS) { getDailyDiscover() } } }
            jobs += launch { section("communityPlaylists", Unit) { withTimeoutOrNull(SECTION_TIMEOUT_MS) { getCommunityPlaylists() } } }
            jobs += launch {
                section("forgottenFavorites", Unit) {
                    forgottenFavorites.value = database.forgottenFavorites().first().filterVideoSongs(hideVideoSongs).shuffled().take(20)
                }
            }
            jobs += launch {
                section("keepListening", Unit) {
                    val keepListeningSongs = database.mostPlayedSongs(fromTimeStamp, limit = 15, offset = 5).first().filterVideoSongs(hideVideoSongs).shuffled().take(10)
                    val keepListeningAlbums = database.mostPlayedAlbums(fromTimeStamp, limit = 8, offset = 2).first().filter { it.album.thumbnailUrl != null }.shuffled().take(5)
                    val keepListeningArtists = database.mostPlayedArtists(fromTimeStamp).first().filter { it.artist.isYouTubeArtist && it.artist.thumbnailUrl != null }.shuffled().take(5)
                    keepListening.value = (keepListeningSongs + keepListeningAlbums + keepListeningArtists).shuffled()
                }
            }
            if (YouTube.cookie != null) jobs += launch { section("accountPlaylists", Unit) { withTimeoutOrNull(SECTION_TIMEOUT_MS) { loadAccountPlaylists() } } }
            jobs += launch {
                section("similarRecommendations", Unit) {
                    withTimeoutOrNull(SECTION_TIMEOUT_MS) {
                        similarRecommendations.value = similarRecommendations(fromTimeStamp, hideExplicit, hideVideoSongs)
                    }
                }
            }
            launch(Dispatchers.IO) {
                YouTube.explore().onSuccess { page ->
                    explorePage.value = page.copy(
                        newReleaseAlbums = page.newReleaseAlbums.filterExplicit(hideExplicit)
                    )
                }.onFailure { reportException(it) }
            }
        } else {
            explorePage.value = null
            quickPicks.value = null
            dailyDiscover.value = null
            communityPlaylists.value = null
            forgottenFavorites.value = null
            keepListening.value = null
            similarRecommendations.value = null
        }

        // The page counts as loaded (placeholders go, the launch intro may end) as soon as something
        // real is on it, or after a few seconds whatever happens.
        launch {
            withTimeoutOrNull(FIRST_CONTENT_WAIT_MS) {
                kotlinx.coroutines.flow.combine(forYou, com.metrolist.music.home.HomeFeed.feed, homePage, spotifyHomeSections) { fy, feed, page, spotify ->
                    !fy.isNullOrEmpty() || (feed != null && (feed.newReleases.isNotEmpty() || feed.similar.isNotEmpty())) ||
                        page != null || !spotify.isNullOrEmpty()
                }.first { it }
            }
            isLoading.value = false
            firstLoadDone.value = true
        }

        jobs.joinAll()
        sectionsLoading.value = false

        if (withYouTube) {
            allLocalItems.value = (quickPicks.value.orEmpty() + forgottenFavorites.value.orEmpty() + keepListening.value.orEmpty())
                .filter { it is Song || it is Album }
            allYtItems.value = similarRecommendations.value?.flatMap { it.items }.orEmpty() +
                    homePage.value?.sections?.flatMap { it.items }.orEmpty()
        }
        isLoading.value = false
    }

    private suspend fun similarRecommendations(
        fromTimeStamp: Long,
        hideExplicit: Boolean,
        hideVideoSongs: Boolean,
    ): List<SimilarRecommendation> = coroutineScope {
        val artistRecommendations = async {
            database.mostPlayedArtists(fromTimeStamp, limit = 15).first()
                .filter { it.artist.isYouTubeArtist }
                .shuffled().take(4)
                .mapNotNull {
                    val items = mutableListOf<YTItem>()
                    YouTube.artist(it.id).onSuccess { page ->
                        page.sections.takeLast(3).forEach { section -> items += section.items }
                    }
                    SimilarRecommendation(
                        title = it,
                        items = items
                            .distinctBy { item -> item.id }
                            .filterExplicit(hideExplicit)
                            .filterVideoSongs(hideVideoSongs)
                            .shuffled()
                            .take(12)
                            .ifEmpty { return@mapNotNull null },
                    )
                }
        }
        val songRecommendations = async {
            database.mostPlayedSongs(fromTimeStamp, limit = 15).first()
                .filter { it.album != null }
                .shuffled().take(3)
                .mapNotNull { song ->
                    val endpoint = YouTube.next(WatchEndpoint(videoId = song.id)).getOrNull()?.relatedEndpoint ?: return@mapNotNull null
                    val page = YouTube.related(endpoint).getOrNull() ?: return@mapNotNull null
                    SimilarRecommendation(
                        title = song,
                        items = (page.songs.shuffled().take(10) +
                                page.albums.shuffled().take(5) +
                                page.artists.shuffled().take(3) +
                                page.playlists.shuffled().take(3))
                            .distinctBy { it.id }
                            .filterExplicit(hideExplicit)
                            .filterVideoSongs(hideVideoSongs)
                            .shuffled()
                            .ifEmpty { return@mapNotNull null },
                    )
                }
        }
        val albumRecommendations = async {
            database.mostPlayedAlbums(fromTimeStamp, limit = 10).first()
                .filter { it.album.thumbnailUrl != null && !it.id.startsWith("spotify:") }
                .shuffled().take(2)
                .mapNotNull { album ->
                    val items = mutableListOf<YTItem>()
                    YouTube.album(album.id).onSuccess { page -> items += page.otherVersions }
                    album.artists.firstOrNull()?.id?.let { artistId ->
                        YouTube.artist(artistId).onSuccess { page -> page.sections.lastOrNull()?.items?.let { items += it } }
                    }
                    SimilarRecommendation(
                        title = album,
                        items = items
                            .distinctBy { it.id }
                            .filterExplicit(hideExplicit)
                            .filterVideoSongs(hideVideoSongs)
                            .shuffled()
                            .take(10)
                            .ifEmpty { return@mapNotNull null },
                    )
                }
        }
        (runCatching { artistRecommendations.await() }.getOrDefault(emptyList()) +
            runCatching { songRecommendations.await() }.getOrDefault(emptyList()) +
            runCatching { albumRecommendations.await() }.getOrDefault(emptyList())).shuffled()
    }

    /**
     * Spotify's home feed in the app's language, as before, without the sections the app does
     * better itself (see [com.metrolist.music.home.SpotifyHomeFilter]). Spotify's own playlists are
     * kept only when they are the listener's mixes; those go into one row, "Your mixes".
     */
    /** VK as the main account: its "For you" recommendations, as the first row of the home page. */
    private suspend fun loadVkHome(): Boolean {
        val tracks = com.metrolist.music.catalog.VkCatalog.recommendations()
        if (tracks.isEmpty() || Catalog.source != MetadataSource.VK) return false
        spotifyHomeSections.value = listOf(
            SpotifyHomeSection(title = "vk_recommendations", type = SectionType.TRACKS, tracks = tracks.take(60)),
        )
        return true
    }

    private suspend fun loadSpotifyHome(hideExplicit: Boolean): Boolean = coroutineScope {
        val language = context.resources.configuration.locales.get(0)?.language
        // The followed artists' releases: two pages, so the row has plenty to scroll through.
        val newReleasesDeferred = async {
            // A page of 50 where Spotify allows it, else its usual 20.
            Spotify.newReleases(limit = 50).recoverCatching { Spotify.newReleases(limit = 20).getOrThrow() }.mapCatching { first ->
                val albums = first.albums?.items.orEmpty()
                if ((first.albums?.total ?: 0) > albums.size) {
                    val more = Spotify.newReleases(limit = 50, offset = albums.size).getOrNull()?.albums?.items.orEmpty()
                    first.copy(albums = first.albums?.copy(items = (albums + more).distinctBy { it.id }))
                } else {
                    first
                }
            }
        }
        val homeDeferred = async { Spotify.home(sectionItemsLimit = 20, language = language) }
        val feedData = com.metrolist.music.home.HomeFeed.feed.value
        val artists = feedData?.favoriteArtists.orEmpty()
        val genres = feedData?.genres.orEmpty()
        val sections = mutableListOf<SpotifyHomeSection>()
        val mixes = LinkedHashMap<String, SpotifyPlaylist>()

        newReleasesDeferred.await().onSuccess { newReleases ->
            // The feed also lists re-delivered old albums (new id, old date) and twin ids of one album.
            val cutoff = java.time.LocalDate.now().minusDays(90).toString()
            val albums = newReleases.albums?.items.orEmpty()
                .filter { a -> a.releaseDate.isNullOrBlank() || a.releaseDate!!.take(10) >= cutoff }
                .distinctBy { a -> a.name.trim().lowercase() + "|" + a.artists.firstOrNull()?.name.orEmpty().trim().lowercase() }
            if (albums.isNotEmpty()) sections += SpotifyHomeSection(title = "spotify_new_releases", type = SectionType.ALBUMS, albums = albums)
        }.onFailure { Timber.w(it, "spotifyHome: newReleases failed") }

        homeDeferred.await().onSuccess { feed ->
            feed.sections.forEach { raw ->
                if (com.metrolist.music.home.SpotifyHomeFilter.isRemovedSection(raw.title)) return@forEach
                val spotifyMade = raw.items.filterIsInstance<SpotifyHomeFeedItem.Playlist>()
                    .filter { it.ownerName.equals("Spotify", ignoreCase = true) }
                spotifyMade.filter { com.metrolist.music.home.SpotifyHomeFilter.isOwnMix(it.name, artists, genres) }
                    .forEach { mixes.putIfAbsent(it.id, toSpotifyPlaylist(it)) }
                // Spotify's playlists leave the section (mixes are in their own row, the rest is editorial).
                val rest = raw.copy(items = raw.items.filterNot { it is SpotifyHomeFeedItem.Playlist && it.ownerName.equals("Spotify", ignoreCase = true) })
                convertHomeSection(rest)?.let(sections::add)
            }
        }.onFailure { Timber.w(it, "spotifyHome: home failed") }

        if (Catalog.source != MetadataSource.SPOTIFY) return@coroutineScope false
        spotifyHomeSections.value = sections.ifEmpty { null }
        spotifyMixes.value = mixes.values.toList().ifEmpty { null }
        sections.isNotEmpty() || mixes.isNotEmpty()
    }

    // P4: keep only taste-based playlists. Spotify seeds the home feed with generic
    // editorial playlists (charts like "Top 100…", mood/decade compilations) that are
    // owned by the "Spotify" account and not made for this user. Personal mixes
    // (Daily Mix, Discover Weekly, Release Radar) are Spotify-owned but carry a
    // `madeForUsername`, so we keep those.
    private fun SpotifyHomeFeedItem.Playlist.isTasteBased(): Boolean {
        val owner = ownerName?.trim()
        if (!owner.equals("Spotify", ignoreCase = true)) return true
        val n = name.trim().lowercase()
        val personalPrefixes = listOf(
            "daily mix", "discover weekly", "release radar", "on repeat", "repeat rewind",
            "your time capsule", "time capsule", "your top songs", "your summer rewind",
            "made for", "blend", "микс дня", "открытия недели", "радар новинок",
        )
        return madeForUsername != null || personalPrefixes.any { n.startsWith(it) || n.contains(it) }
    }

    private fun convertHomeSection(feedSection: SpotifyHomeFeedSection): SpotifyHomeSection? {
        val title = feedSection.title ?: return null

        val playlists = feedSection.items
            .filterIsInstance<SpotifyHomeFeedItem.Playlist>()
            .filter { it.isTasteBased() }
        val albums = feedSection.items.filterIsInstance<SpotifyHomeFeedItem.Album>()
        val artists = feedSection.items.filterIsInstance<SpotifyHomeFeedItem.Artist>()

        val counts = listOf(
            SectionType.PLAYLISTS to playlists.size,
            SectionType.ALBUMS to albums.size,
            SectionType.ARTISTS to artists.size,
        )
        val (dominant, size) = counts.maxByOrNull { it.second } ?: return null
        if (size == 0) return null

        return when (dominant) {
            SectionType.PLAYLISTS -> SpotifyHomeSection(
                title = title,
                type = SectionType.PLAYLISTS,
                playlists = playlists.map(::toSpotifyPlaylist),
            )
            SectionType.ALBUMS -> SpotifyHomeSection(
                title = title,
                type = SectionType.ALBUMS,
                albums = albums.map(::toSpotifyAlbum),
            )
            SectionType.ARTISTS -> SpotifyHomeSection(
                title = title,
                type = SectionType.ARTISTS,
                artists = artists.map(::toSpotifyArtist),
            )
            SectionType.TRACKS -> null
        }
    }

    private fun toSpotifyPlaylist(p: SpotifyHomeFeedItem.Playlist): SpotifyPlaylist =
        SpotifyPlaylist(
            id = p.id,
            name = p.name,
            description = p.description,
            images = p.imageUrl?.let { listOf(SpotifyImage(url = it)) } ?: emptyList(),
            owner = p.ownerName?.let { SpotifyPlaylistOwner(displayName = it) },
            tracks = SpotifyPlaylistTracksRef(total = p.totalCount),
            uri = p.uri,
        )

    private fun toSpotifyAlbum(a: SpotifyHomeFeedItem.Album): SpotifyAlbum =
        SpotifyAlbum(
            id = a.id,
            name = a.name,
            albumType = a.albumType,
            artists = a.artists,
            images = a.imageUrl?.let { listOf(SpotifyImage(url = it)) } ?: emptyList(),
            uri = a.uri,
        )

    private fun toSpotifyArtist(ar: SpotifyHomeFeedItem.Artist): SpotifyArtist =
        SpotifyArtist(
            id = ar.id,
            name = ar.name,
            images = ar.imageUrl?.let { listOf(SpotifyImage(url = it)) } ?: emptyList(),
            uri = ar.uri,
        )

    private val _isLoadingMore = MutableStateFlow(false)
    fun loadMoreYouTubeItems(continuation: String?) {
        if (continuation == null || _isLoadingMore.value) return
        val hideExplicit = context.dataStore.get(HideExplicitKey, false)
        val hideVideoSongs = context.dataStore.get(HideVideoSongsKey, false)
        val hideYoutubeShorts = context.dataStore.get(HideYoutubeShortsKey, false)

        viewModelScope.launch(Dispatchers.IO) {
            _isLoadingMore.value = true
            val nextSections = YouTube.home(continuation).getOrNull() ?: run {
                _isLoadingMore.value = false
                return@launch
            }

            homePage.value = nextSections.copy(
                chips = homePage.value?.chips,
                sections = (homePage.value?.sections.orEmpty() + nextSections.sections).mapNotNull { section ->
                    val filteredItems = section.items.filterExplicit(hideExplicit).filterVideoSongs(hideVideoSongs).filterYoutubeShorts(hideYoutubeShorts)
                    if (filteredItems.isEmpty()) null else section.copy(items = filteredItems)
                }
            )
            _isLoadingMore.value = false
        }
    }

    fun toggleChip(chip: HomePage.Chip?) {
        if (chip == null || chip == selectedChip.value && previousHomePage.value != null) {
            homePage.value = previousHomePage.value
            previousHomePage.value = null
            selectedChip.value = null
            return
        }

        if (selectedChip.value == null) {
            previousHomePage.value = homePage.value
        }

        viewModelScope.launch(Dispatchers.IO) {
            val hideExplicit = context.dataStore.get(HideExplicitKey, false)
            val hideVideoSongs = context.dataStore.get(HideVideoSongsKey, false)
            val hideYoutubeShorts = context.dataStore.get(HideYoutubeShortsKey, false)
            val nextSections = YouTube.home(params = chip.endpoint?.params).getOrNull() ?: return@launch

            homePage.value = nextSections.copy(
                chips = homePage.value?.chips,
                sections = nextSections.sections.map { section ->
                    section.copy(items = section.items.filterExplicit(hideExplicit).filterVideoSongs(hideVideoSongs).filterYoutubeShorts(hideYoutubeShorts))
                }
            )
            selectedChip.value = chip

            // Fetch podcast-specific data when podcasts chip is selected
            if (chip.title.contains("Podcast", ignoreCase = true)) {
                fetchPodcastData()
            }
        }
    }

    private suspend fun fetchPodcastData() {
        // Fetch saved podcast shows from official API
        YouTube.savedPodcastShows().onSuccess { shows ->
            savedPodcastShows.value = shows
        }.onFailure {
            reportException(it)
        }

        // Fetch episodes for later from official API
        YouTube.episodesForLater().onSuccess { episodes ->
            episodesForLater.value = episodes
        }.onFailure {
            reportException(it)
        }
    }

    private val playlistCacheJson = Json { ignoreUnknownKeys = true }
    private val playlistCacheKey = androidx.datastore.preferences.core.stringPreferencesKey("spotify_cached_playlists_json")

    private suspend fun loadCachedPlaylists(): List<SpotifyPlaylist> {
        return try {
            val prefs = context.dataStore.data.first()
            val jsonStr = prefs[playlistCacheKey] ?: return emptyList()
            playlistCacheJson.decodeFromString<List<SpotifyPlaylist>>(jsonStr)
        } catch (e: Exception) {
            Timber.w(e, "HomeVM: failed to load cached playlists")
            emptyList()
        }
    }

    private suspend fun loadAccountPlaylists() {
        val hideYoutubeShorts = context.dataStore.get(HideYoutubeShortsKey, false)
        YouTube.library("FEmusic_liked_playlists").completed().onSuccess {
            accountPlaylists.value = it.items.filterIsInstance<PlaylistItem>()
                .filterNot { it.id == "SE" }
                .filterYoutubeShorts(hideYoutubeShorts)
        }.onFailure {
            reportException(it)
        }
    }

    fun refresh() {
        if (isRefreshing.value) return
        isRefreshing.value = true
        viewModelScope.launch(Dispatchers.IO) {
            // If a chip is selected, reload the chip's content instead of the default home
            val currentChip = selectedChip.value
            if (currentChip != null) {
                val hideExplicit = context.dataStore.get(HideExplicitKey, false)
                val hideVideoSongs = context.dataStore.get(HideVideoSongsKey, false)
                val hideYoutubeShorts = context.dataStore.get(HideYoutubeShortsKey, false)
                val nextSections = YouTube.home(params = currentChip.endpoint?.params).getOrNull()
                if (nextSections != null) {
                    homePage.value = nextSections.copy(
                        chips = homePage.value?.chips,
                        sections = nextSections.sections.map { section ->
                            section.copy(items = section.items.filterExplicit(hideExplicit).filterVideoSongs(hideVideoSongs).filterYoutubeShorts(hideYoutubeShorts))
                        }
                    )
                }
            } else {
                load(force = true)
            }
            isRefreshing.value = false
        }
        // Run sync when user manually refreshes
        viewModelScope.launch(Dispatchers.IO) {
            syncUtils.tryAutoSync()
        }
    }

    companion object {
        /** Set once the home page finished its first load; the launch intro waits for it. */
        val firstLoadDone = MutableStateFlow(false)

        private const val SECTION_TIMEOUT_MS = 40_000L

        /** Pauses before trying "For you" again when the account wasn't ready yet. */
        private val FOR_YOU_RETRY_MS = listOf(3_000L, 8_000L, 15_000L)

        /** How long the home waits for the accounts' likes before going by the last known ones. */
        private const val ACCOUNT_LIKES_WAIT_MS = 15_000L
        private const val FIRST_CONTENT_WAIT_MS = 5_000L
    }

    init {
        // Load home data
        viewModelScope.launch(Dispatchers.IO) {
            context.dataStore.data
                .map { it[InnerTubeCookieKey] }
                .distinctUntilChanged()
                .first()

            // Accounts connected before this switch existed never got it turned on, so their home
            // page stayed on YouTube recommendations. Only untouched settings are migrated — a
            // deliberate "off" (false) is left alone.
            val prefs = context.dataStore.data.first()
            if ((prefs[SpotifyAccessTokenKey] ?: "").isNotEmpty() && prefs[UseSpotifyHomeKey] == null) {
                context.dataStore.edit { it[UseSpotifyHomeKey] = true }
            }

            load()
        }

        // Connecting (or disconnecting) an account has to change the home page right away:
        // the first load happens before login, so without this the user stays on the stock
        // YouTube recommendations until the app is restarted.
        viewModelScope.launch(Dispatchers.IO) {
            context.dataStore.data
                .map { prefs ->
                    listOf(
                        (prefs[EnableSpotifyKey] ?: false).toString(),
                        (prefs[UseSpotifyHomeKey] ?: false).toString(),
                        (prefs[SpotifyHomeOnlyKey] ?: false).toString(),
                        (prefs[SpotifyAccessTokenKey] ?: "").isNotEmpty().toString(),
                        (prefs[YandexAccessTokenKey] ?: "").isNotEmpty().toString(),
                        // Another main account: the page is built anew for it (see the catalog's
                        // own watch below, which also sees the account losing its role by signing out).
                    ).joinToString("|")
                }
                .distinctUntilChanged()
                .drop(1)
                .collect {
                    load()
                }
        }

        // The main account itself, as the catalog resolves it: signing out of YouTube Music (or any
        // main account) hands the role to another one without touching the "primary" setting, so
        // the page above would stay as it was. Rebuilt at once, its saved personal rows renewed.
        viewModelScope.launch(Dispatchers.IO) {
            com.metrolist.music.catalog.Catalog.awaitAccounts()
            com.metrolist.music.catalog.Catalog.state
                .map { s -> "${s.source?.name}|${s.youtubeConnected}" }
                .distinctUntilChanged()
                .drop(1)
                .collect {
                    com.metrolist.music.home.HomeFeed.markStale()
                    load()
                }
        }

        // Run sync in separate coroutine with cooldown to avoid blocking UI
        viewModelScope.launch(Dispatchers.IO) {
            syncUtils.tryAutoSync()
        }

        // Listen for cookie changes and reload account data
        viewModelScope.launch(Dispatchers.IO) {
            context.dataStore.data
                .map { it[InnerTubeCookieKey] }
                .collect { cookie ->
                    // Avoid processing if already processing
                    if (isProcessingAccountData) return@collect

                    // Always process cookie changes, even if same value (for logout/login scenarios)
                    lastProcessedCookie = cookie
                    isProcessingAccountData = true

                    try {
                        if (cookie != null && cookie.isNotEmpty()) {

                            // Update YouTube.cookie manually to ensure it's set
                            YouTube.cookie = cookie

                            // Fetch new account data
                            YouTube.accountInfo().onSuccess { info ->
                                accountName.value = info.name
                                accountImageUrl.value = info.thumbnailUrl
                            }.onFailure {
                                reportException(it)
                            }
                        } else {
                            accountName.value = "Guest"
                            accountImageUrl.value = null
                            accountPlaylists.value = null
                        }
                    } finally {
                        isProcessingAccountData = false
                    }
                }
        }

        // Listen for HideYoutubeShorts preference changes and reload account playlists instantly
        viewModelScope.launch(Dispatchers.IO) {
            context.dataStore.data
                .map { it[HideYoutubeShortsKey] ?: false }
                .distinctUntilChanged()
                .collect {
                    if (YouTube.cookie != null && accountPlaylists.value != null) {
                        loadAccountPlaylists()
                    }
                }
        }

        // Issue #145: Spotify pinned artwork (e.g. Discover Weekly) was captured at
        // pin time and never refreshed, so the speed dial kept showing the old image
        // even after Spotify rotated the playlist cover. Fetch the live playlist on
        // startup and update the cached SpeedDialItem when the thumbnail URL changed.
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val enabled = context.dataStore.get(EnableSpotifyKey, false)
                val token = context.dataStore.get(SpotifyAccessTokenKey, "")
                if (!enabled || token.isEmpty()) return@launch
                val pinned = database.speedDialDao.getAll().first()
                pinned.asSequence()
                    .filter { it.id.startsWith("spotify:") }
                    .forEach { item ->
                        val playlistId = item.id.removePrefix("spotify:")
                        Spotify.playlist(playlistId).onSuccess { playlist ->
                            val freshThumb = com.metrolist.spotify.SpotifyMapper
                                .getPlaylistThumbnail(playlist)
                            if (!freshThumb.isNullOrEmpty() && freshThumb != item.thumbnailUrl) {
                                database.speedDialDao.insert(
                                    item.copy(
                                        title = playlist.name.ifEmpty { item.title },
                                        thumbnailUrl = freshThumb,
                                    )
                                )
                            }
                        }
                    }
            } catch (e: Exception) {
                Timber.w(e, "Failed to refresh Spotify pinned thumbnails")
            }
        }
    }
}

private const val PREPARED_RADIO_TRACKS = 25

/** The dice plays this many at first; the rest of its radio follows from the same session. */
private const val DICE_FIRST_TRACKS = 6

/** The longest the dice may think (the listener's limit is 3–5 s, everything included). */
private const val DICE_WAIT_MS = 3_000L

/** Covers on the first page (a 3×3 page less the dice): the fallback picks from beyond them. */
private const val DICE_FIRST_PAGE = 8
