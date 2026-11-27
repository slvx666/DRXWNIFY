/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.ui.component

import com.metrolist.music.ui.theme.inkTone
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.layout.size
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.animation.core.animateFloat
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.withStyle
import com.metrolist.music.LocalDatabase
import com.metrolist.music.R

/** Where "low quality" starts, per codec family. */
object AudioQualityLevel {
    /** "Low quality" means 119 kbps and below, whatever the codec (the user's line, same as for radio). */
    private const val MIN_GOOD = com.metrolist.music.playback.RecommendedTracks.MIN_KBPS * 1000

    @Suppress("UNUSED_PARAMETER")
    fun isLow(bitrate: Int, mimeType: String?): Boolean = bitrate in 1 until MIN_GOOD

    fun kbps(bitrate: Int): Int = (bitrate + 500) / 1000

    /** "Opus", "AAC", "MP3", "FLAC"… as people know them, from a mime type and codec string. */
    fun codecName(mimeType: String?, codecs: String?): String? {
        val all = "${mimeType.orEmpty()} ${codecs.orEmpty()}".lowercase()
        return when {
            "opus" in all -> "Opus"
            "flac" in all -> "FLAC"
            "vorbis" in all -> "Vorbis"
            "mp4a" in all || "aac" in all || "audio/mp4" in all -> "AAC"
            "mpeg" in all || "mp3" in all -> "MP3"
            "alac" in all -> "ALAC"
            else -> codecs?.takeIf { it.isNotBlank() } ?: mimeType?.substringAfter('/')?.uppercase()
        }
    }

    /** The short quality line: "VK · MP3 · 320 kbps" (source only when it isn't YouTube). */
    fun summary(source: String?, mimeType: String?, codecs: String?, bitrate: Int?): String? {
        val parts = listOfNotNull(
            source?.takeIf { it.isNotBlank() && it != "YouTube" },
            codecName(mimeType, codecs),
            bitrate?.takeIf { it > 0 }?.let { "${kbps(it)} kbps" },
        )
        return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
    }
}

/**
 * A small warning pill for the track that is playing: shown only when the stream actually used is of
 * low quality (e.g. "Low quality · 96 kbps"); a good stream shows nothing.
 */
@Composable
fun LowQualityBadge(mediaId: String?, modifier: Modifier = Modifier) {
    if (mediaId.isNullOrBlank()) return
    val database = LocalDatabase.current
    val format by remember(mediaId) { database.format(mediaId) }.collectAsState(initial = null)
    val current = format ?: return
    if (!AudioQualityLevel.isLow(current.bitrate, current.mimeType)) return
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
        modifier = modifier,
    ) {
        Text(
            text = stringResource(R.string.low_quality_badge, AudioQualityLevel.kbps(current.bitrate)),
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
        )
    }
}

private const val LOSSLESS_CHECK_DELAY_MS = 20_000L

/** Gold for genuine lossless. */
val LosslessGold = androidx.compose.ui.graphics.Color(0xFFE2B84C)

/**
 * The small line above the cover in the full-screen player: bitrate (in its quality colour), codec,
 * sample rate and the service the audio comes from — "320 kbps · MP3 · 44.1 kHz · VK". Lossless is
 * written in gold, unless the spectrum check found it to be an upscaled lossy file.
 */
