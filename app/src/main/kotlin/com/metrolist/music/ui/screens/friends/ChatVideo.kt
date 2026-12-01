/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.ui.screens.friends

import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.metrolist.music.R

/** YouTube video links in a message: youtu.be/…, youtube.com/watch?v=…, /shorts/…, music.youtube.com. */
private val YOUTUBE_VIDEO = Regex(
    "https?://(?:www\\.|m\\.|music\\.)?(?:youtu\\.be/|youtube\\.com/(?:watch\\?(?:[^\\s#]*&)?v=|shorts/|embed/|live/))([A-Za-z0-9_-]{11})",
)

/** The first YouTube video in [text], or null. */
fun youtubeVideoIn(text: String): String? = YOUTUBE_VIDEO.find(text)?.groupValues?.get(1)

/** [text] without its YouTube links: the video's title when a share sent "title + link". */
fun textAroundVideo(text: String): String = YOUTUBE_VIDEO.replace(text, "").trim()

/**
 * A YouTube link in a chat, shown as the video (as in Telegram): its frame, a see-through play
 * button in the middle, and the title the message carries. A tap plays it in the app's own player,
 * straight from YouTube (nothing saved).
 */
@Composable
fun ChatVideoPreview(
    videoId: String,
    title: String?,
    textColor: Color,
    onHold: () -> Unit,
    modifier: Modifier = Modifier,
    /** The title under the frame (off when the message's own text already says it). */
    showTitle: Boolean = false,
) {
    val context = LocalContext.current
    Column(
        modifier
            .widthIn(max = 280.dp)
            .clip(RoundedCornerShape(12.dp))
            .combinedClickable(
                onClick = {
                    runCatching {
                        context.startActivity(
                            com.metrolist.music.ui.video.VideoClipActivity.online(context, videoId, title.orEmpty(), STREAM_HEIGHT),
                        )
                    }
                },
                onLongClick = onHold,
            ),
    ) {
        Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(RoundedCornerShape(12.dp))) {
            AsyncImage(
                model = "https://i.ytimg.com/vi/$videoId/hqdefault.jpg",
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9f).background(Color.Black),
            )
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .align(Alignment.Center)
                    .size(52.dp)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.5f)),
            ) {
                Icon(painterResource(R.drawable.play), contentDescription = null, tint = Color.White, modifier = Modifier.size(30.dp))
            }
        }
        if (showTitle && !title.isNullOrBlank()) {
            Text(
                title,
                style = MaterialTheme.typography.bodyMedium,
                color = textColor,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
    }
}

/** Watched in a chat: 720p is plenty on a phone and starts faster than 1080p. */
private const val STREAM_HEIGHT = 720
