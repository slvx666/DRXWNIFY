/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.viewmodels

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.metrolist.music.constants.HideExplicitKey
import com.metrolist.music.constants.HideVideoSongsKey
import com.metrolist.music.constants.SongSortDescendingKey
import com.metrolist.music.constants.SongSortType
import com.metrolist.music.constants.SongSortTypeKey
import com.metrolist.music.db.MusicDatabase
import com.metrolist.music.db.entities.Song
import com.metrolist.music.extensions.filterExplicit
import com.metrolist.music.extensions.filterVideoSongs
import com.metrolist.music.extensions.toEnum
import com.metrolist.music.utils.SyncUtils
import com.metrolist.music.utils.dataStore
import com.metrolist.music.playback.DownloadUtil
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class AutoPlaylistViewModel
@Inject
constructor(
    @ApplicationContext context: Context,
    private val database: MusicDatabase,
    savedStateHandle: SavedStateHandle,
    private val syncUtils: SyncUtils,
    val downloadUtil: DownloadUtil,
) : ViewModel() {
    val playlist = savedStateHandle.get<String>("playlist")!!

    private val _isRefreshing = MutableStateFlow(false)
    val isRefreshing = _isRefreshing.asStateFlow()

    @OptIn(ExperimentalCoroutinesApi::class)
    val likedSongs: kotlinx.coroutines.flow.StateFlow<List<Song>?> =
        context.dataStore.data
            .map {
                Triple(
                    it[SongSortTypeKey].toEnum(SongSortType.CREATE_DATE) to (it[SongSortDescendingKey]
                        ?: true),
                    it[HideExplicitKey] ?: false,
                    it[HideVideoSongsKey] ?: false
                )
            }
            .distinctUntilChanged()
            .flatMapLatest { (sortDesc, hideExplicit, hideVideoSongs) ->
                val (sortType, descending) = sortDesc
                when (playlist) {
                    // One row per song of the main account, and the local likes it has no version of.
                    "liked" -> com.metrolist.music.catalog.LikedView.likedSongs(database, sortType, descending)
                        .map { it.filterExplicit(hideExplicit).filterVideoSongs(hideVideoSongs) }

                    // Liked only inside the app: tracks the account (or VK) can't take, and local
                    // copies of songs the account has (the account's version is in Liked Songs).
                    "local_liked" -> database.likedSongs(sortType, descending)
                        .map { songs ->
                            val localIds = com.metrolist.music.catalog.LikedView.localAmong(database, songs)
                            songs.filter { it.id in localIds }
                                .filterExplicit(hideExplicit).filterVideoSongs(hideVideoSongs)
                        }
                        .flowOn(Dispatchers.IO)

                    "downloaded" -> database.downloadedSongs(sortType, descending)
                        .map { it.filterExplicit(hideExplicit).filterVideoSongs(hideVideoSongs) }

                    "uploaded" -> database.uploadedSongs(sortType, descending)
                        .map { it.filterExplicit(hideExplicit).filterVideoSongs(hideVideoSongs) }

                    else -> kotlinx.coroutines.flow.flowOf(emptyList<Song>())
                }
            }
            .stateIn(viewModelScope, kotlinx.coroutines.flow.SharingStarted.Lazily, null)

    /**
     * Of the liked songs, those kept in the app alone (a YouTube, VK… track the account's catalog
     * has no match for): marked "Not on Spotify / Yandex Music" too, as the account can't hold them.
     */
    val localOnlyIds =
        likedSongs.map { songs ->
            if (playlist != "liked" || songs.isNullOrEmpty()) emptySet()
            else com.metrolist.music.playback.LikeTarget.localOnlyAmong(database, songs.map { it.id })
        }.flowOn(Dispatchers.IO)
            .stateIn(viewModelScope, kotlinx.coroutines.flow.SharingStarted.Lazily, emptySet())

    fun syncLikedSongs() {
        val account = com.metrolist.music.catalog.Catalog.source
        val now = android.os.SystemClock.elapsedRealtime()
        synchronized(openedLikes) {
            if (openedLikes[account]?.let { now - it < 60_000L } == true) return
            openedLikes[account] = now
        }
        syncUtils.syncLikedSongs()
        syncUtils.syncSpotifyLikedSongs()
    }

    private companion object {
        val openedLikes = mutableMapOf<com.metrolist.music.constants.MetadataSource?, Long>()
    }

    fun syncUploadedSongs() {
        viewModelScope.launch(Dispatchers.IO) { syncUtils.syncUploadedSongs() }
    }

    fun refresh() {
        viewModelScope.launch(Dispatchers.IO) {
            _isRefreshing.value = true
            when (playlist) {
                "liked" -> {
                    syncUtils.syncLikedSongsSuspend()
                    syncUtils.syncSpotifyLikedSongsSuspend()
                }
                "uploaded" -> syncUtils.syncUploadedSongsSuspend()
                "downloaded" -> downloadUtil.reconcileWithDownloads()
            }
            _isRefreshing.value = false
        }
    }
}
