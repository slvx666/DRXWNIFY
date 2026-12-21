/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 *
 * Performance optimized MiniPlayer - prevents unnecessary recomposition
 */

package com.metrolist.music.ui.player

import android.content.res.Configuration
import androidx.compose.foundation.Image
import com.metrolist.music.ui.theme.AppThemePreset
import com.metrolist.music.ui.theme.LocalAppThemePreset
import com.metrolist.music.ui.theme.SatanicThemeConfig
import com.metrolist.music.ui.theme.tui
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableLongState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import kotlinx.coroutines.flow.map
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.net.toUri
import androidx.media3.common.Player
import androidx.media3.exoplayer.offline.Download
import androidx.media3.exoplayer.offline.DownloadRequest
import androidx.media3.exoplayer.offline.DownloadService
import coil3.compose.AsyncImage
import com.metrolist.music.LocalDatabase
import com.metrolist.music.LocalDownloadUtil
import com.metrolist.music.LocalListenTogetherManager
import com.metrolist.music.LocalPlayerConnection
import com.metrolist.music.R
import com.metrolist.music.constants.CropAlbumArtKey
import com.metrolist.music.constants.DarkModeKey
import com.metrolist.music.constants.MiniPlayerHeight
import com.metrolist.music.constants.PureBlackMiniPlayerKey
import com.metrolist.music.constants.SwipeSensitivityKey
import com.metrolist.music.constants.SwipeThumbnailKey
import com.metrolist.music.constants.ThumbnailCornerRadius
import com.metrolist.music.constants.UseNewMiniPlayerDesignKey
import com.metrolist.music.db.entities.ArtistEntity
import com.metrolist.music.listentogether.ListenTogetherManager
import com.metrolist.music.models.MediaMetadata
import com.metrolist.music.playback.CastConnectionHandler
import com.metrolist.music.playback.ExoDownloadService
import com.metrolist.music.playback.PlayerConnection
import com.metrolist.music.ui.screens.settings.DarkMode
import com.metrolist.music.ui.utils.resize
import com.metrolist.music.utils.rememberEnumPreference
import com.metrolist.music.utils.rememberPreference
import kotlinx.coroutines.launch
import kotlin.math.absoluteValue
import kotlin.math.roundToInt
import com.metrolist.music.ui.component.Icon as MIcon
import androidx.compose.ui.draw.blur
import com.metrolist.music.constants.MiniPlayerBackgroundStyle
import com.metrolist.music.constants.MiniPlayerBackgroundStyleKey
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalContext
import androidx.palette.graphics.Palette
import coil3.imageLoader
import coil3.request.ImageRequest
import coil3.request.allowHardware
import coil3.toBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.metrolist.music.ui.theme.PlayerColorExtractor
import com.metrolist.music.ui.component.LocalMenuState
import com.metrolist.music.ui.menu.AddToPlaylistDialog
import com.metrolist.music.ui.theme.isDarkScheme

/**
 * Stable wrapper for progress state - reads values only during draw phase
 * This prevents recomposition when position/duration change
 */
@Stable
class ProgressState(
    private val positionState: MutableLongState,
    private val durationState: MutableLongState,
) {
    val progress: Float
        get() {
            val duration = durationState.longValue
            return if (duration > 0) (positionState.longValue.toFloat() / duration).coerceIn(0f, 1f) else 0f
        }
}

@Composable
fun MiniPlayer(
    positionState: MutableLongState,
    durationState: MutableLongState,
    modifier: Modifier = Modifier,
) {
    val useNewMiniPlayerDesign by rememberPreference(UseNewMiniPlayerDesignKey, true)

    // Create stable progress state - doesn't cause recomposition on position changes
    val progressState = remember { ProgressState(positionState, durationState) }

    if (useNewMiniPlayerDesign) {
        NewMiniPlayer(
            progressState = progressState,
            modifier = modifier,
        )
    } else {
        Box(modifier = modifier.fillMaxWidth()) {
            LegacyMiniPlayer(
                progressState = progressState,
                modifier = Modifier.align(Alignment.Center),
            )
        }
    }
}

// ============================================================================
// NEW MINI PLAYER DESIGN
// ============================================================================

