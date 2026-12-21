/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.viewmodels

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.metrolist.music.db.MusicDatabase
import com.metrolist.music.playback.SpotifyYouTubeMapper
import com.metrolist.music.catalog.Catalog
import com.metrolist.spotify.Spotify
import com.metrolist.spotify.models.SpotifyPlaylist
import com.metrolist.spotify.models.SpotifyPlaylistTrack
import com.metrolist.spotify.models.SpotifyTrack
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject

@HiltViewModel
class SpotifyPlaylistViewModel
@Inject
constructor(
    @ApplicationContext private val context: Context,
    savedStateHandle: SavedStateHandle,
    database: MusicDatabase,
) : ViewModel() {
    val playlistId: String = savedStateHandle.get<String>("playlistId")
        ?: throw IllegalArgumentException("playlistId is required")

    init {
        com.metrolist.music.playback.LibraryRecents.playlist(playlistId)
    }
    val mapper = SpotifyYouTubeMapper(database)

    private val _playlist = MutableStateFlow<SpotifyPlaylist?>(null)
    val playlist = _playlist.asStateFlow()

    private val _tracks = MutableStateFlow<List<SpotifyTrack>>(emptyList())
    val tracks = _tracks.asStateFlow()

    /** Raw playlist items including uid, needed for mutations */
    private val _playlistItems = MutableStateFlow<List<SpotifyPlaylistTrack>>(emptyList())
    val playlistItems = _playlistItems.asStateFlow()

    private val _isLoading = MutableStateFlow(true)
    val isLoading = _isLoading.asStateFlow()

    /**
     * Every page of the playlist is in. The first page shows at once and the rest follow: a
     * download started before that took only the first 100 tracks ("94 of 100" of a 226-track list).
     */
    private val _allLoaded = MutableStateFlow(false)
    val allLoaded = _allLoaded.asStateFlow()

    private val _isRefreshing = MutableStateFlow(false)
    val isRefreshing = _isRefreshing.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error = _error.asStateFlow()

    private val _mutationError = MutableStateFlow<String?>(null)
    val mutationError = _mutationError.asStateFlow()

    fun clearMutationError() {
        _mutationError.value = null
    }

    init {
        loadPlaylist()
    }

    fun refresh() {
        viewModelScope.launch(Dispatchers.IO) {
            _isRefreshing.value = true
            loadPlaylistInternal()
            _isRefreshing.value = false
        }
    }

    private fun loadPlaylist() {
        viewModelScope.launch(Dispatchers.IO) {
            _isLoading.value = true
            loadPlaylistInternal()
        }
    }

    private var otherOwner = false

    private suspend fun loadPlaylistInternal() {
        _error.value = null
        _allLoaded.value = false

        Catalog.playlist(playlistId).onSuccess { pl ->
            _playlist.value = pl
            otherOwner = Catalog.isEditablePlaylist(playlistId) && pl.owner?.id?.let { owner ->
                kotlinx.coroutines.withTimeoutOrNull(1500L) { Catalog.spotifyMyId() }?.let { it != owner }
            } == true
        }.onFailure { e ->
            Timber.e(e, "Failed to load Spotify playlist metadata")
            _error.value = e.message ?: "Failed to load playlist info"
        }

        Catalog.playlistTracks(playlistId, limit = PAGE_SIZE, offset = 0).onSuccess { paging ->
            val firstItems = paging.items
                .filter { it.track != null && !it.isLocal }

            // Emit first page immediately so the UI shows content fast
            _playlistItems.value = withLocalOrder(firstItems)
            _tracks.value = _playlistItems.value.mapNotNull { it.track }
            _isLoading.value = false

            val remaining = paging.total - paging.items.size
            if (remaining <= 0) {
                _allLoaded.value = true
                return@onSuccess
            }

            // Fetch remaining pages in parallel batches, emitting progressively
            val allItems = firstItems.toMutableList()
            val pageCount = (remaining + PAGE_SIZE - 1) / PAGE_SIZE
            val offsets = (0 until pageCount).map { paging.items.size + it * PAGE_SIZE }

            for (batch in offsets.chunked(PARALLEL_GROUP_SIZE)) {
                val results = coroutineScope {
                    batch.map { offset ->
                        async { Catalog.playlistTracks(playlistId, limit = PAGE_SIZE, offset = offset) }
                    }.awaitAll()
                }

                var failed = false
                for (result in results) {
                    result.onSuccess { page ->
                        allItems.addAll(page.items.filter { it.track != null && !it.isLocal })
                    }.onFailure { e ->
                        Timber.e(e, "Failed to load playlist tracks page")
                        failed = true
                    }
                }

                _playlistItems.value = withLocalOrder(allItems.toList())
                _tracks.value = _playlistItems.value.mapNotNull { it.track }

                if (failed) break
            }
            _allLoaded.value = true
        }.onFailure { e ->
            _error.value = e.message ?: "Failed to load playlist tracks"
            _isLoading.value = false
            Timber.e(e, "Failed to load Spotify playlist tracks")
        }
    }

    fun retry() = loadPlaylist()

    // ── Playlist Mutations ───────────────────────────────────────────────

    /**
     * Removes a track from the playlist using optimistic update:
     * the track is removed from the UI immediately, then the GQL mutation
     * is fired. On failure the track list is rolled back.
     */
    /** Playlists of a Yandex Music account are read-only here: reorder/rename/remove are Spotify-only. */
    val isEditable: Boolean get() = Catalog.isEditablePlaylist(playlistId)

    private fun rejectReadOnly(): Boolean {
        if (isEditable) return false
        _mutationError.value = context.getString(com.metrolist.music.R.string.catalog_read_only_playlist)
        return true
    }

    fun removeTrack(track: SpotifyTrack) {
        if (rejectReadOnly()) return
        val matchingItem = _playlistItems.value.firstOrNull { it.track?.id == track.id }
        val uid = matchingItem?.uid
        val uri = track.uri ?: "spotify:track:${track.id}"

        if (uid == null) {
            Timber.w("removeTrack: uid not found for ${track.id}, attempting removal by URI only")
        }

        val previousItems = _playlistItems.value
        val previousTracks = _tracks.value

        _playlistItems.value = previousItems.filter { it.track?.id != track.id }
        _tracks.value = previousTracks.filter { it.id != track.id }

        viewModelScope.launch(Dispatchers.IO) {
            val ref = Spotify.PlaylistItemRef(uri = uri, uid = uid ?: "")
            Spotify.removeTracksFromPlaylist(playlistId, listOf(ref))
                .onSuccess {
                    Timber.d("removeTrack: successfully removed ${track.id} from $playlistId")
                }
                .onFailure { e ->
                    Timber.e(e, "removeTrack: failed to remove ${track.id}, rolling back")
                    _playlistItems.value = previousItems
                    _tracks.value = previousTracks
                    _mutationError.value = e.message ?: "Failed to remove track"
                }
        }
    }

    /**
     * Renames the playlist. Uses optimistic update on the local name.
     */
    fun renamePlaylist(newName: String) {
        if (rejectReadOnly()) return
        val previousPlaylist = _playlist.value ?: return
        if (newName.isBlank() || newName == previousPlaylist.name) return

        _playlist.value = previousPlaylist.copy(name = newName)

        viewModelScope.launch(Dispatchers.IO) {
            Spotify.editPlaylistAttributes(playlistId, newName = newName)
                .onSuccess {
                    Timber.d("renamePlaylist: renamed $playlistId to '$newName'")
                }
                .onFailure { e ->
                    Timber.e(e, "renamePlaylist: failed, rolling back")
                    _playlist.value = previousPlaylist
                    _mutationError.value = e.message ?: "Failed to rename playlist"
                }
        }
    }

    /**
     * Adds tracks to the playlist (for "Add to Spotify playlist" flow).
     */
    fun addTracks(trackUris: List<String>) {
        if (rejectReadOnly()) return
        viewModelScope.launch(Dispatchers.IO) {
            Spotify.addTracksToPlaylist(playlistId, trackUris)
                .onSuccess {
                    Timber.d("addTracks: added ${trackUris.size} tracks to $playlistId")
                    loadPlaylist()
                }
                .onFailure { e ->
                    Timber.e(e, "addTracks: failed")
                    _mutationError.value = e.message ?: "Failed to add tracks"
                }
        }
    }

    /**
     * Moves a track from [fromIndex] to [toIndex] with optimistic local update.
     * On failure the full playlist is re-fetched from Spotify.
     */
    /** Key of this playlist's order kept on the phone (see [withLocalOrder]). */
    private val orderKey get() = "playlist_$playlistId"

    /**
     * Someone else's playlist can't be reordered on the service, so the user's own order of it is
     * kept on this phone instead, as for albums.
     */
    private fun withLocalOrder(items: List<SpotifyPlaylistTrack>): List<SpotifyPlaylistTrack> =
        if (isEditable && !otherOwner) items
        else {
            // Keep the original offsets for paging. Collapse identical neighbours only in
            // read-only lists, retaining deliberate repeats later in the playlist.
            val visible = items.filterIndexed { index, item ->
                index == 0 || item.track?.id.isNullOrBlank() || item.track?.id != items[index - 1].track?.id
            }
            if (isEditable) visible else com.metrolist.music.playback.TrackOrderStore.apply(context, orderKey, visible) { it.track?.id.orEmpty() }
        }

    fun moveTrack(fromIndex: Int, toIndex: Int) {
        if (fromIndex == toIndex) return
        if (!isEditable) {
            val items = _playlistItems.value.toMutableList()
            if (fromIndex !in items.indices || toIndex !in items.indices) return
            items.add(toIndex, items.removeAt(fromIndex))
            _playlistItems.value = items
            _tracks.value = items.mapNotNull { it.track }
            com.metrolist.music.playback.TrackOrderStore.save(context, orderKey, items.mapNotNull { it.track?.id })
            return
        }
        val currentItems = _playlistItems.value.toMutableList()
        val currentTracks = _tracks.value.toMutableList()
        if (fromIndex !in currentItems.indices || toIndex !in currentItems.indices) return

        val movedItem = currentItems[fromIndex]
        val uid = movedItem.uid
        if (uid == null) {
            Timber.w("moveTrack: uid not found at index $fromIndex, skipping API call")
            return
        }

        // Determine the uid of the item the moved item should be placed before.
        // Must be computed BEFORE the local reorder since the API operates on
        // the server-side order which hasn't changed yet.
        val beforeUid = if (fromIndex < toIndex) {
            // Moving down: place before the item originally after the target
            currentItems.getOrNull(toIndex + 1)?.uid
        } else {
            // Moving up: place before the item originally at the target
            currentItems[toIndex].uid
        }

        val movedFromList = currentItems.removeAt(fromIndex)
        currentItems.add(toIndex, movedFromList)
        val movedTrack = currentTracks.removeAt(fromIndex)
        currentTracks.add(toIndex, movedTrack)

        _playlistItems.value = currentItems
        _tracks.value = currentTracks

        viewModelScope.launch(Dispatchers.IO) {
            Spotify.moveItemsInPlaylist(playlistId, listOf(uid), beforeUid)
                .onSuccess {
                    Timber.d("moveTrack: moved item from $fromIndex to $toIndex in $playlistId")
                }
                .onFailure { e ->
                    Timber.e(e, "moveTrack: failed, re-fetching playlist")
                    loadPlaylistInternal()
                    _mutationError.value = e.message ?: "Failed to move track"
                }
        }
    }

    /**
     * Finds the uid associated with a given track in this playlist.
     */
    fun getTrackUid(trackId: String): String? =
        _playlistItems.value.firstOrNull { it.track?.id == trackId }?.uid

    companion object {
        private const val PAGE_SIZE = 100
        private const val PARALLEL_GROUP_SIZE = 5
    }
}
