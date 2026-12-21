/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.ui.screens.settings

import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.navigation.NavController
import com.metrolist.music.BuildConfig
import com.metrolist.music.LocalPlayerAwareWindowInsets
import com.metrolist.music.R
import com.metrolist.music.ui.component.IconButton
import com.metrolist.music.ui.component.Material3SettingsGroup
import com.metrolist.music.ui.component.Material3SettingsItem
import com.metrolist.music.ui.component.ReleaseNotesCard
import com.metrolist.music.ui.utils.backToMain
import com.metrolist.music.utils.Updater
import kotlinx.coroutines.launch
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.mutableStateOf

@Volatile
private var cachedHasAndroidAuto: Boolean? = null

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    navController: NavController,
    latestVersionName: String,
) {
    val uriHandler = LocalUriHandler.current
    val context = LocalContext.current
    val isAndroid12OrLater = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
    val hasAndroidAuto = remember(context) {
        cachedHasAndroidAuto ?: try {
            context.packageManager.getPackageInfo(
                "com.google.android.projection.gearhead", 0
            )
            true
        } catch (e: Exception) {
            false
        }.also { cachedHasAndroidAuto = it }
    }
    val oldApp = remember(context) { com.metrolist.music.utils.AppMigration.isOldApp(context) }
    val cachedDownloadUrl = remember(latestVersionName) {
        if (BuildConfig.UPDATER_AVAILABLE && latestVersionName != BuildConfig.VERSION_NAME) {
            Updater.getCachedLatestRelease()?.let { Updater.getUpdateUrl(it) }
        } else {
            null
        }
    }
    val updateScope = rememberCoroutineScope()
    var updateDialog by remember {
        mutableStateOf<com.metrolist.music.utils.AppUpdater.State.Available?>(null)
    }
    updateDialog?.let { available ->
        com.metrolist.music.ui.component.AppUpdateDialog(available, onDismiss = { updateDialog = null })
    }
    val updateState by com.metrolist.music.utils.AppUpdater.state.collectAsState()
    val unseenSuggestions by com.metrolist.music.friends.Suggestions.unseen.collectAsState()
    val concertsFlow = remember(context) { com.metrolist.music.concerts.Concerts.enabledFlow(context) }
    val concertsOn by concertsFlow.collectAsState()

    LazyColumn(
        Modifier
            .windowInsetsPadding(LocalPlayerAwareWindowInsets.current.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom))
            .padding(horizontal = 16.dp)
    ) {
        item {
            Spacer(
                Modifier.windowInsetsPadding(
                    LocalPlayerAwareWindowInsets.current.only(
                        WindowInsetsSides.Top
                    )
                )
            )

            // User Interface Section
        }
        item {
            Material3SettingsGroup(
                title = stringResource(R.string.settings_section_ui),
                items = listOf(
                    Material3SettingsItem(
                        icon = painterResource(R.drawable.palette),
                        title = { Text(stringResource(R.string.appearance)) },
                        onClick = { navController.navigate("settings/appearance") }
                    )
                )
            )

            Spacer(modifier = Modifier.height(16.dp))

        }
        item {
            // Player & Content Section (moved up and combined with content)
            Material3SettingsGroup(
                title = stringResource(R.string.settings_section_player_content),
                items = listOf(
                    Material3SettingsItem(
                        icon = painterResource(R.drawable.play),
                        title = { Text(stringResource(R.string.player_and_audio)) },
                        onClick = { navController.navigate("settings/player") }
                    ),
                    Material3SettingsItem(
                        icon = painterResource(R.drawable.language),
                        title = { Text(stringResource(R.string.content)) },
                        onClick = { navController.navigate("settings/content") }
                    ),
                    Material3SettingsItem(
                        icon = painterResource(R.drawable.translate),
                        title = { Text(stringResource(R.string.ai_lyrics_translation)) },
                        onClick = { navController.navigate("settings/ai") }
                    )
                )
            )

            Spacer(modifier = Modifier.height(16.dp))

        }
        // Android Auto Section — only shown if Android Auto is installed
        if (hasAndroidAuto) {
            item {
                Material3SettingsGroup(
                    title = "Android Auto",
                    items = listOf(
                        Material3SettingsItem(
                            icon = painterResource(R.drawable.ic_android_auto),
                            title = { Text(stringResource(R.string.android_auto)) },
                            onClick = { navController.navigate("settings/android_auto") }
                        )
                    )
                )

                Spacer(modifier = Modifier.height(16.dp))
            }
        }

        item {
            // Privacy & Security Section
            Material3SettingsGroup(
                title = stringResource(R.string.settings_section_privacy),
                items = listOf(
                    Material3SettingsItem(
                        icon = painterResource(R.drawable.security),
                        title = { Text(stringResource(R.string.privacy)) },
                        onClick = { navController.navigate("settings/privacy") }
                    ),
                    Material3SettingsItem(
                        icon = painterResource(R.drawable.chat_bubble),
                        title = { Text(stringResource(R.string.settings_messages)) },
                        onClick = { navController.navigate("settings/messages") }
                    ),
                    Material3SettingsItem(
                        icon = painterResource(R.drawable.group),
                        title = { Text(stringResource(R.string.nearby_title)) },
                        description = {
                            val nearbyOn = com.metrolist.music.nearby.Nearby.run.collectAsState().value != null
                            Text(stringResource(if (nearbyOn) R.string.nearby_settings_on else R.string.nearby_settings_desc))
                        },
                        onClick = { navController.navigate("settings/nearby") }
                    )
                )
            )

            Spacer(modifier = Modifier.height(16.dp))

        }
        item {
            // Storage & Data Section
            Material3SettingsGroup(
                title = stringResource(R.string.settings_section_storage),
                items = listOf(
                    Material3SettingsItem(
                        icon = painterResource(R.drawable.storage),
                        title = { Text(stringResource(R.string.storage)) },
                        onClick = { navController.navigate("settings/storage") }
                    ),
                    Material3SettingsItem(
                        icon = painterResource(R.drawable.restore),
                        title = { Text(stringResource(R.string.backup_restore)) },
                        onClick = { navController.navigate("settings/backup_restore") }
                    )
                )
            )

            Spacer(modifier = Modifier.height(16.dp))

        }
        item {
            // System & About Section
            Material3SettingsGroup(
                title = stringResource(R.string.settings_section_system),
                items = buildList {
                    if (isAndroid12OrLater) {
                        add(
                            Material3SettingsItem(
                                icon = painterResource(R.drawable.link),
                                title = { Text(stringResource(R.string.default_links)) },
                                onClick = {
                                    try {
                                        val intent = Intent(
                                            Settings.ACTION_APP_OPEN_BY_DEFAULT_SETTINGS,
                                            "package:${context.packageName}".toUri()
                                        )
                                        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                        context.startActivity(intent)
                                    } catch (e: Exception) {
                                        when (e) {
                                            is ActivityNotFoundException -> {
                                                Toast.makeText(
                                                    context,
                                                    R.string.open_app_settings_error,
                                                    Toast.LENGTH_LONG
                                                ).show()
                                            }

                                            is SecurityException -> {
                                                Toast.makeText(
                                                    context,
                                                    R.string.open_app_settings_error,
                                                    Toast.LENGTH_LONG
                                                ).show()
                                            }

                                            else -> {
                                                Toast.makeText(
                                                    context,
                                                    R.string.open_app_settings_error,
                                                    Toast.LENGTH_LONG
                                                ).show()
                                            }
                                        }
                                    }
                                }
                            )
                        )
                    }
                    if (BuildConfig.UPDATER_AVAILABLE) {
                        add(
                            Material3SettingsItem(
                                icon = painterResource(R.drawable.update),
                                title = { Text(stringResource(R.string.updater)) },
                                onClick = { navController.navigate("settings/updater") }
                            )
                        )
                    }
                    // Updates from the author's GitHub releases: first tap checks, second tap installs.
                    add(
                        Material3SettingsItem(
                            icon = painterResource(R.drawable.update),
                            title = { Text(stringResource(R.string.app_update_title)) },
                            description = {
                                val current = com.metrolist.music.utils.AppUpdater.currentVersion
                                // The old app id never gets a newer version of itself: every check leads to the move.
                                Text(
                                    text = when (val st = updateState) {
                                        is com.metrolist.music.utils.AppUpdater.State.Available ->
                                            if (oldApp) stringResource(R.string.migration_update_available, st.version)
                                            else stringResource(R.string.app_update_available, st.version)
                                        is com.metrolist.music.utils.AppUpdater.State.UpToDate ->
                                            if (oldApp) stringResource(R.string.migration_update_needed)
                                            else stringResource(R.string.app_update_up_to_date, current)
                                        com.metrolist.music.utils.AppUpdater.State.Idle ->
                                            stringResource(R.string.app_update_current, current)
                                        com.metrolist.music.utils.AppUpdater.State.Checking ->
                                            stringResource(R.string.app_update_checking)
                                        is com.metrolist.music.utils.AppUpdater.State.Downloading ->
                                            stringResource(R.string.app_update_downloading, (st.progress * 100).toInt())
                                        is com.metrolist.music.utils.AppUpdater.State.Failed ->
                                            stringResource(R.string.app_update_failed, st.message)
                                    },
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            },
                            showBadge = updateState is com.metrolist.music.utils.AppUpdater.State.Available,
                            onClick = {
                                when (val st = updateState) {
                                    is com.metrolist.music.utils.AppUpdater.State.Available -> updateDialog = st
                                    is com.metrolist.music.utils.AppUpdater.State.Failed -> {
                                        com.metrolist.music.utils.AppUpdater.openReleases(context)
                                        updateScope.launch { com.metrolist.music.utils.AppUpdater.check() }
                                    }
                                    is com.metrolist.music.utils.AppUpdater.State.UpToDate ->
                                        if (oldApp) com.metrolist.music.utils.AppUpdater.openReleases(context)
                                        else updateScope.launch { com.metrolist.music.utils.AppUpdater.check() }
                                    is com.metrolist.music.utils.AppUpdater.State.Downloading,
                                    com.metrolist.music.utils.AppUpdater.State.Checking -> Unit
                                    else -> updateScope.launch { com.metrolist.music.utils.AppUpdater.check() }
                                }
                            },
                        ),
                    )
                    // The suggestion box (on the developer's account: with what came in).
                    add(
                        Material3SettingsItem(
                            icon = painterResource(R.drawable.lightbulb),
                            title = { Text(stringResource(R.string.suggest_title)) },
                            description = {
                                Text(
                                    text = if (unseenSuggestions > 0) stringResource(R.string.suggest_new_count, unseenSuggestions)
                                    else stringResource(R.string.suggest_settings_desc),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            },
                            showBadge = unseenSuggestions > 0,
                            onClick = { navController.navigate("suggest") },
                        ),
                    )
                    add(
                        Material3SettingsItem(
                            icon = painterResource(R.drawable.calendar_month),
                            title = { Text(stringResource(R.string.concerts_enable)) },
                            description = {
                                Text(
                                    text = stringResource(R.string.concerts_settings_desc),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            },
                            trailingContent = {
                                com.metrolist.music.ui.theme.ThemedSwitch(
                                    checked = concertsOn == true,
                                    onCheckedChange = { com.metrolist.music.concerts.Concerts.setEnabled(context, it) },
                                )
                            },
                            onClick = { navController.navigate("concerts") },
                        ),
                    )
                    val showChangelog = com.metrolist.music.LocalChangelogState.current
                    add(
                        Material3SettingsItem(
                            icon = painterResource(R.drawable.newspaper),
                            title = { Text(stringResource(R.string.changelog)) },
                            onClick = { showChangelog.value = true }
                        )
                    )
                    // Tips for the author (CloudTips); nothing in the app depends on it.
                    add(
                        Material3SettingsItem(
                            icon = painterResource(R.drawable.favorite),
                            title = { Text(stringResource(R.string.donate_title)) },
                            description = {
                                Text(
                                    text = stringResource(R.string.donate_settings_desc),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            },
                            onClick = { navController.navigate("settings/donate") },
                        ),
                    )
                    // Crashes, skips, sources: one place to send them from.
                    add(
                        Material3SettingsItem(
                            icon = painterResource(R.drawable.bug_report),
                            title = { Text(stringResource(R.string.audio_search_log)) },
                            description = {
                                Text(
                                    text = stringResource(R.string.app_logs_settings_desc),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            },
                            onClick = { navController.navigate("settings/integrations/sources/log") },
                        ),
                    )
                    add(
                        Material3SettingsItem(
                            icon = painterResource(R.drawable.info),
                            title = { Text(stringResource(R.string.about)) },
                            onClick = { navController.navigate("settings/about") }
                        )
                    )
                    if (cachedDownloadUrl != null) {
                        add(
                            Material3SettingsItem(
                                icon = painterResource(R.drawable.update),
                                title = {
                                    Text(
                                        text = stringResource(R.string.new_version_available),
                                    )
                                },
                                description = {
                                    Text(
                                        text = latestVersionName,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                },
                                showBadge = true,
                                onClick = { uriHandler.openUri(cachedDownloadUrl) }
                            )
                        )
                    }
                }
            )
            if (BuildConfig.UPDATER_AVAILABLE && latestVersionName != BuildConfig.VERSION_NAME) {
                Spacer(modifier = Modifier.height(16.dp))
                ReleaseNotesCard()
            }

            Spacer(modifier = Modifier.height(16.dp))
        }
    }

    TopAppBar(
        title = { Text(stringResource(R.string.settings)) },
        navigationIcon = {
            IconButton(
                onClick = navController::navigateUp,
                onLongClick = navController::backToMain
            ) {
                Icon(
                    painterResource(R.drawable.arrow_back),
                    contentDescription = null
                )
            }
        }
    )
}
