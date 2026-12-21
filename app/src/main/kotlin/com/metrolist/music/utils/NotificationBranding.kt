/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.utils

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.core.app.NotificationCompat
import com.metrolist.music.R

/**
 * The app's look in notifications: the "Dx" tag in the status bar ([R.drawable.ic_stat_dx]), the
 * wordmark's pink as the accent, and the wordmark on black as the picture of a notification that
 * has none of its own.
 */
object NotificationBranding {
    /** The pink of the Classic icon's wordmark. */
    const val COLOR = 0xFFFB3C9B.toInt()

    @Volatile private var logo: Bitmap? = null

    private fun logo(context: Context): Bitmap? = logo ?: runCatching {
        BitmapFactory.decodeResource(context.resources, R.drawable.notification_logo)
    }.getOrNull()?.also { logo = it }

    /** Accent and, unless [withLogo] is false (chats show the people instead), the wordmark picture. */
    fun brand(builder: NotificationCompat.Builder, context: Context, withLogo: Boolean = true) {
        builder.setColor(COLOR)
        if (withLogo) logo(context)?.let { builder.setLargeIcon(it) }
    }
}
