/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.ui.video

import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.view.SurfaceView
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.annotation.OptIn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import com.metrolist.music.R
import com.metrolist.music.playback.VideoClipDownloader
import com.metrolist.music.playback.datasource.YoutubeResumingDataSource
import com.metrolist.music.utils.makeTimeString
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The music video, watched in the app: online straight from YouTube (nothing saved first) or the
 * file the clip downloader saved. A plain player in the manner of Telegram's: tap for the controls,
 * double tap on a side for 10 s back or forward, the slider, speed, rotation, and "share" (the file
 * itself, or the YouTube link for an online clip).
 *
 * Kept light on purpose: its own small ExoPlayer, gone with the screen; the picture on a SurfaceView
 * (drawn by the display hardware, cheaper than a texture); online, picture and sound are read as two
 * streams joined on the fly, with a short buffer (a closed clip doesn't keep downloading), at the
 * height picked in the dialog; the stream lookup is shared with the downloader. Rotating doesn't
 * restart anything (the activity handles its own configuration changes).
 */
@OptIn(UnstableApi::class)
class VideoClipActivity : ComponentActivity() {
    companion object {
        private const val EXTRA_VIDEO_ID = "videoId"
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_HEIGHT = "height"
        private const val EXTRA_ONLINE = "online"

        /** [videoId] from YouTube, at up to [maxHeight], nothing saved first. */
        fun online(context: Context, videoId: String, title: String, maxHeight: Int): Intent =
            Intent(context, VideoClipActivity::class.java)
                .putExtra(EXTRA_VIDEO_ID, videoId)
                .putExtra(EXTRA_TITLE, title)
                .putExtra(EXTRA_HEIGHT, maxHeight)
                .putExtra(EXTRA_ONLINE, true)

        /** The saved file [uri] (of YouTube's [videoId], when known: its link is shared then too). */
        fun local(context: Context, uri: Uri, title: String, videoId: String? = null): Intent =
            Intent(context, VideoClipActivity::class.java)
                .setData(uri)
                .putExtra(EXTRA_VIDEO_ID, videoId)
                .putExtra(EXTRA_TITLE, title)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)

        /** Online streams: read ahead this much, no more (a long buffer only wastes data on a closed clip). */
        private const val MIN_BUFFER_MS = 15_000
        private const val MAX_BUFFER_MS = 40_000
        const val SEEK_MS = 10_000L
    }

    private lateinit var player: ExoPlayer
    private var videoId: String? = null
    private var title: String = ""
    private var online by mutableStateOf(false)
    private var maxHeight = VideoClipDownloader.DEFAULT_HEIGHT

    private var loading by mutableStateOf(false)
    private var error by mutableStateOf<String?>(null)
    private var landscape by mutableStateOf(false)
    /** The controls are up: the status bar comes and goes with them, as in Telegram. */
    private var controlsShown = true
    private var height by mutableIntStateOf(VideoClipDownloader.DEFAULT_HEIGHT)
    private var wasPlaying = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = android.graphics.Color.BLACK
        window.navigationBarColor = android.graphics.Color.BLACK
        videoId = intent.getStringExtra(EXTRA_VIDEO_ID)
        title = intent.getStringExtra(EXTRA_TITLE).orEmpty()
        online = intent.getBooleanExtra(EXTRA_ONLINE, false)
        maxHeight = intent.getIntExtra(EXTRA_HEIGHT, VideoClipDownloader.DEFAULT_HEIGHT)
        height = maxHeight
        // Back (the system swipe too) stops the clip first: a playing decoder held the closing
        // screen's surface and the return to the chat stuttered while it let go.
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = close()
        })
        lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) { VideoClipDownloader.loadSaved(this@VideoClipActivity) }

        player = ExoPlayer.Builder(this)
            .setLoadControl(
                DefaultLoadControl.Builder()
                    .setBufferDurationsMs(MIN_BUFFER_MS, MAX_BUFFER_MS, 1_500, 3_000)
                    .build(),
            )
            // No audio focus of its own: the app's music fades out for the clip and back in after it
            // (MusicService.clipOpened / clipClosed) instead of stopping dead. Headphones pulled out
            // still pause the clip.
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(),
                false,
            )
            .setHandleAudioBecomingNoisy(true)
            .setSeekBackIncrementMs(SEEK_MS)
            .setSeekForwardIncrementMs(SEEK_MS)
            .build()
        player.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                // The screen stays on while the clip plays, and only then.
                if (isPlaying) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }

            override fun onPlayerError(e: PlaybackException) {
                timber.log.Timber.w(e, "VideoClip: playback failed (%s)", if (online) videoId else intent.data)
                error = e.cause?.message ?: e.errorCodeName
            }
        })

        landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        applyBars()
        com.metrolist.music.playback.MusicService.current?.clipOpened()
        open(resumeAt = 0L)

        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                val savedMap by VideoClipDownloader.saved.collectAsState()
                val runningMap by VideoClipDownloader.running.collectAsState()
                // The file this clip has on the phone (downloaded, or the one being watched), and
                // its quality from its name ("Title [480p].mp4").
                val fileUri = (if (!online) intent.data else null) ?: videoId?.let { savedMap[it] }?.let(Uri::parse)
                val fileQuality by androidx.compose.runtime.produceState<String?>(null, fileUri) {
                    value = fileUri?.let { uri ->
                        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { qualityOf(uri) }
                    }
                }
                val id = videoId
                VideoClipScreen(
                    player = player,
                    title = title,
                    loading = loading,
                    error = error,
                    landscape = landscape,
                    onRetry = { open(resumeAt = player.currentPosition, fresh = true) },
                    onBack = ::close,
                    onRotate = ::rotate,
                    onControls = { shown ->
                        controlsShown = shown
                        applyBars()
                    },
                    menu = ClipMenu(
                        heights = if (online) VideoClipDownloader.HEIGHTS.sortedDescending() else emptyList(),
                        height = height,
                        onHeight = ::changeHeight,
                        canSave = id != null || fileUri != null,
                        saved = fileUri != null,
                        savedQuality = fileQuality,
                        saving = id?.let { runningMap[it] },
                        onSave = ::saveToPhone,
                        canSend = id != null,
                        onSend = ::sendToChats,
                        canCopy = id != null,
                        onCopy = ::copyLink,
                        canSendFile = fileUri != null,
                        onSendFile = { fileUri?.let(::sendFile) },
                    ),
                )
            }
        }
    }

    /** Starts the clip (again, after an error: from [resumeAt], with new addresses when [fresh]). */
    private fun open(resumeAt: Long, fresh: Boolean = false) {
        error = null
        val uri = intent.data
        if (!online && uri != null) {
            player.setMediaItem(MediaItem.fromUri(uri), resumeAt)
            player.prepare()
            player.play()
            return
        }
        val id = videoId ?: run { error = "no video"; return }
        loading = true
        lifecycleScope.launch {
            // Downloaded already: the file plays, nothing is fetched again.
            if (!fresh) {
                VideoClipDownloader.savedUri(this@VideoClipActivity, id)?.let { saved ->
                    online = false
                    intent.data = saved
                    intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    loading = false
                    player.setMediaItem(MediaItem.fromUri(saved), resumeAt)
                    player.prepare()
                    player.play()
                    return@launch
                }
            }
            VideoClipDownloader.streams(id, maxHeight, fresh).onSuccess { d ->
                // Ranged pieces from googlevideo (it refuses a request without a range), and a new
                // address of the same stream when the old one is spent mid-watch.
                val http = YoutubeResumingDataSource.Factory(
                    OkHttpDataSource.Factory(VideoClipDownloader.http),
                    freshAddress = { _, old, _ -> VideoClipDownloader.freshAddress(id, maxHeight, old) },
                )
                // What was watched stays in a small cache, kept by video and stream (the address
                // changes every time): opening the clip again plays from it instead of reloading.
                fun cached(url: String, part: String) = ProgressiveMediaSource.Factory(
                    VideoClipDownloader.cachedSource(http, "clip:$id:$part:${Uri.parse(url).getQueryParameter("itag") ?: maxHeight}"),
                ).createMediaSource(MediaItem.fromUri(url))
                val merged = MergingMediaSource(cached(d.videoUrl, "v"), cached(d.audioUrl, "a"))
                player.setMediaSource(merged, resumeAt)
                player.prepare()
                player.play()
            }.onFailure { error = it.message ?: it.javaClass.simpleName }
            loading = false
        }
    }

    /** Stops the clip, then closes (see the back callback). */
    private fun close() {
        player.stop()
        com.metrolist.music.playback.MusicService.current?.clipClosed()
        // The bars come back while the video is still up, so the screen under it doesn't relayout
        // for them during the closing animation.
        controlsShown = true
        if (!landscape) applyBars()
        finish()
    }

    /** Another height for the online stream, from where it is now. */
    private fun changeHeight(h: Int) {
        if (!online || h == height) return
        height = h
        maxHeight = h
        open(resumeAt = player.currentPosition)
    }

    /** The clip as a file in Movies/Drxwnify, at the height watched (progress in a notification). */
    private fun saveToPhone() {
        val id = videoId ?: return
        VideoClipDownloader.start(
            this,
            VideoClipDownloader.Candidate(id, title, "", (player.duration / 1000).toInt().takeIf { it > 0 }, "https://i.ytimg.com/vi/$id/hqdefault.jpg"),
            height,
            title.ifBlank { id },
        )
        android.widget.Toast.makeText(this, R.string.video_clip_started, android.widget.Toast.LENGTH_SHORT).show()
    }

    /** The app's own share sheet (to chats, as a link, as the file) over the screen it came from. */
    /** The clip's link to a chat: the chats open on "Forward to…", a tap on one sends it. */
    private fun sendToChats() {
        val id = videoId ?: return
        com.metrolist.music.friends.ChatHub.startForwardText(listOf(title, "https://youtu.be/$id").filter { it.isNotBlank() }.joinToString("\n"))
        runCatching {
            startActivity(
                Intent(this, com.metrolist.music.MainActivity::class.java)
                    .putExtra(com.metrolist.music.MainActivity.EXTRA_ROUTE, "chats")
                    .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            )
        }
        close()
    }

    /** The downloaded file itself, to any app. */
    private fun sendFile(uri: Uri) {
        val send = Intent(Intent.ACTION_SEND).setType(contentResolver.getType(uri) ?: "video/*")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .putExtra(Intent.EXTRA_TITLE, title)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        runCatching { startActivity(Intent.createChooser(send, getString(R.string.video_clip_send_file))) }
    }

    /** "480p" from the saved file's name ("Title [480p].mp4"), or null. */
    private fun qualityOf(uri: Uri): String? = runCatching {
        contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) Regex("\\[(\\d{3,4}p)]").find(c.getString(0).orEmpty())?.groupValues?.get(1) else null
        }
    }.getOrNull()

    private fun copyLink() {
        val id = videoId ?: return
        val clipboard = getSystemService(android.content.ClipboardManager::class.java)
        clipboard?.setPrimaryClip(android.content.ClipData.newPlainText(title, "https://youtu.be/$id"))
        android.widget.Toast.makeText(this, R.string.link_copied, android.widget.Toast.LENGTH_SHORT).show()
    }

    private fun share() {
        val uri = intent.data
        val send = if (!online && uri != null) {
            Intent(Intent.ACTION_SEND).setType(contentResolver.getType(uri) ?: "video/*")
                .putExtra(Intent.EXTRA_STREAM, uri)
                .putExtra(Intent.EXTRA_TITLE, title)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } else {
            val id = videoId ?: return
            Intent(Intent.ACTION_SEND).setType("text/plain")
                .putExtra(Intent.EXTRA_TEXT, listOf(title, "https://youtu.be/$id").filter { it.isNotBlank() }.joinToString("\n"))
        }
        runCatching { startActivity(Intent.createChooser(send, getString(R.string.video_clip_share))) }
    }

    /** Landscape and back: the sensor decides again after going back to portrait. */
    private fun rotate() {
        requestedOrientation = if (landscape) {
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        } else {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        landscape = newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE
        applyBars()
    }

    /**
     * Lying on its side the clip takes the whole screen; upright the bars come and go with the
     * controls (hidden controls, nothing over the picture).
     */
    private fun applyBars() {
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (landscape || !controlsShown) controller.hide(WindowInsetsCompat.Type.systemBars())
        else controller.show(WindowInsetsCompat.Type.systemBars())
    }

    override fun onPause() {
        super.onPause()
        if (isFinishing) player.stop()
    }

    override fun onStop() {
        super.onStop()
        wasPlaying = player.isPlaying
        player.pause()
    }

    override fun onStart() {
        super.onStart()
        if (wasPlaying) player.play()
        wasPlaying = false
    }

    override fun onDestroy() {
        // Closed some other way than back (the system took it away): the music still comes back.
        com.metrolist.music.playback.MusicService.current?.clipClosed()
        player.release()
        super.onDestroy()
    }
}