@Composable
private fun NewMiniPlayer(
    progressState: ProgressState,
    modifier: Modifier = Modifier,
) {
    val playerConnection = LocalPlayerConnection.current ?: return
    val menuState = LocalMenuState.current

    // Theme settings - these rarely change
    val miniPlayerBackground by rememberEnumPreference(
        MiniPlayerBackgroundStyleKey,
        defaultValue = MiniPlayerBackgroundStyle.DEFAULT,
    )
    val context = LocalContext.current
    var gradientColors by remember { mutableStateOf<List<Color>>(emptyList()) }
    // Whether the current cover art is bright enough that white icons would be hard to read.
    // Computed from the dominant Palette swatch when the track changes.
    var coverIsLight by remember { mutableStateOf(false) }
    val isSystemInDarkTheme = isSystemInDarkTheme()
    val darkTheme by rememberEnumPreference(DarkModeKey, defaultValue = DarkMode.AUTO)
    val useDarkTheme =
        remember(darkTheme, isSystemInDarkTheme) {
            if (darkTheme == DarkMode.AUTO) isSystemInDarkTheme else darkTheme == DarkMode.ON
        } && !com.metrolist.music.ui.theme.SatanicThemeConfig.dusk // Satanic dusk draws light

    // Player states - only collect what's needed at this level
    val playbackState by playerConnection.playbackState.collectAsState()
    val mediaMetadata by playerConnection.mediaMetadata.collectAsState()
    val canSkipNext by playerConnection.canSkipNext.collectAsState()
    val canSkipPrevious by playerConnection.canSkipPrevious.collectAsState()

    // Cast state - safely access castConnectionHandler to prevent crashes during service lifecycle changes
    val castHandler =
        remember(playerConnection) {
            try {
                playerConnection.service.castConnectionHandler
            } catch (e: Exception) {
                null
            }
        }
    val isCasting by castHandler?.isCasting?.collectAsState() ?: remember { mutableStateOf(false) }

    // Swipe settings
    val swipeSensitivity by rememberPreference(SwipeSensitivityKey, 0.73f)
    val swipeThumbnailPref by rememberPreference(SwipeThumbnailKey, true)

    // Disable swipe for Listen Together guests
    val listenTogetherManager = LocalListenTogetherManager.current
    val isListenTogetherGuest = listenTogetherManager?.let { it.isInRoom && !it.isHost } ?: false
    val swipeThumbnail = swipeThumbnailPref && !isListenTogetherGuest

    val layoutDirection = LocalLayoutDirection.current
    val coroutineScope = rememberCoroutineScope()

    val windowInfo = LocalWindowInfo.current
    val configuration = LocalConfiguration.current
    val density = LocalDensity.current
    val isTabletLandscape =
        remember(windowInfo.containerSize.width, configuration.orientation) {
            (windowInfo.containerSize.width / density.density) >= 600f && configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        }

    // Swipe animation state
    val offsetXAnimatable = remember { Animatable(0f) }
    var dragStartTime by remember { mutableLongStateOf(0L) }
    var totalDragDistance by remember { mutableFloatStateOf(0f) }

    val animationSpec =
        remember {
            spring<Float>(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessLow)
        }

    val autoSwipeThreshold =
        remember(swipeSensitivity) {
            (600 / (1f + kotlin.math.exp(-(-11.44748 * swipeSensitivity + 9.04945)))).roundToInt()
        }

    LaunchedEffect(mediaMetadata?.id, miniPlayerBackground) {
        gradientColors = emptyList()
        coverIsLight = false
        val url = mediaMetadata?.thumbnailUrl
        if (url != null) {
            withContext(Dispatchers.IO) {
                val request = ImageRequest.Builder(context)
                    .data(url)
                    .size(100, 100)
                    .allowHardware(false)
                    .build()
                val result = runCatching { context.imageLoader.execute(request) }.getOrNull()
                val bitmap = result?.image?.toBitmap()
                if (bitmap != null) {
                    val palette = withContext(Dispatchers.Default) {
                        Palette.from(bitmap)
                            .maximumColorCount(8)
                            .resizeBitmapArea(100 * 100)
                            .generate()
                    }
                    val dominantRgb = palette.getDominantColor(0xFF000000.toInt())
                    val luminance = Color(dominantRgb).luminance()
                    val extracted = if (miniPlayerBackground == MiniPlayerBackgroundStyle.GRADIENT) {
                        PlayerColorExtractor.extractGradientColors(
                            palette = palette,
                            fallbackColor = 0xFF000000.toInt(),
                        )
                    } else {
                        emptyList()
                    }
                    withContext(Dispatchers.Main) {
                        gradientColors = extracted
                        // Threshold tuned so genuinely bright covers (white/yellow/pastel) flip
                        // the icon to black, while mid-tones keep the default white.
                        coverIsLight = luminance > 0.55f
                    }
                }
            }
        }
    }

    val currentPreset = LocalAppThemePreset.current
    val isSatanic = currentPreset == AppThemePreset.SATANIC
    val isGothic = currentPreset == AppThemePreset.GOTHIC
    val isCustomThemeMini = isSatanic || isGothic
    val isDark = MaterialTheme.colorScheme.isDarkScheme()

    // Memoize colors
    val backgroundColor = when {
        isSatanic -> SatanicThemeConfig.getSurface(isDark)
        isGothic -> com.metrolist.music.ui.theme.GothicThemeConfig.getSurface(isDark)
        miniPlayerBackground == MiniPlayerBackgroundStyle.DEFAULT    -> MaterialTheme.colorScheme.surfaceContainer
        miniPlayerBackground == MiniPlayerBackgroundStyle.TRANSPARENT -> Color.Black.copy(alpha = 0.25f)
        miniPlayerBackground == MiniPlayerBackgroundStyle.BLUR       -> MaterialTheme.colorScheme.surfaceContainer
        miniPlayerBackground == MiniPlayerBackgroundStyle.GRADIENT   -> MaterialTheme.colorScheme.surfaceContainer
        miniPlayerBackground == MiniPlayerBackgroundStyle.PURE_BLACK -> Color.Black
        else -> MaterialTheme.colorScheme.surfaceContainer
    }
    val forceLightColors = !isCustomThemeMini && !useDarkTheme && (miniPlayerBackground == MiniPlayerBackgroundStyle.PURE_BLACK ||
            miniPlayerBackground == MiniPlayerBackgroundStyle.BLUR ||
            miniPlayerBackground == MiniPlayerBackgroundStyle.GRADIENT)

    val primaryColor = when {
        isSatanic -> SatanicThemeConfig.getPrimaryText(isDark)
        isGothic -> com.metrolist.music.ui.theme.GothicThemeConfig.getPrimaryText(isDark)
        forceLightColors -> Color.White
        else -> MaterialTheme.colorScheme.primary
    }
    val outlineColor = when {
        isSatanic -> SatanicThemeConfig.getBorder(isDark)
        isGothic -> com.metrolist.music.ui.theme.GothicThemeConfig.getBorder(isDark)
        forceLightColors -> Color.White
        else -> MaterialTheme.colorScheme.outline
    }
    val onSurfaceColor = when {
        isSatanic -> SatanicThemeConfig.getPrimaryText(isDark)
        isGothic -> com.metrolist.music.ui.theme.GothicThemeConfig.getPrimaryText(isDark)
        forceLightColors -> Color.White
        else -> MaterialTheme.colorScheme.onSurface
    }
    val errorColor = when {
        isSatanic -> SatanicThemeConfig.getAccent(isDark)
        isGothic -> com.metrolist.music.ui.theme.GothicThemeConfig.getAccent(isDark)
        forceLightColors -> Color(0xFFFF6B6B)
        else -> MaterialTheme.colorScheme.error
    }

    Box(
        modifier =
            modifier
                .fillMaxWidth()
                .height(MiniPlayerHeight)
                .windowInsetsPadding(WindowInsets.systemBars.only(WindowInsetsSides.Horizontal))
                .padding(horizontal = 12.dp)
                .let { baseModifier ->
                    if (swipeThumbnail) {
                        baseModifier.pointerInput(Unit) {
                            detectHorizontalDragGestures(
                                onDragStart = {
                                    dragStartTime = System.currentTimeMillis()
                                    totalDragDistance = 0f
                                },
                                onDragCancel = {
                                    coroutineScope.launch {
                                        offsetXAnimatable.animateTo(0f, animationSpec)
                                    }
                                },
                                onHorizontalDrag = { _, dragAmount ->
                                    val adjustedDragAmount =
                                        if (layoutDirection == LayoutDirection.Rtl) -dragAmount else dragAmount
                                    val canSkipPrevious = playerConnection.player.previousMediaItemIndex != -1
                                    val canSkipNext = playerConnection.player.nextMediaItemIndex != -1
                                    val tryingToSwipeRight = adjustedDragAmount > 0
                                    val tryingToSwipeLeft = adjustedDragAmount < 0
                                    val allowLeft = tryingToSwipeLeft && canSkipNext
                                    val allowRight = tryingToSwipeRight && canSkipPrevious

                                    val canReturnToCenter =
                                        (tryingToSwipeRight && !canSkipPrevious && offsetXAnimatable.value < 0) ||
                                            (tryingToSwipeLeft && !canSkipNext && offsetXAnimatable.value > 0)

                                    if (allowLeft || allowRight || canReturnToCenter) {
                                        totalDragDistance += kotlin.math.abs(adjustedDragAmount)
                                        coroutineScope.launch {
                                            offsetXAnimatable.snapTo(offsetXAnimatable.value + adjustedDragAmount)
                                        }
                                    }
                                },
                                onDragEnd = {
                                    val dragDuration = System.currentTimeMillis() - dragStartTime
                                    val velocity = if (dragDuration > 0) totalDragDistance / dragDuration else 0f
                                    val currentOffset = offsetXAnimatable.value
                                    val minDistanceThreshold = 50f
                                    val velocityThreshold = (swipeSensitivity * -8.25f) + 8.5f

                                    val shouldChangeSong =
                                        (kotlin.math.abs(currentOffset) > minDistanceThreshold && velocity > velocityThreshold) ||
                                            (kotlin.math.abs(currentOffset) > autoSwipeThreshold)

                                    if (shouldChangeSong) {
                                        if (currentOffset > 0 && canSkipPrevious) {
                                            playerConnection.player.seekToPreviousMediaItem()
                                        } else if (currentOffset <= 0 && canSkipNext) {
                                            playerConnection.player.seekToNext()
                                        }
                                    }
                                    coroutineScope.launch {
                                        offsetXAnimatable.animateTo(0f, animationSpec)
                                    }
                                },
                            )
                        }
                    } else {
                        baseModifier
                    }
                },
    ) {
        val miniPlayerShape = RoundedCornerShape(32.dp)
        val satanicBorder = if (isDark) SatanicThemeConfig.Border else SatanicThemeConfig.LightBorder
        val satanicBg = if (isDark) SatanicThemeConfig.Surface else SatanicThemeConfig.LightSurface

        Box(
            modifier =
                Modifier
                    .then(if (isTabletLandscape) Modifier.width(500.dp).align(Alignment.Center) else Modifier.fillMaxWidth())
                    .height(64.dp)
                    .offset { IntOffset(offsetXAnimatable.value.roundToInt(), 0) }
                    .clip(miniPlayerShape)
                    .background(color = if (isSatanic) satanicBg else backgroundColor)
                    .border(
                        width = 1.dp,
                        color = if (isSatanic) satanicBorder else outlineColor.copy(alpha = 0.3f),
                        shape = miniPlayerShape,
                    )
                    .then(
                        if (isSatanic) {
                            Modifier.drawWithContent {
                                drawContent()
                                val inset = 3.dp.toPx()
                                val innerW = size.width - inset * 2
                                val innerH = size.height - inset * 2
                                val innerR = (size.height / 2) - inset
                                drawRoundRect(
                                    color = satanicBorder.copy(alpha = 0.40f),
                                    topLeft = Offset(inset, inset),
                                    size = Size(innerW, innerH),
                                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(innerR, innerR),
                                    style = Stroke(width = 0.8.dp.toPx()),
                                )
                            }
                        } else {
                            Modifier
                        },
                    ),
        ) {
            when (miniPlayerBackground) {
                    MiniPlayerBackgroundStyle.BLUR -> {
                        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                            mediaMetadata?.thumbnailUrl?.let { url ->
                                AsyncImage(
                                    model = url,
                                    contentDescription = null,
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .blur(60.dp),
                                )
                                Box(
                                    Modifier
                                        .fillMaxSize()
                                        .background(Color.Black.copy(alpha = 0.45f)),
                                )
                            }
                        }
                    }
                    MiniPlayerBackgroundStyle.GRADIENT -> {
                        val colors = if (gradientColors.isNotEmpty()) gradientColors
                        else listOf(
                            MaterialTheme.colorScheme.surfaceContainer,
                            MaterialTheme.colorScheme.surfaceContainer,
                        )
                        Box(
                            Modifier
                                .fillMaxSize()
                                .background(
                                    Brush.horizontalGradient(colors)
                                )
                                .background(Color.Black.copy(alpha = 0.15f)),
                        )
                    }
                    else -> {}
                }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxSize().padding(horizontal = 8.dp, vertical = 8.dp),
            ) {
                // Play button with progress - isolated composable
                NewMiniPlayerPlayButton(
                    progressState = progressState,
                    playbackState = playbackState,
                    isCasting = isCasting,
                    castHandler = castHandler,
                    playerConnection = playerConnection,
                    mediaMetadata = mediaMetadata,
                    primaryColor = primaryColor,
                    outlineColor = outlineColor,
                    listenTogetherManager = listenTogetherManager,
                    coverIsLight = coverIsLight,
                )

                Spacer(modifier = Modifier.width(16.dp))

                // Song info - isolated composable
                NewMiniPlayerSongInfo(
                    mediaMetadata = mediaMetadata,
                    onSurfaceColor = onSurfaceColor,
                    errorColor = errorColor,
                    modifier = Modifier.weight(1f),
                )

                Spacer(modifier = Modifier.width(12.dp))

                // Cast indicator
                if (isCasting) {
                    Icon(
                        painter = painterResource(R.drawable.cast_connected),
                        contentDescription = "Casting",
                        tint = primaryColor,
                        modifier = Modifier.size(20.dp),
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                }

// Subscribe button - isolated composable
                mediaMetadata?.artists?.firstOrNull()?.id?.let { artistId ->
                    SubscribeButton(
                        artistId = artistId,
                        metadata = mediaMetadata!!,
                        primaryColor = primaryColor,
                        outlineColor = outlineColor,
                        onSurfaceColor = onSurfaceColor,
                    )
                }

                Spacer(modifier = Modifier.width(8.dp))

// Download button - isolated composable (replaces the old add-to-playlist "+")
                mediaMetadata?.let { metadata ->
                    DownloadButton(
                        mediaMetadata = metadata,
                        primaryColor = primaryColor,
                        outlineColor = outlineColor,
                        onSurfaceColor = onSurfaceColor,
                    )
                }

                Spacer(modifier = Modifier.width(8.dp))

// Favorite button - isolated composable
                mediaMetadata?.let { FavoriteButton(
                    songId = it.id,
                    errorColor = errorColor,
                    outlineColor = outlineColor,
                    onSurfaceColor = onSurfaceColor,
                )
                }
            }
        }
    }
}

