/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.ui.dialog

import com.metrolist.music.ui.theme.inkTone
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.metrolist.music.R
import com.metrolist.music.playback.VideoClipDownloader
import com.metrolist.music.ui.video.VideoClipActivity
import com.metrolist.music.utils.makeTimeString
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * "Download the music video": the clips YouTube has for the track, each with its frame, and under
 * them the quality (1080p unless changed). The picked clip can be watched online at once (nothing
 * saved) or downloaded; the download runs on with a notification, its progress shows on the clip's
 * row, and once saved the clip is watched from the file in the app's own player.
 */
@Composable
fun VideoClipDialog(
    title: String,
    artist: String,
    durationSec: Int?,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    var loading by remember { mutableStateOf(true) }
    var candidates by remember { mutableStateOf<List<VideoClipDownloader.Candidate>>(emptyList()) }
    var selected by remember { mutableStateOf<String?>(null) }
    var height by remember { mutableIntStateOf(VideoClipDownloader.DEFAULT_HEIGHT) }
    var preview by remember { mutableStateOf<VideoClipDownloader.Candidate?>(null) }
    val running by VideoClipDownloader.running.collectAsState()
    val saved by VideoClipDownloader.saved.collectAsState()
    val scope = rememberCoroutineScope()
    val fileTitle = listOf(artist, title).filter { it.isNotBlank() }.joinToString(" - ")
    LaunchedEffect(Unit) { withContext(Dispatchers.IO) { VideoClipDownloader.loadSaved(context) } }
    // "To chats" was picked in the share sheet: this dialog steps aside for the chat to pick.
    val forwarding by com.metrolist.music.friends.ChatHub.forward.collectAsState()
    val forwardAtOpen = remember { forwarding }
    LaunchedEffect(forwarding) { if (forwarding != null && forwarding !== forwardAtOpen) onDismiss() }

    LaunchedEffect(title, artist) {
        candidates = withContext(Dispatchers.IO) {
            runCatching { VideoClipDownloader.search(title, artist, durationSec) }.getOrDefault(emptyList())
        }
        selected = candidates.firstOrNull()?.videoId
        loading = false
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.video_clip_download)) },
        text = {
            Column {
                when {
                    loading -> Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier.padding(vertical = 16.dp),
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                        Text(stringResource(R.string.video_clip_searching))
                    }

                    candidates.isEmpty() -> Text(stringResource(R.string.video_clip_none), modifier = Modifier.padding(vertical = 16.dp))

                    else -> LazyColumn(
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth().heightIn(max = 380.dp),
                    ) {
                        items(candidates, key = { it.videoId }) { clip ->
                            ClipRow(
                                clip,
                                isSelected = clip.videoId == selected,
                                progress = running[clip.videoId],
                                downloaded = clip.videoId in saved,
                                onLongClick = { preview = clip },
                                // The link to chats or anywhere; the file itself once downloaded.
                                onShare = {
                                    com.metrolist.music.ui.component.ShareSheet.openVideoClip(
                                        title = clip.title,
                                        videoId = clip.videoId,
                                        saved = saved[clip.videoId]?.let(android.net.Uri::parse),
                                    )
                                },
                            ) { selected = clip.videoId }
                        }
                    }
                }
                if (candidates.isNotEmpty()) {
                    Spacer(Modifier.height(12.dp))
                    Text(stringResource(R.string.video_clip_quality), style = MaterialTheme.typography.labelLarge)
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.horizontalScroll(rememberScrollState()).padding(top = 4.dp),
                    ) {
                        VideoClipDownloader.HEIGHTS.forEach { h ->
                            FilterChip(
                                selected = height == h,
                                onClick = { height = h },
                                label = { Text(if (h >= 2160) "4K" else "${h}p") },
                            )
                        }
                    }
                    Text(
                        stringResource(R.string.video_clip_quality_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        confirmButton = {
            val clip = candidates.firstOrNull { it.videoId == selected }
            Row {
                // Online: straight from YouTube at the height above, nothing saved.
                TextButton(
                    enabled = clip != null,
                    onClick = {
                        val c = clip ?: return@TextButton
                        context.startActivity(VideoClipActivity.online(context, c.videoId, fileTitle, height))
                    },
                    shape = com.metrolist.music.ui.theme.tuiButtonShape(),
                ) { Text(stringResource(R.string.video_clip_watch_online)) }
                when {
                    // Saved already: watched from the file (seek, share), not downloaded twice.
                    clip != null && clip.videoId in saved -> TextButton(
                        onClick = {
                            scope.launch {
                                val uri = VideoClipDownloader.savedUri(context, clip.videoId)
                                if (uri != null) {
                                    context.startActivity(VideoClipActivity.local(context, uri, fileTitle, clip.videoId))
                                } else {
                                    Toast.makeText(context, R.string.video_clip_gone, Toast.LENGTH_SHORT).show()
                                }
                            }
                        },
                        shape = com.metrolist.music.ui.theme.tuiButtonShape(),
                    ) { Text(stringResource(R.string.video_clip_watch_saved)) }

                    else -> TextButton(
                        enabled = clip != null && clip.videoId !in running,
                        onClick = {
                            val c = clip ?: return@TextButton
                            VideoClipDownloader.start(context, c, height, fileTitle)
                            Toast.makeText(context, R.string.video_clip_started, Toast.LENGTH_SHORT).show()
                        },
                        shape = com.metrolist.music.ui.theme.tuiButtonShape(),
                    ) { Text(stringResource(R.string.action_download)) }
                }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss, shape = com.metrolist.music.ui.theme.tuiButtonShape()) { Text(stringResource(android.R.string.cancel)) } },
    )

    preview?.let { clip ->
        ClipPreview(clip, onPick = { selected = clip.videoId; preview = null }, onDismiss = { preview = null })
    }
}

@Composable
private fun ClipRow(
    clip: VideoClipDownloader.Candidate,
    isSelected: Boolean,
    progress: Float?,
    downloaded: Boolean,
    onLongClick: () -> Unit,
    onShare: () -> Unit,
    onClick: () -> Unit,
) {
    val accent = MaterialTheme.colorScheme.primary
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(if (isSelected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(6.dp),
    ) {
        Box(
            modifier = Modifier
                .width(128.dp)
                .aspectRatio(16f / 9f)
                .clip(RoundedCornerShape(8.dp))
                .then(if (isSelected) Modifier.border(2.dp, accent, RoundedCornerShape(8.dp)) else Modifier),
        ) {
            AsyncImage(
                model = clip.thumbnailUrl,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9f),
            )
            clip.durationSec?.let { d ->
                Text(
                    text = makeTimeString(d * 1000L),
                    color = Color.White,
                    style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(4.dp)
                        .background(Color.Black.copy(alpha = 0.7f), RoundedCornerShape(4.dp))
                        .padding(horizontal = 4.dp, vertical = 1.dp),
                )
            }
        }
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(
                clip.title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            ClipKindBadge(clip)
            Text(
                clip.channel,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            when {
                // Downloading: the share done (or a running bar while looking up / joining).
                progress != null -> if (progress >= 0f) {
                    LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth().padding(top = 4.dp))
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth().padding(top = 4.dp))
                }

                downloaded -> Text(
                    stringResource(R.string.video_clip_downloaded),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
        androidx.compose.material3.IconButton(onClick = onShare) {
            androidx.compose.material3.Icon(
                androidx.compose.ui.res.painterResource(R.drawable.share),
                contentDescription = stringResource(R.string.share),
            )
        }
    }
}

/** What kind of video it is: YouTube's label plus whether the picture actually moves. */
@Composable
private fun ClipKindBadge(clip: VideoClipDownloader.Candidate) {
    val motion by androidx.compose.runtime.produceState<Float?>(null, clip.videoId) { value = VideoClipDownloader.motionOf(clip.videoId) }
    val still = motion?.let { it < VideoClipDownloader.STILL_MOTION } == true
    val (label, color) = when {
        still -> stringResource(R.string.video_clip_kind_still) to MaterialTheme.colorScheme.error
        clip.videoType == "MUSIC_VIDEO_TYPE_OMV" -> stringResource(R.string.video_clip_kind_official) to inkTone(Color(0xFF4CAF50))
        clip.videoType == "MUSIC_VIDEO_TYPE_ATV" -> stringResource(R.string.video_clip_kind_audio) to MaterialTheme.colorScheme.error
        clip.videoType == "MUSIC_VIDEO_TYPE_UGC" -> stringResource(R.string.video_clip_kind_fan) to inkTone(Color(0xFFE0A030))
        motion != null -> stringResource(R.string.video_clip_kind_moving) to MaterialTheme.colorScheme.primary
        else -> return
    }
    Text(
        label,
        style = MaterialTheme.typography.labelSmall,
        color = color,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(vertical = 2.dp),
    )
}

/** Long press: three frames of the video (a quarter, half, three quarters in) to tell a clip from a still cover. */
@Composable
private fun ClipPreview(clip: VideoClipDownloader.Candidate, onPick: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(clip.title, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ClipKindBadge(clip)
                clip.frameUrls.forEachIndexed { i, url ->
                    Box {
                        AsyncImage(
                            model = url,
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(RoundedCornerShape(10.dp)),
                        )
                        Text(
                            text = listOf("25%", "50%", "75%")[i],
                            color = Color.White,
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier
                                .align(Alignment.TopStart)
                                .padding(6.dp)
                                .background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(4.dp))
                                .padding(horizontal = 4.dp, vertical = 1.dp),
                        )
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onPick, shape = com.metrolist.music.ui.theme.tuiButtonShape()) { Text(stringResource(R.string.video_clip_pick)) } },
        dismissButton = { TextButton(onClick = onDismiss, shape = com.metrolist.music.ui.theme.tuiButtonShape()) { Text(stringResource(android.R.string.cancel)) } },
    )
}