@Composable
private fun VideoClipScreen(
    player: ExoPlayer,
    title: String,
    loading: Boolean,
    error: String?,
    landscape: Boolean,
    onRetry: () -> Unit,
    onBack: () -> Unit,
    onRotate: () -> Unit,
    onControls: (Boolean) -> Unit,
    menu: ClipMenu,
) {
    var isPlaying by remember { mutableStateOf(player.isPlaying) }
    var buffering by remember { mutableStateOf(false) }
    var ended by remember { mutableStateOf(false) }
    var duration by remember { mutableLongStateOf(0L) }
    var aspect by remember { mutableFloatStateOf(16f / 9f) }
    var speed by remember { mutableFloatStateOf(1f) }
    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(playing: Boolean) { isPlaying = playing }

            override fun onPlaybackStateChanged(state: Int) {
                buffering = state == Player.STATE_BUFFERING
                ended = state == Player.STATE_ENDED
                if (player.duration != C.TIME_UNSET) duration = player.duration
            }

            override fun onVideoSizeChanged(size: VideoSize) {
                if (size.width > 0 && size.height > 0) aspect = size.width * size.pixelWidthHeightRatio / size.height
            }
        }
        player.addListener(listener)
        onDispose { player.removeListener(listener) }
    }

    var controls by remember { mutableStateOf(true) }
    LaunchedEffect(controls) { onControls(controls) }
    var menuOpen by remember { mutableStateOf(false) }
    // Any touch on the controls restarts their timer.
    var touched by remember { mutableIntStateOf(0) }
    LaunchedEffect(controls, isPlaying, touched, menuOpen) {
        if (controls && isPlaying && !menuOpen) {
            delay(3_000)
            controls = false
        }
    }

    // The position is only read while it is on screen (no redraws under hidden controls).
    var position by remember { mutableLongStateOf(0L) }
    var dragging by remember { mutableStateOf<Float?>(null) }
    LaunchedEffect(controls) {
        while (controls) {
            position = player.currentPosition
            if (player.duration != C.TIME_UNSET) duration = player.duration
            delay(250)
        }
    }

    // "−10 s" / "+10 s" for a moment after a double tap, on that side.
    var seekHint by remember { mutableStateOf<Pair<Boolean, Int>?>(null) }
    LaunchedEffect(seekHint) {
        if (seekHint != null) {
            delay(700)
            seekHint = null
        }
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .pointerInput(Unit) {
                detectTapGestures(
                    onTap = { controls = !controls; touched++ },
                    onDoubleTap = { at ->
                        val third = size.width / 3f
                        when {
                            at.x < third -> {
                                player.seekBack()
                                seekHint = false to ((seekHint?.takeIf { !it.first }?.second ?: 0) + 10)
                            }
                            at.x > third * 2 -> {
                                player.seekForward()
                                seekHint = true to ((seekHint?.takeIf { it.first }?.second ?: 0) + 10)
                            }
                            else -> if (player.isPlaying) player.pause() else player.play()
                        }
                        position = player.currentPosition
                        touched++
                    },
                )
            },
    ) {
        AndroidView(
            // No clearing on release: the player lets the surface go when it is released (clearing
            // it here waited on the decoder, on the main thread, as the screen closed).
            factory = { context -> SurfaceView(context).also { player.setVideoSurfaceView(it) } },
            modifier = Modifier.align(Alignment.Center).aspectRatio(aspect, matchHeightConstraintsFirst = aspect < maxWidth / maxHeight),
        )

        if ((buffering || loading) && error == null) {
            CircularProgressIndicator(color = Color.White, modifier = Modifier.align(Alignment.Center).size(48.dp))
        }

        seekHint?.let { (forward, seconds) ->
            Text(
                if (forward) "+$seconds s" else "−$seconds s",
                color = Color.White,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .align(if (forward) Alignment.CenterEnd else Alignment.CenterStart)
                    .padding(horizontal = 48.dp)
                    .background(Color.Black.copy(alpha = 0.5f), RoundedCornerShape(16.dp))
                    .padding(horizontal = 14.dp, vertical = 8.dp),
            )
        }

        if (error != null) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier.align(Alignment.Center).padding(32.dp),
            ) {
                Text(
                    stringResource(R.string.video_clip_play_failed, error.take(160)),
                    color = Color.White,
                    textAlign = TextAlign.Center,
                )
                TextButton(onClick = onRetry) { Text(stringResource(R.string.video_clip_retry)) }
            }
        }

        AnimatedVisibility(visible = controls, enter = fadeIn(), exit = fadeOut(), modifier = Modifier.fillMaxSize()) {
            Box(Modifier.fillMaxSize()) {
                // Top: back, the title, speed, share, rotate.
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .fillMaxWidth()
                        .background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.7f), Color.Transparent)))
                        .safeDrawingPadding()
                        .padding(horizontal = 4.dp, vertical = 4.dp),
                ) {
                    IconButton(onClick = onBack) {
                        Icon(painterResource(R.drawable.arrow_back), contentDescription = null, tint = Color.White)
                    }
                    Text(
                        title,
                        color = Color.White,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    // Settings, as in Telegram's player: a small menu by the button.
                    Box {
                        IconButton(onClick = { menuOpen = true; touched++ }) {
                            Icon(painterResource(R.drawable.settings), contentDescription = stringResource(R.string.video_clip_settings), tint = Color.White)
                        }
                        ClipSettingsMenu(
                            expanded = menuOpen,
                            onDismiss = { menuOpen = false; touched++ },
                            speed = speed,
                            onSpeed = { speed = it; player.setPlaybackSpeed(it) },
                            menu = menu,
                        )
                    }
                    IconButton(onClick = { onRotate(); touched++ }) {
                        Icon(painterResource(R.drawable.fullscreen), contentDescription = stringResource(R.string.video_clip_rotate), tint = Color.White)
                    }
                }

                // Middle: play / pause / replay.
                if (!buffering && !loading && error == null) {
                    IconButton(
                        onClick = {
                            when {
                                ended -> { player.seekTo(0); player.play() }
                                player.isPlaying -> player.pause()
                                else -> player.play()
                            }
                            touched++
                        },
                        modifier = Modifier
                            .align(Alignment.Center)
                            .size(72.dp)
                            .background(Color.Black.copy(alpha = 0.45f), CircleShape),
                    ) {
                        Icon(
                            painterResource(
                                when {
                                    ended -> R.drawable.replay
                                    isPlaying -> R.drawable.pause
                                    else -> R.drawable.play
                                },
                            ),
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(40.dp),
                        )
                    }
                }

                // Bottom: the time and the slider.
                Column(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.7f))))
                        .safeDrawingPadding()
                        .padding(horizontal = if (landscape) 24.dp else 16.dp, vertical = 8.dp),
                ) {
                    val shown = dragging?.let { (it * duration).toLong() } ?: position
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(makeTimeString(shown), color = Color.White, style = MaterialTheme.typography.labelMedium)
                        Spacer(Modifier.weight(1f))
                        Text(makeTimeString(duration), color = Color.White.copy(alpha = 0.7f), style = MaterialTheme.typography.labelMedium)
                    }
                    Slider(
                        value = if (duration > 0) (dragging ?: (position.toFloat() / duration)).coerceIn(0f, 1f) else 0f,
                        onValueChange = { dragging = it; touched++ },
                        onValueChangeFinished = {
                            dragging?.let { f ->
                                val to = (f * duration).toLong()
                                player.seekTo(to)
                                position = to
                            }
                            dragging = null
                        },
                        enabled = duration > 0,
                        colors = SliderDefaults.colors(
                            thumbColor = Color.White,
                            activeTrackColor = Color.White,
                            inactiveTrackColor = Color.White.copy(alpha = 0.3f),
                        ),
                    )
                }
            }
        }
    }
}


