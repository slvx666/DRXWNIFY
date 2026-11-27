/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.ui.screens

import androidx.compose.runtime.Composable
import androidx.navigation.NavController
import com.metrolist.music.ui.screens.settings.integrations.YouTubeLoginScreen

/**
 * The YouTube Music sign-in. It used to be Google's page in a bare WebView that showed the YouTube
 * Music site once signed in and then restarted the app; now it is the same in-app page as Yandex's
 * (see [YouTubeLoginScreen]).
 */
@Composable
fun LoginScreen(navController: NavController) {
    YouTubeLoginScreen(navController)
}
