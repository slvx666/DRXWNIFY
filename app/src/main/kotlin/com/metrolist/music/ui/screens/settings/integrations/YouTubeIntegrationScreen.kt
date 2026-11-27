/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.ui.screens.settings.integrations

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import com.metrolist.music.LocalPlayerAwareWindowInsets
import com.metrolist.music.R
import com.metrolist.music.ui.component.IconButton
import com.metrolist.music.ui.screens.settings.YouTubeAccountSection
import com.metrolist.music.ui.utils.backToMain

/**
 * YouTube Music account, presented like the other services: what it is for, and its settings. The
 * account is optional — YouTube also works as an audio source without it.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun YouTubeIntegrationScreen(navController: NavController) {
    Column(
        Modifier
            .windowInsetsPadding(LocalPlayerAwareWindowInsets.current)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp),
    ) {
        Text(
            text = stringResource(R.string.youtube_integration_info_main),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(vertical = 12.dp),
        )
        YouTubeAccountSection(navController = navController, onClose = {})
        // Signed in: YouTube Music is a music account like the others — it can be the main one.
        val (cookie) = com.metrolist.music.utils.rememberPreference(com.metrolist.music.constants.InnerTubeCookieKey, "")
        if (com.metrolist.music.catalog.YtmCatalog.isSignedIn(cookie)) {
            com.metrolist.music.ui.screens.settings.integrations.AccountCommonSettings(
                navController,
                com.metrolist.music.constants.MetadataSource.YOUTUBE,
            )
        }
        Spacer(Modifier.height(16.dp))
    }

    TopAppBar(
        title = { Text(stringResource(R.string.youtube_music)) },
        navigationIcon = {
            IconButton(onClick = navController::navigateUp, onLongClick = navController::backToMain) {
                Icon(painterResource(R.drawable.arrow_back), contentDescription = null)
            }
        },
    )
}