/** What the settings menu offers and does (the activity's side of it). */
private class ClipMenu(
    /** Online heights to pick from (empty for a saved file). */
    val heights: List<Int>,
    val height: Int,
    val onHeight: (Int) -> Unit,
    val canSave: Boolean,
    val saved: Boolean,
    /** The downloaded file's quality ("480p"), shown by "Downloaded". */
    val savedQuality: String?,
    /** Being downloaded: its share done (0..1), below 0 while it is still starting; null when not. */
    val saving: Float?,
    val onSave: () -> Unit,
    val canSend: Boolean,
    val onSend: () -> Unit,
    val canCopy: Boolean,
    val onCopy: () -> Unit,
    val canSendFile: Boolean,
    val onSendFile: () -> Unit,
)

private val SPEEDS = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f)

private fun speedLabel(v: Float) = if (v % 1f == 0f) "${v.toInt()}x" else "${v}x"

/**
 * The player's settings, as in Telegram: speed and quality open their own list in the same small
 * menu (with a way back), then save, send, copy the link and share elsewhere.
 */
@Composable
private fun ClipSettingsMenu(
    expanded: Boolean,
    onDismiss: () -> Unit,
    speed: Float,
    onSpeed: (Float) -> Unit,
    menu: ClipMenu,
) {
    // 0 the main list, 1 speeds, 2 heights.
    var page by remember { mutableIntStateOf(0) }
    LaunchedEffect(expanded) { if (!expanded) page = 0 }
    val dim = Color.White.copy(alpha = 0.6f)
    androidx.compose.material3.DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(14.dp),
        containerColor = Color(0xF2202020),
    ) {
        @Composable
        fun Item(text: String, icon: Int?, trailing: String? = null, checked: Boolean = false, onClick: () -> Unit) {
            androidx.compose.material3.DropdownMenuItem(
                text = { Text(text, color = Color.White) },
                leadingIcon = if (icon != null) {
                    { Icon(painterResource(icon), null, tint = Color.White, modifier = Modifier.size(22.dp)) }
                } else null,
                trailingIcon = if (checked || trailing != null) {
                    {
                        if (checked) Icon(painterResource(R.drawable.check), null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
                        else Text(trailing.orEmpty(), color = dim, style = MaterialTheme.typography.labelLarge)
                    }
                } else null,
                onClick = onClick,
            )
        }
        when (page) {
            1 -> {
                Item(stringResource(R.string.video_clip_speed), R.drawable.arrow_back) { page = 0 }
                androidx.compose.material3.HorizontalDivider(color = Color.White.copy(alpha = 0.12f))
                SPEEDS.forEach { v ->
                    Item(if (v == 1f) stringResource(R.string.video_clip_speed_normal) else speedLabel(v), null, checked = v == speed) {
                        onSpeed(v)
                        onDismiss()
                    }
                }
            }
            2 -> {
                Item(stringResource(R.string.video_clip_quality), R.drawable.arrow_back) { page = 0 }
                androidx.compose.material3.HorizontalDivider(color = Color.White.copy(alpha = 0.12f))
                menu.heights.forEach { h ->
                    Item("${h}p", null, checked = h == menu.height) {
                        menu.onHeight(h)
                        onDismiss()
                    }
                }
            }
            else -> {
                Item(stringResource(R.string.video_clip_speed), R.drawable.speed, trailing = speedLabel(speed)) { page = 1 }
                if (menu.heights.isNotEmpty()) {
                    Item(stringResource(R.string.video_clip_quality), R.drawable.tune, trailing = "${menu.height}p") { page = 2 }
                }
                if (menu.canSave || menu.canSend || menu.canCopy) {
                    androidx.compose.material3.HorizontalDivider(color = Color.White.copy(alpha = 0.12f))
                }
                if (menu.canSave) {
                    val saving = menu.saving
                    when {
                        saving != null -> {
                            Item(
                                stringResource(R.string.video_clip_saving),
                                R.drawable.download,
                                trailing = if (saving >= 0f) "${(saving * 100).toInt()}%" else null,
                            ) {}
                            // A thin bar right under "Download", as in Telegram.
                            val bar = Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 6.dp).height(3.dp).clip(RoundedCornerShape(2.dp))
                            if (saving >= 0f) {
                                androidx.compose.material3.LinearProgressIndicator(
                                    progress = { saving.coerceIn(0f, 1f) },
                                    modifier = bar,
                                    color = Color.White,
                                    trackColor = Color.White.copy(alpha = 0.2f),
                                    drawStopIndicator = {},
                                )
                            } else {
                                androidx.compose.material3.LinearProgressIndicator(
                                    modifier = bar,
                                    color = Color.White,
                                    trackColor = Color.White.copy(alpha = 0.2f),
                                )
                            }
                        }
                        // "Downloaded ✓" with the file's quality beside it, so it's clear what is watched and sent.
                        menu.saved -> androidx.compose.material3.DropdownMenuItem(
                            text = {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(stringResource(R.string.video_clip_saved_already), color = Color.White)
                                    Icon(
                                        painterResource(R.drawable.check),
                                        null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.padding(start = 6.dp).size(18.dp),
                                    )
                                }
                            },
                            leadingIcon = { Icon(painterResource(R.drawable.download), null, tint = Color.White, modifier = Modifier.size(22.dp)) },
                            trailingIcon = if (menu.savedQuality != null) {
                                {
                                    Text(
                                        menu.savedQuality,
                                        color = Color.White.copy(alpha = 0.85f),
                                        style = MaterialTheme.typography.labelMedium,
                                        modifier = Modifier
                                            .background(Color.White.copy(alpha = 0.12f), RoundedCornerShape(6.dp))
                                            .padding(horizontal = 6.dp, vertical = 2.dp),
                                    )
                                }
                            } else null,
                            onClick = onDismiss,
                        )
                        // The menu stays open: the bar under the item shows the download.
                        else -> Item(stringResource(R.string.video_clip_save), R.drawable.download) { menu.onSave() }
                    }
                }
                if (menu.canSend) Item(stringResource(R.string.video_clip_send), R.drawable.chat_bubble) { onDismiss(); menu.onSend() }
                if (menu.canCopy) Item(stringResource(R.string.copy_link), R.drawable.link) { menu.onCopy(); onDismiss() }
                if (menu.canSendFile) Item(stringResource(R.string.video_clip_send_file), R.drawable.share) { onDismiss(); menu.onSendFile() }
            }
        }
    }
}