@Composable
fun PlayerQualityLine(mediaId: String?, color: androidx.compose.ui.graphics.Color, modifier: Modifier = Modifier) {
    if (mediaId.isNullOrBlank()) return
    val database = LocalDatabase.current
    val format by remember(mediaId) { database.format(mediaId) }.collectAsState(initial = null)
    val served by com.metrolist.music.resolver.NowServing.version.collectAsState()
    val source by androidx.compose.runtime.produceState<String?>(null, mediaId, served, format) {
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching {
                (com.metrolist.music.resolver.NowServing.of(mediaId)
                    ?: com.metrolist.music.resolver.AudioFallbackEngine.sourceOf(mediaId, database.getSongByIdBlocking(mediaId)))
                    ?.let(::providerLabel)
            }.getOrNull()
        }
    }
    // A downloaded track plays from its file: said as such when the service it came from isn't known.
    val exportedIds by com.metrolist.music.utils.DownloadExportState.exported.collectAsState()
    val fileLabel = androidx.compose.ui.res.stringResource(R.string.quality_source_file)
    val sourceShown = source ?: fileLabel.takeIf { mediaId in exportedIds }
    // No format record (a track that started from the cache or its file): what is known of the
    // chosen version still shows — the line used to be missing for such tracks.
    val chosenKbps by androidx.compose.runtime.produceState<Int?>(null, mediaId, served) {
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            com.metrolist.music.resolver.AudioFallbackEngine.currentChoice(mediaId, database.getSongByIdBlocking(mediaId))
                ?.let { com.metrolist.music.resolver.AudioFallbackEngine.knownBitrate(it.provider, it.trackId) }
        }
    }
    val current = format ?: run {
        val parts = listOfNotNull(chosenKbps?.let { "$it kbps" }, sourceShown)
        if (parts.isEmpty()) return
        Text(
            text = parts.joinToString(" · "),
            style = MaterialTheme.typography.labelMedium,
            color = color.copy(alpha = 0.75f),
            maxLines = 1,
            modifier = modifier,
        )
        return
    }
    val codec = AudioQualityLevel.codecName(current.mimeType, current.codecs)
    val lossless = codec.equals("FLAC", ignoreCase = true) || codec.equals("ALAC", ignoreCase = true)
    val verdict by com.metrolist.music.playback.SpectrumCheck.verdictFlow(mediaId).collectAsState(initial = null)
    val genuineLossless = lossless && verdict?.upscaled != true
    // Lossless is checked by itself once enough of it has played: gold only for the real thing.
    val downloadUtil = com.metrolist.music.LocalDownloadUtil.current
    if (lossless && verdict == null) {
        androidx.compose.runtime.LaunchedEffect(mediaId) {
            kotlinx.coroutines.delay(LOSSLESS_CHECK_DELAY_MS)
            com.metrolist.music.playback.SpectrumCheck.analyze(
                mediaId, codec, current.bitrate.takeIf { it > 0 }?.let { AudioQualityLevel.kbps(it) },
                listOf(downloadUtil.downloadCache, downloadUtil.playerCache),
            )
        }
    }
    val kbps = current.bitrate.takeIf { it > 0 }?.let { AudioQualityLevel.kbps(it) }
    val khz = current.sampleRate?.takeIf { it > 0 }?.let { hz ->
        val v = hz / 1000.0
        if (v % 1.0 == 0.0) "${v.toInt()} kHz" else "$v kHz"
    }
    val goldInk = inkTone(LosslessGold)
    val rateInk = kbps?.let { inkTone(com.metrolist.music.ui.dialog.bitrateColor(it)) }
    val text = androidx.compose.ui.text.buildAnnotatedString {
        var first = true
        fun sep() { if (!first) append(" · "); first = false }
        if (genuineLossless) {
            sep()
            withStyle(androidx.compose.ui.text.SpanStyle(color = goldInk, fontWeight = FontWeight.SemiBold)) { append(codec ?: "FLAC") }
            kbps?.let { sep(); append("$it kbps") }
        } else {
            kbps?.let {
                sep()
                withStyle(androidx.compose.ui.text.SpanStyle(color = rateInk ?: androidx.compose.ui.graphics.Color.Unspecified, fontWeight = FontWeight.SemiBold)) { append("$it kbps") }
            }
            codec?.let { sep(); append(it) }
        }
        khz?.let { sep(); append(it) }
        sourceShown?.let { sep(); append(it) }
    }
    if (text.isEmpty()) return
    val catalogId by androidx.compose.runtime.produceState<String?>(null, mediaId) {
        value = com.metrolist.music.playback.SpotifyMetadataRegistry.catalogIdOf(database, mediaId)
    }
    val upgrades by com.metrolist.music.resolver.SourceUpgrades.available.collectAsState()
    // A better version turned up after this track had started: a quiet hint, the user decides.
    // Only a clearly better version, while another one plays: an unknown bitrate here (a VK
    // stream states 0) or a version already switched to showed the arrow for the same 320 kbps.
    val servingNow = com.metrolist.music.resolver.NowServing.of(mediaId)
    val upgrade = catalogId?.let { upgrades[it] }?.takeIf { up ->
        kbps != null && up.kbps >= kbps + MIN_BETTER_KBPS && up.match.provider != servingNow
    }
    androidx.compose.foundation.layout.Row(
        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
        modifier = modifier,
    ) {
        // A long line ("1126 kbps · FLAC · 44.1 kHz · Soulseek") scrolls instead of cutting off
        // the source at its end.
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium,
            color = color.copy(alpha = 0.75f),
            maxLines = 1,
            modifier = Modifier.weight(1f, fill = false).basicMarquee(),
        )
        if (upgrade != null) BetterVersionArrow(upgrade.kbps)
    }
}

/** How much better a version must sound to earn the arrow (the same as the engine's upgrade line). */
private const val MIN_BETTER_KBPS = 16

/** The small green "a better version exists" arrow, bobbing gently. Not a button. */
@Composable
fun BetterVersionArrow(kbps: Int, modifier: Modifier = Modifier) {
    val bob = androidx.compose.animation.core.rememberInfiniteTransition(label = "betterVersion")
    val offset by bob.animateFloat(
        initialValue = 1.5f,
        targetValue = -1.5f,
        animationSpec = androidx.compose.animation.core.infiniteRepeatable(
            androidx.compose.animation.core.tween(900, easing = androidx.compose.animation.core.FastOutSlowInEasing),
            androidx.compose.animation.core.RepeatMode.Reverse,
        ),
        label = "bob",
    )
    androidx.compose.material3.Icon(
        painter = androidx.compose.ui.res.painterResource(R.drawable.arrow_upward),
        contentDescription = stringResource(R.string.better_version_available, kbps),
        tint = inkTone(BetterVersionGreen),
        modifier = modifier
            .padding(start = 4.dp)
            .size(14.dp)
            .graphicsLayer { translationY = offset * density },
    )
}

val BetterVersionGreen = androidx.compose.ui.graphics.Color(0xFF5BC86A)

