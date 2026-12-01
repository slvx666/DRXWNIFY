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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
    private var online = false
    private var maxHeight = VideoClipDownloader.DEFAULT_HEIGHT

    private var loading by mutableStateOf(false)
    private var error by mutableStateOf<String?>(null)
    private var landscape by mutableStateOf(false)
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

        player = ExoPlayer.Builder(this)
            .setLoadControl(
                DefaultLoadControl.Builder()
                    .setBufferDurationsMs(MIN_BUFFER_MS, MAX_BUFFER_MS, 1_500, 3_000)
                    .build(),
            )
            // The music pauses for the clip (audio focus), and headphones pulled out pause the clip.
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(),
                true,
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
                error = e.cause?.message ?: e.errorCodeName
            }
        })

        landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        applyBars()
        open(resumeAt = 0L)

        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                VideoClipScreen(
                    player = player,
                    title = title,
                    loading = loading,
                    error = error,
                    landscape = landscape,
                    onRetry = { open(resumeAt = player.currentPosition, fresh = true) },
                    onBack = { finish() },
                    onShare = ::share,
                    onRotate = ::rotate,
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
            VideoClipDownloader.streams(id, maxHeight, fresh).onSuccess { d ->
                // Ranged pieces from googlevideo (it refuses a request without a range), and a new
                // address of the same stream when the old one is spent mid-watch.
                val http = YoutubeResumingDataSource.Factory(
                    OkHttpDataSource.Factory(VideoClipDownloader.http),
                    freshAddress = { _, old -> VideoClipDownloader.freshAddress(id, maxHeight, old) },
                )
                val sources = ProgressiveMediaSource.Factory(http)
                val merged = MergingMediaSource(
                    sources.createMediaSource(MediaItem.fromUri(d.videoUrl)),
                    sources.createMediaSource(MediaItem.fromUri(d.audioUrl)),
                )
                player.setMediaSource(merged, resumeAt)
                player.prepare()
                player.play()
            }.onFailure { error = it.message ?: it.javaClass.simpleName }
            loading = false
        }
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

    /** Lying on its side the clip takes the whole screen; upright the bars stay. */
    private fun applyBars() {
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (landscape) controller.hide(WindowInsetsCompat.Type.systemBars())
        else controller.show(WindowInsetsCompat.Type.systemBars())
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
    onShare: () -> Unit,
    onRotate: () -> Unit,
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
    // Any touch on the controls restarts their timer.
    var touched by remember { mutableIntStateOf(0) }
    LaunchedEffect(controls, isPlaying, touched) {
        if (controls && isPlaying) {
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
            factory = { context -> SurfaceView(context).also { player.setVideoSurfaceView(it) } },
            onRelease = { player.clearVideoSurfaceView(it) },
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
                    TextButton(onClick = {
                        speed = when (speed) { 1f -> 1.5f; 1.5f -> 2f; 2f -> 0.75f; else -> 1f }
                        player.setPlaybackSpeed(speed)
                        touched++
                    }) {
                        Text(if (speed % 1f == 0f) "${speed.toInt()}x" else "${speed}x", color = Color.White)
                    }
                    IconButton(onClick = { onShare(); touched++ }) {
                        Icon(painterResource(R.drawable.share), contentDescription = stringResource(R.string.video_clip_share), tint = Color.White)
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