/**
 * Play button with circular progress indicator
 * Uses drawWithContent to update progress without recomposition
 */
@Composable
private fun NewMiniPlayerPlayButton(
    progressState: ProgressState,
    playbackState: Int,
    isCasting: Boolean,
    castHandler: CastConnectionHandler?,
    playerConnection: PlayerConnection,
    mediaMetadata: MediaMetadata?,
    primaryColor: Color,
    outlineColor: Color,
    listenTogetherManager: ListenTogetherManager?,
    coverIsLight: Boolean,
) {
    val isPlaying by playerConnection.isPlaying.collectAsState()
    val castIsPlaying by castHandler?.castIsPlaying?.collectAsState() ?: remember { mutableStateOf(false) }
    val effectiveIsPlaying = if (isCasting) castIsPlaying else isPlaying
    val isListenTogetherGuest = listenTogetherManager?.let { it.isInRoom && !it.isHost } ?: false
    val isMuted by playerConnection.isMuted.collectAsState()

    val currentPresetPlay = LocalAppThemePreset.current
    val isSatanic = currentPresetPlay == AppThemePreset.SATANIC
    val isGothic = currentPresetPlay == AppThemePreset.GOTHIC
    val isDark = MaterialTheme.colorScheme.isDarkScheme()
    val trackColor = when {
        isSatanic -> SatanicThemeConfig.getBorder(isDark).copy(alpha = 0.5f)
        isGothic -> com.metrolist.music.ui.theme.GothicThemeConfig.getBorder(isDark).copy(alpha = 0.5f)
        else -> outlineColor.copy(alpha = 0.2f)
    }
    val strokeWidth = if (isSatanic || isGothic) 2.dp else 3.dp
    val activeProgressColor = when {
        isSatanic -> SatanicThemeConfig.getAccent(isDark)
        isGothic -> com.metrolist.music.ui.theme.GothicThemeConfig.getAccent(isDark)
        else -> primaryColor
    }

    Box(
        contentAlignment = Alignment.Center,
        modifier =
            Modifier
                .size(48.dp)
                .drawWithContent {
                    drawContent()
                    // Draw progress arc - this reads progressState.progress during draw phase only
                    val progress = progressState.progress
                    val stroke = Stroke(width = strokeWidth.toPx(), cap = StrokeCap.Round)
                    val startAngle = -90f
                    val sweepAngle = 360f * progress
                    val diameter = size.minDimension
                    val topLeft = Offset((size.width - diameter) / 2, (size.height - diameter) / 2)

                    // Draw track
                    drawArc(
                        color = trackColor,
                        startAngle = 0f,
                        sweepAngle = 360f,
                        useCenter = false,
                        topLeft = topLeft,
                        size = Size(diameter, diameter),
                        style = stroke,
                    )
                    // Draw progress
                    drawArc(
                        color = activeProgressColor,
                        startAngle = startAngle,
                        sweepAngle = sweepAngle,
                        useCenter = false,
                        topLeft = topLeft,
                        size = Size(diameter, diameter),
                        style = stroke,
                    )
                },
    ) {
        // Thumbnail with play/pause overlay
        Box(
            contentAlignment = Alignment.Center,
            modifier =
                Modifier
                    .size(40.dp)
                    .clip(CircleShape.tui())
                    .border(1.dp, if (isSatanic) SatanicThemeConfig.getBorder(isDark) else outlineColor.copy(alpha = 0.3f), CircleShape.tui())
                    .clickable {
                        if (isListenTogetherGuest) {
                            playerConnection.toggleMute()
                            return@clickable
                        }
                        if (isCasting) {
                            if (castIsPlaying) castHandler?.pause() else castHandler?.play()
                        } else if (playbackState == Player.STATE_ENDED) {
                            playerConnection.player.seekTo(0, 0)
                            playerConnection.player.playWhenReady = true
                        } else {
                            playerConnection.togglePlayPause()
                        }
                    },
        ) {
            mediaMetadata?.let { metadata ->
                val thumbnailUrl =
                    remember(metadata.thumbnailUrl) {
                        metadata.thumbnailUrl?.resize(120, 120)
                    }
                AsyncImage(
                    model = thumbnailUrl,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize().clip(CircleShape.tui()),
                )
            }

            // Always show a play/pause/replay/volume icon over a dark scrim so the
            // current playback state is unambiguous and visible against any cover.
            val iconRes = when {
                isListenTogetherGuest -> if (isMuted) R.drawable.volume_off else R.drawable.volume_up
                playbackState == Player.STATE_ENDED -> R.drawable.replay
                effectiveIsPlaying -> R.drawable.pause
                else -> R.drawable.play
            }
            // Bright covers + white icon would wash out; flip to black there.
            val iconTint = if (coverIsLight) Color.Black else Color.White
            val scrimColor = if (coverIsLight) {
                Color.White.copy(alpha = 0.35f)
            } else {
                Color.Black.copy(alpha = 0.4f)
            }
            Box(
                modifier =
                    Modifier
                        .fillMaxSize()
                        .background(scrimColor, CircleShape.tui()),
            )
            Icon(
                painter = painterResource(iconRes),
                contentDescription = null,
                tint = iconTint,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

/**
 * Song info display - title and artist
 */
@Composable
private fun NewMiniPlayerSongInfo(
    mediaMetadata: MediaMetadata?,
    onSurfaceColor: Color,
    errorColor: Color,
    modifier: Modifier = Modifier,
) {
    val error by LocalPlayerConnection.current?.error?.collectAsState() ?: remember { mutableStateOf(null) }

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.Center,
    ) {
        mediaMetadata?.let { metadata ->
            val currentPresetText = LocalAppThemePreset.current
            val isSatanic = currentPresetText == AppThemePreset.SATANIC
            val isGothic = currentPresetText == AppThemePreset.GOTHIC
            val isDark = MaterialTheme.colorScheme.isDarkScheme()
            val titleColor = when {
                isSatanic -> SatanicThemeConfig.getPrimaryText(isDark)
                isGothic -> com.metrolist.music.ui.theme.GothicThemeConfig.getPrimaryText(isDark)
                else -> onSurfaceColor
            }
            val titleFont = when {
                isSatanic -> SatanicThemeConfig.SerifFont
                isGothic -> com.metrolist.music.ui.theme.GothicFace
                else -> null
            }
            Text(
                text = metadata.title,
                color = titleColor,
                fontFamily = titleFont,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Clip,
                modifier = Modifier.basicMarquee(iterations = 1, initialDelayMillis = 3000, velocity = 30.dp),
            )
            Row(
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (metadata.explicit) MIcon.Explicit()
                if (metadata.artists.any { it.name.isNotBlank() }) {
                    val artistColor = when {
                        isSatanic -> SatanicThemeConfig.getSecondaryText(isDark)
                        isGothic -> com.metrolist.music.ui.theme.GothicThemeConfig.getSecondaryText(isDark)
                        else -> onSurfaceColor.copy(alpha = 0.7f)
                    }
                    val artistFont = when {
                        isSatanic -> SatanicThemeConfig.SerifFont
                        isGothic -> com.metrolist.music.ui.theme.GothicThemeConfig.SerifFont
                        else -> null
                    }
                    Text(
                        text = metadata.artists.joinToString { it.name },
                        color = artistColor,
                        fontFamily = artistFont,
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Clip,
                        modifier = Modifier.basicMarquee(iterations = 1, initialDelayMillis = 3000, velocity = 30.dp),
                    )
                }
            }

            AnimatedVisibility(visible = error != null, enter = fadeIn(), exit = fadeOut()) {
                Text(
                    text = stringResource(R.string.error_playing),
                    color = errorColor,
                    fontSize = 10.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

// ============================================================================
// LEGACY MINI PLAYER DESIGN
// ============================================================================

@Composable
private fun LegacyMiniPlayer(
    progressState: ProgressState,
    modifier: Modifier = Modifier,
) {
    val playerConnection = LocalPlayerConnection.current ?: return
    val pureBlack by rememberPreference(PureBlackMiniPlayerKey, defaultValue = false)

    val playbackState by playerConnection.playbackState.collectAsState()
    val mediaMetadata by playerConnection.mediaMetadata.collectAsState()
    val canSkipNext by playerConnection.canSkipNext.collectAsState()
    val canSkipPrevious by playerConnection.canSkipPrevious.collectAsState()

    val castHandler =
        remember(playerConnection) {
            try {
                playerConnection.service.castConnectionHandler
            } catch (e: Exception) {
                null
            }
        }
    val isCasting by castHandler?.isCasting?.collectAsState() ?: remember { mutableStateOf(false) }

    val swipeSensitivity by rememberPreference(SwipeSensitivityKey, 0.73f)
    val swipeThumbnailPref by rememberPreference(SwipeThumbnailKey, true)

    // Disable swipe for Listen Together guests
    val listenTogetherManager = LocalListenTogetherManager.current
    val isListenTogetherGuest = listenTogetherManager?.let { it.isInRoom && !it.isHost } ?: false
    val swipeThumbnail = swipeThumbnailPref && !isListenTogetherGuest

    val layoutDirection = LocalLayoutDirection.current
    val coroutineScope = rememberCoroutineScope()

    val windowInfo = LocalWindowInfo.current
    val configuration = LocalConfiguration.current
    val density = LocalDensity.current
    val isTabletLandscape =
        remember(windowInfo.containerSize.width, configuration.orientation) {
            (windowInfo.containerSize.width / density.density) >= 600f && configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        }

    val offsetXAnimatable = remember { Animatable(0f) }
    var dragStartTime by remember { mutableLongStateOf(0L) }
    var totalDragDistance by remember { mutableFloatStateOf(0f) }

    val animationSpec =
        remember {
            spring<Float>(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessLow)
        }

    val autoSwipeThreshold =
        remember(swipeSensitivity) {
            (600 / (1f + kotlin.math.exp(-(-11.44748 * swipeSensitivity + 9.04945)))).roundToInt()
        }

    val primaryColor = MaterialTheme.colorScheme.primary
    val trackColor = MaterialTheme.colorScheme.surfaceVariant

    Box(
        modifier =
            modifier
                .then(if (isTabletLandscape) Modifier.width(500.dp) else Modifier.fillMaxWidth())
                .height(MiniPlayerHeight)
                .windowInsetsPadding(WindowInsets.systemBars.only(WindowInsetsSides.Horizontal))
                .clip(RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp))
                .background(
                    if (pureBlack && isSystemInDarkTheme()) {
                        Color.Black
                    } else {
                        MaterialTheme.colorScheme.surfaceContainer
                    },
                ).let { baseModifier ->
                    if (swipeThumbnail) {
                        baseModifier.pointerInput(Unit) {
                            detectHorizontalDragGestures(
                                onDragStart = {
                                    dragStartTime = System.currentTimeMillis()
                                    totalDragDistance = 0f
                                },
                                onDragCancel = {
                                    coroutineScope.launch { offsetXAnimatable.animateTo(0f, animationSpec) }
                                },
                                onHorizontalDrag = { _, dragAmount ->
                                    val adjustedDragAmount =
                                        if (layoutDirection == LayoutDirection.Rtl) -dragAmount else dragAmount
                                    val canSkipPrevious = playerConnection.player.previousMediaItemIndex != -1
                                    val canSkipNext = playerConnection.player.nextMediaItemIndex != -1
                                    val tryingToSwipeRight = adjustedDragAmount > 0
                                    val tryingToSwipeLeft = adjustedDragAmount < 0
                                    val allowLeft = tryingToSwipeLeft && canSkipNext
                                    val allowRight = tryingToSwipeRight && canSkipPrevious

                                    val canReturnToCenter =
                                        (tryingToSwipeRight && !canSkipPrevious && offsetXAnimatable.value < 0) ||
                                            (tryingToSwipeLeft && !canSkipNext && offsetXAnimatable.value > 0)

                                    if (allowLeft || allowRight || canReturnToCenter) {
                                        totalDragDistance += kotlin.math.abs(adjustedDragAmount)
                                        coroutineScope.launch {
                                            offsetXAnimatable.snapTo(offsetXAnimatable.value + adjustedDragAmount)
                                        }
                                    }
                                },
                                onDragEnd = {
                                    val dragDuration = System.currentTimeMillis() - dragStartTime
                                    val velocity = if (dragDuration > 0) totalDragDistance / dragDuration else 0f
                                    val currentOffset = offsetXAnimatable.value
                                    val minDistanceThreshold = 50f
                                    val velocityThreshold = (swipeSensitivity * -8.25f) + 8.5f

                                    val shouldChangeSong =
                                        (kotlin.math.abs(currentOffset) > minDistanceThreshold && velocity > velocityThreshold) ||
                                            (kotlin.math.abs(currentOffset) > autoSwipeThreshold)

                                    if (shouldChangeSong) {
                                        if (currentOffset > 0 && canSkipPrevious) {
                                            playerConnection.player.seekToPreviousMediaItem()
                                        } else if (currentOffset <= 0 && canSkipNext) {
                                            playerConnection.player.seekToNext()
                                        }
                                    }
                                    coroutineScope.launch { offsetXAnimatable.animateTo(0f, animationSpec) }
                                },
                            )
                        }
                    } else {
                        baseModifier
                    }
                },
    ) {
        // Progress bar - uses drawWithContent to avoid recomposition
        Box(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .height(2.dp)
                    .align(Alignment.BottomCenter)
                    .drawWithContent {
                        val progress = progressState.progress
                        drawRect(trackColor)
                        drawRect(primaryColor, size = Size(size.width * progress, size.height))
                    },
        )

        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier =
                Modifier
                    .fillMaxSize()
                    .offset { IntOffset(offsetXAnimatable.value.roundToInt(), 0) }
                    .padding(end = 12.dp),
        ) {
            Box(Modifier.weight(1f)) {
                mediaMetadata?.let {
                    LegacyMiniMediaInfo(
                        mediaMetadata = it,
                        pureBlack = pureBlack,
                        modifier = Modifier.padding(horizontal = 6.dp),
                    )
                }
            }

            LegacyPlayPauseButton(
                playbackState = playbackState,
                isCasting = isCasting,
                castHandler = castHandler,
                playerConnection = playerConnection,
                listenTogetherManager = listenTogetherManager,
            )

            IconButton(
                enabled = canSkipNext && !isListenTogetherGuest,
                onClick = if (isListenTogetherGuest) ({}) else ({ playerConnection.seekToNext() }),
            ) {
                Icon(painter = painterResource(R.drawable.skip_next), contentDescription = null)
            }
        }

        // Swipe indicator
        if (offsetXAnimatable.value.absoluteValue > 50f) {
            Box(
                modifier =
                    Modifier
                        .align(if (offsetXAnimatable.value > 0) Alignment.CenterStart else Alignment.CenterEnd)
                        .padding(horizontal = 16.dp),
            ) {
                Icon(
                    painter =
                        painterResource(
                            if (offsetXAnimatable.value > 0) R.drawable.skip_previous else R.drawable.skip_next,
                        ),
                    contentDescription = null,
                    tint =
                        primaryColor.copy(
                            alpha = (offsetXAnimatable.value.absoluteValue / autoSwipeThreshold).coerceIn(0f, 1f),
                        ),
                    modifier = Modifier.size(24.dp),
                )
            }
        }
    }
}

@Composable
private fun LegacyPlayPauseButton(
    playbackState: Int,
    isCasting: Boolean,
    castHandler: CastConnectionHandler?,
    playerConnection: PlayerConnection,
    listenTogetherManager: ListenTogetherManager?,
) {
    val isPlaying by playerConnection.isPlaying.collectAsState()
    val castIsPlaying by castHandler?.castIsPlaying?.collectAsState() ?: remember { mutableStateOf(false) }
    val effectiveIsPlaying = if (isCasting) castIsPlaying else isPlaying
    val isListenTogetherGuest = listenTogetherManager?.let { it.isInRoom && !it.isHost } ?: false
    val isMuted by playerConnection.isMuted.collectAsState()

    IconButton(
        onClick = {
            if (isListenTogetherGuest) {
                playerConnection.toggleMute()
                return@IconButton
            }
            if (isCasting) {
                if (castIsPlaying) castHandler?.pause() else castHandler?.play()
            } else if (playbackState == Player.STATE_ENDED) {
                playerConnection.player.seekTo(0, 0)
                playerConnection.player.playWhenReady = true
            } else {
                playerConnection.togglePlayPause()
            }
        },
    ) {
        Icon(
            painter =
                painterResource(
                    when {
                        isListenTogetherGuest -> if (isMuted) R.drawable.volume_off else R.drawable.volume_up
                        playbackState == Player.STATE_ENDED -> R.drawable.replay
                        effectiveIsPlaying -> R.drawable.pause
                        else -> R.drawable.play
                    },
                ),
            contentDescription = null,
        )
    }
}

@Composable
private fun LegacyMiniMediaInfo(
    mediaMetadata: MediaMetadata,
    pureBlack: Boolean,
    modifier: Modifier = Modifier,
) {
    val error by LocalPlayerConnection.current?.error?.collectAsState() ?: remember { mutableStateOf(null) }
    val cropAlbumArt by rememberPreference(CropAlbumArtKey, false)

    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier,
    ) {
        Box(
            modifier =
                Modifier
                    .padding(6.dp)
                    .size(48.dp)
                    .clip(RoundedCornerShape(ThumbnailCornerRadius).tui()),
        ) {
            Box(
                modifier =
                    Modifier
                        .fillMaxSize()
                        .background(MaterialTheme.colorScheme.surfaceVariant),
            )

            val thumbnailUrl =
                remember(mediaMetadata.thumbnailUrl) {
                    mediaMetadata.thumbnailUrl?.resize(144, 144)
                }
            AsyncImage(
                model = thumbnailUrl,
                contentDescription = null,
                contentScale = if (cropAlbumArt) ContentScale.Crop else ContentScale.Fit,
                modifier =
                    Modifier
                        .fillMaxSize()
                        .clip(RoundedCornerShape(ThumbnailCornerRadius).tui()),
            )

            androidx.compose.animation.AnimatedVisibility(visible = error != null, enter = fadeIn(), exit = fadeOut()) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .background(
                            color = if (pureBlack) Color.Black else Color.Black.copy(alpha = 0.6f),
                            shape = RoundedCornerShape(ThumbnailCornerRadius).tui(),
                        ),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.info),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.align(Alignment.Center),
                    )
                }
            }
        }

        Column(
            modifier =
                Modifier
                    .weight(1f)
                    .padding(horizontal = 6.dp),
        ) {
            Text(
                text = mediaMetadata.title,
                color = MaterialTheme.colorScheme.onSurface,
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.basicMarquee(),
            )

            if (mediaMetadata.artists.any { it.name.isNotBlank() }) {
                Text(
                    text = mediaMetadata.artists.joinToString { it.name },
                    color = MaterialTheme.colorScheme.secondary,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

// ============================================================================
// ISOLATED BUTTON COMPOSABLES - Prevent parent recomposition
// ============================================================================

@Composable
private fun SubscribeButton(
    artistId: String,
    metadata: MediaMetadata,
    primaryColor: Color,
    outlineColor: Color,
    onSurfaceColor: Color,
) {
    val database = LocalDatabase.current
    val scope = rememberCoroutineScope()
    // Same row the artist profile uses: Spotify/Yandex artists are keyed by spotifyId, others by id.
    val spotifyRaw = remember(artistId) { com.metrolist.music.utils.ArtistIdentity.spotifyIdOf(artistId) }
    val artistFlow = remember(artistId, spotifyRaw) {
        if (spotifyRaw != null) database.artistBySpotifyIdFlow(spotifyRaw)
        else database.artist(artistId).map { it?.artist }
    }
    val artistEntity by artistFlow.collectAsState(initial = null)
    val catalogState by com.metrolist.music.catalog.Catalog.state.collectAsState()
    val followMap by com.metrolist.music.catalog.Catalog.artistFollowState.collectAsState()
    val canWriteFollow = remember(spotifyRaw, catalogState) {
        spotifyRaw != null && com.metrolist.music.catalog.Catalog.canWrite(spotifyRaw)
    }
    val catalogFollow = spotifyRaw?.let {
        if (canWriteFollow) followMap[it] ?: com.metrolist.music.catalog.Catalog.cachedFollowingArtist(it) else null
    }
    androidx.compose.runtime.LaunchedEffect(spotifyRaw, catalogState, canWriteFollow) {
        if (spotifyRaw != null &&
            canWriteFollow &&
            com.metrolist.music.catalog.Catalog.cachedFollowingArtist(spotifyRaw) == null
        ) {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                com.metrolist.music.catalog.Catalog.isFollowingArtist(spotifyRaw)
            }
        }
    }
    val isSubscribed = catalogFollow ?: (artistEntity?.bookmarkedAt != null)

    val currentPresetSub = LocalAppThemePreset.current
    val isSatanic = currentPresetSub == AppThemePreset.SATANIC
    val isGothic = currentPresetSub == AppThemePreset.GOTHIC
    val isCustomBtn = isSatanic || isGothic
    val isDark = MaterialTheme.colorScheme.isDarkScheme()
    val buttonModifier = if (isCustomBtn) {
        Modifier
            .size(36.dp)
            .clip(CircleShape.tui())
    } else {
        Modifier
            .size(40.dp)
            .clip(CircleShape.tui())
            .border(
                width = 1.dp,
                color = if (isSubscribed) primaryColor.copy(alpha = 0.5f) else outlineColor.copy(alpha = 0.3f),
                shape = CircleShape.tui(),
            ).background(
                color = if (isSubscribed) primaryColor.copy(alpha = 0.1f) else Color.Transparent,
                shape = CircleShape.tui(),
            )
    }

    Box(
        contentAlignment = Alignment.Center,
        modifier =
            buttonModifier.clickable {
                    val target = !isSubscribed
                    val previousBookmarkedAt = artistEntity?.bookmarkedAt
                    val bookmarkedAt = if (target) java.time.LocalDateTime.now() else null
                    database.transaction {
                        val artist = artistEntity
                        if (artist != null) {
                            if (spotifyRaw != null) {
                                update(artist.copy(bookmarkedAt = bookmarkedAt))
                            } else {
                                update(artist.toggleLike())
                            }
                        } else {
                            val artistInfo = metadata.artists.firstOrNull { it.id == artistId }
                                ?: metadata.artists.firstOrNull()
                            artistInfo?.let {
                                val entity = ArtistEntity(
                                    id = spotifyRaw?.let { raw -> "SP_$raw" } ?: (it.id ?: ""),
                                    name = it.name,
                                    channelId = null,
                                    thumbnailUrl = null,
                                    spotifyId = spotifyRaw,
                                    bookmarkedAt = if (spotifyRaw != null) bookmarkedAt else null,
                                )
                                insert(if (spotifyRaw != null) entity else entity.toggleLike())
                            }
                        }
                    }
                    if (spotifyRaw != null && canWriteFollow) {
                        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                            com.metrolist.music.catalog.Catalog.setFollowingArtist(spotifyRaw, target)
                                .onFailure {
                                    if (com.metrolist.music.catalog.Catalog.cachedFollowingArtist(spotifyRaw) != target) {
                                        database.artistBySpotifyId(spotifyRaw)?.let { current ->
                                            if ((current.bookmarkedAt != null) == target) {
                                                database.update(current.copy(bookmarkedAt = previousBookmarkedAt))
                                            }
                                        }
                                    }
                                }
                        }
                    }
                },
    ) {
        val subscribeTint = if (isSatanic) {
            if (isSubscribed) SatanicThemeConfig.getPrimaryText(isDark) else SatanicThemeConfig.getSecondaryText(isDark)
        } else if (isGothic) {
            if (isSubscribed) com.metrolist.music.ui.theme.GothicThemeConfig.getPrimaryText(isDark) else com.metrolist.music.ui.theme.GothicThemeConfig.getSecondaryText(isDark)
        } else {
            if (isSubscribed) primaryColor else onSurfaceColor.copy(alpha = 0.7f)
        }
        Icon(
            painter = painterResource(if (isSubscribed) R.drawable.subscribed else R.drawable.subscribe),
            contentDescription = null,
            tint = subscribeTint,
            modifier = Modifier.size(20.dp),
        )
    }
}

@Composable
private fun DownloadButton(
    mediaMetadata: MediaMetadata,
    primaryColor: Color,
    outlineColor: Color,
    onSurfaceColor: Color,
) {
    val context = LocalContext.current
    val database = LocalDatabase.current
    val download by LocalDownloadUtil.current
        .getDownload(mediaMetadata.id)
        .collectAsState(initial = null)
    // P2: stay in sync with the fullscreen player, which also treats the post-download
    // export/transcode phase as "in progress". Without this the mini shows "downloaded"
    // the moment ExoPlayer finishes while the fullscreen still shows a spinner.
    val exportingIds by com.metrolist.music.utils.DownloadExportState.exporting.collectAsState()
    val downloadId = download?.request?.id ?: mediaMetadata.id
    val isExporting = downloadId in exportingIds
    val state = download?.state
    val isDownloaded = state == Download.STATE_COMPLETED && !isExporting
    val isInProgress = state == Download.STATE_QUEUED || state == Download.STATE_DOWNLOADING || isExporting

    val currentPresetDl = LocalAppThemePreset.current
    val isSatanic = currentPresetDl == AppThemePreset.SATANIC
    val isGothic = currentPresetDl == AppThemePreset.GOTHIC
    val isCustomDl = isSatanic || isGothic
    val isDark = MaterialTheme.colorScheme.isDarkScheme()
    val buttonModifier = if (isCustomDl) {
        Modifier
            .size(36.dp)
            .clip(CircleShape.tui())
    } else {
        Modifier
            .size(40.dp)
            .clip(CircleShape.tui())
            .border(
                width = 1.dp,
                color = if (isDownloaded) primaryColor.copy(alpha = 0.5f) else outlineColor.copy(alpha = 0.3f),
                shape = CircleShape.tui(),
            )
            .background(
                color = if (isDownloaded) primaryColor.copy(alpha = 0.1f) else Color.Transparent,
                shape = CircleShape.tui(),
            )
    }

    Box(
        contentAlignment = Alignment.Center,
        modifier = buttonModifier
            .clickable {
                when {
                    isDownloaded || isInProgress -> {
                        DownloadService.sendRemoveDownload(
                            context,
                            ExoDownloadService::class.java,
                            downloadId,
                            false,
                        )
                    }
                    else -> {
                        database.transaction { upsertMetadata(mediaMetadata) }
                        val request = DownloadRequest
                            .Builder(mediaMetadata.id, mediaMetadata.id.toUri())
                            .setCustomCacheKey(mediaMetadata.id)
                            .setData(mediaMetadata.title.toByteArray())
                            .build()
                        DownloadService.sendAddDownload(
                            context,
                            ExoDownloadService::class.java,
                            request,
                            false,
                        )
                    }
                }
            },
    ) {
        if (isInProgress) {
            val progressColor = when {
                isSatanic -> SatanicThemeConfig.getSecondaryText(isDark)
                isGothic -> com.metrolist.music.ui.theme.GothicThemeConfig.getSecondaryText(isDark)
                else -> onSurfaceColor.copy(alpha = 0.7f)
            }
            CircularProgressIndicator(
                strokeWidth = 2.dp,
                color = progressColor,
                modifier = Modifier.size(18.dp),
            )
        } else {
            val downloadTint = when {
                isSatanic -> if (isDownloaded) SatanicThemeConfig.getPrimaryText(isDark) else SatanicThemeConfig.getSecondaryText(isDark)
                isGothic -> if (isDownloaded) com.metrolist.music.ui.theme.GothicThemeConfig.getPrimaryText(isDark) else com.metrolist.music.ui.theme.GothicThemeConfig.getSecondaryText(isDark)
                else -> if (isDownloaded) primaryColor else onSurfaceColor.copy(alpha = 0.7f)
            }
            Icon(
                painter = painterResource(if (isDownloaded) R.drawable.offline else R.drawable.download),
                contentDescription = stringResource(R.string.action_download),
                tint = downloadTint,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

@Composable
private fun FavoriteButton(
    songId: String,
    errorColor: Color,
    outlineColor: Color,
    onSurfaceColor: Color,
) {
    val database = LocalDatabase.current
    val playerConnection = LocalPlayerConnection.current ?: return
    val librarySong by remember(songId) { database.song(songId) }.collectAsState(initial = null)
    // For episodes, show saved state (inLibrary); for songs, show liked state
    val isEpisode = librarySong?.song?.isEpisode == true
    // The same answer as the full player and the menus (see rememberTrackLiked).
    val isLiked = com.metrolist.music.playback.rememberTrackLiked(database, songId)
    val likeSyncs = com.metrolist.music.playback.rememberLikeSyncs(database, songId)

    val currentPresetFav = LocalAppThemePreset.current
    val isSatanic = currentPresetFav == AppThemePreset.SATANIC
    val isGothic = currentPresetFav == AppThemePreset.GOTHIC
    val isCustomFav = isSatanic || isGothic
    val isDark = MaterialTheme.colorScheme.isDarkScheme()
    // Satanic's heart (with its dagger when liked) is taller than the button: not clipped to a circle.
    val tallHeart = isSatanic && com.metrolist.music.ui.theme.ThemeIcons.likeIsTall
    val buttonModifier = if (isCustomFav) {
        if (tallHeart) Modifier.size(36.dp) else Modifier
            .size(36.dp)
            .clip(CircleShape.tui())
    } else {
        Modifier
            .size(40.dp)
            .clip(CircleShape.tui())
            .border(
                width = 1.dp,
                color = if (isLiked) errorColor.copy(alpha = 0.5f) else outlineColor.copy(alpha = 0.3f),
                shape = CircleShape.tui(),
            ).background(
                color = if (isLiked) errorColor.copy(alpha = 0.1f) else Color.Transparent,
                shape = CircleShape.tui(),
            )
    }

    Box(
        contentAlignment = Alignment.Center,
        modifier = buttonModifier
            .then(
                if (tallHeart) {
                    // Not clipped, so the press shows as a round ripple (a bounded one showed half a square).
                    Modifier.clickable(
                        interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() },
                        indication = androidx.compose.material3.ripple(bounded = false, radius = 18.dp),
                    ) { playerConnection.service.setCurrentFavorite(!isLiked) }
                } else {
                    Modifier.clickable { playerConnection.service.setCurrentFavorite(!isLiked) }
                },
            ),
    ) {
        val favTint = when {
            isSatanic -> if (isLiked) SatanicThemeConfig.getPrimaryText(isDark) else SatanicThemeConfig.getSecondaryText(isDark)
            isGothic -> if (isLiked) com.metrolist.music.ui.theme.GothicThemeConfig.getPrimaryText(isDark) else com.metrolist.music.ui.theme.GothicThemeConfig.getSecondaryText(isDark)
            else -> if (isLiked) errorColor else onSurfaceColor.copy(alpha = 0.7f)
        }
        Icon(
            painter = painterResource(com.metrolist.music.playback.LikeTarget.icon(isLiked, likeSyncs || isEpisode)),
            contentDescription = null,
            tint = favTint,
            // The heart's weight sits to the right of its box: nudged left to look centred. The
            // dagger version is drawn larger so the heart itself is as big as the plain one.
            modifier = if (tallHeart) {
                Modifier
                    .offset(x = (-2).dp)
                    .requiredSize(width = if (isLiked) 16.5.dp else 14.5.dp, height = if (isLiked) 41.dp else 36.dp)
            } else {
                Modifier.size(20.dp)
            },
        )
    }
}
