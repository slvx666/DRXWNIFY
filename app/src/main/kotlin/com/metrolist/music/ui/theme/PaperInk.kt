/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp

/**
 * Satanic's day and dusk are an old book: dark ink on yellowed or withered paper. Bright colours
 * (genres, scores, badges, stars) drawn as they are glow over that paper like highlighter, so on
 * it they are toned down to sit in the book — still clearly coloured, only no longer neon. Everywhere
 * else (other themes, Satanic's night) the colour stays as it is.
 */
@Composable
fun isAgedPaper(): Boolean =
    LocalAppThemePreset.current == AppThemePreset.SATANIC && !MaterialTheme.colorScheme.isDarkScheme()

/** [color] for marks and text (dots, icons, labels, bars): a faded ink that still keeps its hue. */
@Composable
fun inkTone(color: Color): Color =
    if (!isAgedPaper()) color
    else lerp(color, MaterialTheme.colorScheme.onSurfaceVariant, 0.3f).copy(alpha = color.alpha)

/** [color] for large fills (tiles, buttons, header washes): a strong colour pulled toward the paper. */
@Composable
fun paperTone(color: Color): Color =
    if (!isAgedPaper()) color
    else lerp(color, MaterialTheme.colorScheme.surfaceContainerHighest, 0.4f).copy(alpha = color.alpha)
