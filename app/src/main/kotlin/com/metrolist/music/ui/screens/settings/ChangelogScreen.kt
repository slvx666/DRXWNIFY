/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.ui.screens.settings

import androidx.compose.animation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.ClickableText
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.metrolist.music.R
import com.metrolist.music.BuildConfig
import com.metrolist.music.utils.ReleaseInfo
import com.metrolist.music.utils.Updater

private val inlineMarkRegex = Regex("""\*\*|__""")

private val markdownLinkRegex = Regex("(@[a-zA-Z0-9_-]+)|(https?://[\\w-]+(\\.[\\w-]+)+[\\w.,@?^=%&:/~+#-]*[\\w@?^=%&/~+#-])")

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun ChangelogScreen(
    onDismiss: () -> Unit
) {
    var releases by remember { mutableStateOf<List<ReleaseInfo>>(emptyList()) }
    var isLoading by remember { mutableStateOf(true) }
    val uriHandler = LocalUriHandler.current

    val context = androidx.compose.ui.platform.LocalContext.current
    LaunchedEffect(Unit) {
        // The notes ship with the app, so "what's new" works offline and without GitHub.
        releases = localReleases(context).filter { release ->
            Updater.compareVersions(BuildConfig.VERSION_NAME, release.tagName) >= 0
        }
        isLoading = false
    }

    val sheetState = rememberModalBottomSheetState(
        skipPartiallyExpanded = false
    )

    val showFab by remember {
        derivedStateOf { sheetState.targetValue != SheetValue.Hidden }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        dragHandle = { BottomSheetDefaults.DragHandle() }
    ) {
        Box(modifier = Modifier.fillMaxWidth()) {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
                contentPadding = PaddingValues(bottom = 80.dp)
            ) {
                item {
                    Text(
                        text = stringResource(R.string.changelog),
                        style = MaterialTheme.typography.displaySmall,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.fillMaxWidth(),
                        textAlign = TextAlign.Center
                    )
                }

                item {
                    val density = LocalDensity.current
                    val stroke = remember(density) {
                        Stroke(width = with(density) { 3.dp.toPx() }, cap = StrokeCap.Round)
                    }
                    LinearWavyProgressIndicator(
                        progress = { 1f },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 32.dp),
                        color = MaterialTheme.colorScheme.primary,
                        trackColor = Color.Transparent,
                        stroke = stroke,
                        trackStroke = stroke,
                        amplitude = { 1f }
                    )
                }

                if (isLoading) {
                    item {
                        Box(modifier = Modifier.fillMaxWidth().height(200.dp), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator()
                        }
                    }
                } else if (releases.isEmpty()) {
                    item {
                        Box(modifier = Modifier.fillMaxWidth().height(200.dp), contentAlignment = Alignment.Center) {
                            Text(text = stringResource(R.string.changelog_empty))
                        }
                    }
                } else {
                    items(releases) { release ->
                        ReleaseItem(release)
                    }
                }
            }

            androidx.compose.animation.AnimatedVisibility(
                visible = showFab,
                enter = fadeIn() + slideInVertically { it },
                exit = fadeOut() + slideOutVertically { it },
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(16.dp)
            ) {
                val githubReleasesUrl = stringResource(R.string.github_releases_url)
                ExtendedFloatingActionButton(
                    onClick = { uriHandler.openUri(githubReleasesUrl) },
                    icon = { Icon(painterResource(R.drawable.github), contentDescription = null, modifier = Modifier.size(24.dp)) },
                    text = { Text(stringResource(R.string.view_on_github)) },
                    containerColor = MaterialTheme.colorScheme.onPrimary,
                    contentColor = MaterialTheme.colorScheme.primary
                )
            }
        }
    }
}

/**
 * Shown at every start of the last version under the old app id: the app moves to its own id
 * (2.0.0 is a new app to Android), so the data has to go over through a backup file. Same look as
 * the release notes, with the way to the backup screen.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun MigrationNoticeSheet(onOpenBackup: () -> Unit, onDismiss: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = false)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        dragHandle = { BottomSheetDefaults.DragHandle() },
    ) {
        Box(modifier = Modifier.fillMaxWidth()) {
            LazyColumn(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
                contentPadding = PaddingValues(bottom = 96.dp),
            ) {
                item {
                    Text(
                        text = stringResource(R.string.migration_notice_title),
                        style = MaterialTheme.typography.displaySmall,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.fillMaxWidth(),
                        textAlign = TextAlign.Center,
                    )
                }
                item {
                    val density = LocalDensity.current
                    val stroke = remember(density) { Stroke(width = with(density) { 3.dp.toPx() }, cap = StrokeCap.Round) }
                    LinearWavyProgressIndicator(
                        progress = { 1f },
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 32.dp),
                        color = MaterialTheme.colorScheme.primary,
                        trackColor = Color.Transparent,
                        stroke = stroke,
                        trackStroke = stroke,
                        amplitude = { 1f },
                    )
                }
                item {
                    ReleaseItem(
                        ReleaseInfo(
                            tagName = BuildConfig.VERSION_NAME,
                            versionName = BuildConfig.VERSION_NAME,
                            description = context.getString(R.string.migration_notice_body),
                            releaseDate = "",
                            assets = emptyList(),
                        ),
                    )
                }
            }
            ExtendedFloatingActionButton(
                onClick = {
                    onDismiss()
                    onOpenBackup()
                },
                icon = { Icon(painterResource(R.drawable.backup), contentDescription = null, modifier = Modifier.size(24.dp)) },
                text = { Text(stringResource(R.string.migration_notice_button)) },
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
                modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp),
            )
        }
    }
}

/** Release notes bundled with the app, newest first. */
private fun localReleases(context: android.content.Context): List<ReleaseInfo> = listOf(
    ReleaseInfo(
        tagName = "2.4.2",
        versionName = "2.4.2",
        description = context.getString(com.metrolist.music.R.string.changelog_2_4_2),
        releaseDate = "2026-12-21",
        assets = emptyList(),
    ),
    ReleaseInfo(
        tagName = "2.4.1",
        versionName = "2.4.1",
        description = context.getString(com.metrolist.music.R.string.changelog_2_4_1),
        releaseDate = "2026-12-02",
        assets = emptyList(),
    ),
    ReleaseInfo(
        tagName = "2.4.0",
        versionName = "2.4.0",
        description = context.getString(com.metrolist.music.R.string.changelog_2_4_0),
        releaseDate = "2026-11-26",
        assets = emptyList(),
    ),
    ReleaseInfo(
        tagName = "2.3.0",
        versionName = "2.3.0",
        description = context.getString(com.metrolist.music.R.string.changelog_2_3_0),
        releaseDate = "2026-11-13",
        assets = emptyList(),
    ),
    ReleaseInfo(
        tagName = "2.2.5",
        versionName = "2.2.5",
        description = context.getString(com.metrolist.music.R.string.changelog_2_2_5),
        releaseDate = "2026-11-11",
        assets = emptyList(),
    ),
    ReleaseInfo(
        tagName = "2.2.4",
        versionName = "2.2.4",
        description = context.getString(com.metrolist.music.R.string.changelog_2_2_4),
        releaseDate = "2026-11-04",
        assets = emptyList(),
    ),
    ReleaseInfo(
        tagName = "2.2.3",
        versionName = "2.2.3",
        description = context.getString(com.metrolist.music.R.string.changelog_2_2_3),
        releaseDate = "2026-11-03",
        assets = emptyList(),
    ),
    ReleaseInfo(
        tagName = "2.2.2",
        versionName = "2.2.2",
        description = context.getString(com.metrolist.music.R.string.changelog_2_2_2),
        releaseDate = "2026-11-02",
        assets = emptyList(),
    ),
    ReleaseInfo(
        tagName = "2.2.1",
        versionName = "2.2.1",
        description = context.getString(com.metrolist.music.R.string.changelog_2_2_1),
        releaseDate = "2026-11-02",
        assets = emptyList(),
    ),
    ReleaseInfo(
        tagName = "2.2.0",
        versionName = "2.2.0",
        description = context.getString(com.metrolist.music.R.string.changelog_2_2_0),
        releaseDate = "2026-11-01",
        assets = emptyList(),
    ),
    ReleaseInfo(
        tagName = "2.1.5",
        versionName = "2.1.5",
        description = context.getString(com.metrolist.music.R.string.changelog_2_1_5),
        releaseDate = "2026-10-23",
        assets = emptyList(),
    ),
    ReleaseInfo(
        tagName = "2.1.4",
        versionName = "2.1.4",
        description = context.getString(com.metrolist.music.R.string.changelog_2_1_4),
        releaseDate = "2026-10-23",
        assets = emptyList(),
    ),
    ReleaseInfo(
        tagName = "2.1.3",
        versionName = "2.1.3",
        description = context.getString(com.metrolist.music.R.string.changelog_2_1_3),
        releaseDate = "2026-10-20",
        assets = emptyList(),
    ),
    ReleaseInfo(
        tagName = "2.1.2",
        versionName = "2.1.2",
        description = context.getString(com.metrolist.music.R.string.changelog_2_1_2),
        releaseDate = "2026-10-16",
        assets = emptyList(),
    ),
    ReleaseInfo(
        tagName = "2.1.1",
        versionName = "2.1.1",
        description = context.getString(com.metrolist.music.R.string.changelog_2_1_1),
        releaseDate = "2026-10-14",
        assets = emptyList(),
    ),
    ReleaseInfo(
        tagName = "2.1.0",
        versionName = "2.1.0",
        description = context.getString(com.metrolist.music.R.string.changelog_2_1_0),
        releaseDate = "2026-10-12",
        assets = emptyList(),
    ),
    ReleaseInfo(
        tagName = "2.0.2",
        versionName = "2.0.2",
        description = context.getString(com.metrolist.music.R.string.changelog_2_0_2),
        releaseDate = "2026-10-11",
        assets = emptyList(),
    ),
    ReleaseInfo(
        tagName = "2.0.1",
        versionName = "2.0.1",
        description = context.getString(com.metrolist.music.R.string.changelog_2_0_1),
        releaseDate = "2026-10-11",
        assets = emptyList(),
    ),
    ReleaseInfo(
        tagName = "2.0.0",
        versionName = "2.0.0",
        description = context.getString(com.metrolist.music.R.string.changelog_2_0_0),
        releaseDate = "2026-10-09",
        assets = emptyList(),
    ),
    ReleaseInfo(
        tagName = "1.5.3",
        versionName = "1.5.3",
        description = context.getString(com.metrolist.music.R.string.changelog_1_5_3),
        releaseDate = "2026-10-09",
        assets = emptyList(),
    ),
    ReleaseInfo(
        tagName = "1.5.2",
        versionName = "1.5.2",
        description = context.getString(com.metrolist.music.R.string.changelog_1_5_2),
        releaseDate = "2026-10-09",
        assets = emptyList(),
    ),
    ReleaseInfo(
        tagName = "1.5.1",
        versionName = "1.5.1",
        description = context.getString(com.metrolist.music.R.string.changelog_1_5_1),
        releaseDate = "2026-10-09",
        assets = emptyList(),
    ),
    ReleaseInfo(
        tagName = "1.5.0",
        versionName = "1.5.0",
        description = context.getString(com.metrolist.music.R.string.changelog_1_5_0),
        releaseDate = "2026-10-08",
        assets = emptyList(),
    ),
    ReleaseInfo(
        tagName = "1.4.2",
        versionName = "1.4.2",
        description = context.getString(com.metrolist.music.R.string.changelog_1_4_2),
        releaseDate = "2026-10-08",
        assets = emptyList(),
    ),
    ReleaseInfo(
        tagName = "1.4.1",
        versionName = "1.4.1",
        description = context.getString(com.metrolist.music.R.string.changelog_1_4_1),
        releaseDate = "2026-10-08",
        assets = emptyList(),
    ),
    ReleaseInfo(
        tagName = "1.4.0",
        versionName = "1.4.0",
        description = context.getString(com.metrolist.music.R.string.changelog_1_4_0),
        releaseDate = "2026-10-07",
        assets = emptyList(),
    ),
    ReleaseInfo(
        tagName = "1.3.0",
        versionName = "1.3.0",
        description = context.getString(com.metrolist.music.R.string.changelog_1_3_0),
        releaseDate = "2026-09-25",
        assets = emptyList(),
    ),
    ReleaseInfo(
        tagName = "1.1.0",
        versionName = "1.1.0",
        description = context.getString(com.metrolist.music.R.string.changelog_1_1_0),
        releaseDate = "2026-09-17",
        assets = emptyList(),
    ),
    ReleaseInfo(
        tagName = "1.0.0",
        versionName = "1.0.0",
        description = context.getString(com.metrolist.music.R.string.changelog_1_0_0),
        releaseDate = "2026-09-16",
        assets = emptyList(),
    ),
)

@Composable
fun ReleaseItem(release: ReleaseInfo) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Surface(
                color = MaterialTheme.colorScheme.secondaryContainer,
                shape = CircleShape
            ) {
                Text(
                    text = release.tagName,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSecondaryContainer
                )
            }

            Text(
                text = release.releaseDate.split("T").firstOrNull() ?: "",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        Spacer(modifier = Modifier.height(12.dp))

        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainer
            ),
            shape = RoundedCornerShape(16.dp)
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                MarkdownText(release.description)
            }
        }
    }
}

@Suppress("DEPRECATION")
@Composable
fun MarkdownText(text: String) {
    val lines = text.split("\n")
    val uriHandler = LocalUriHandler.current

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        lines.filter { it.isNotBlank() }.forEach { line ->
            val trimmedLine = line.trim()

            if (trimmedLine.startsWith("#")) {
                val level = trimmedLine.takeWhile { it == '#' }.length
                val headerText = trimmedLine.substring(level).trim()
                Box(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp), contentAlignment = Alignment.Center) {
                    Text(
                        text = headerText,
                        style = when (level) {
                            1 -> MaterialTheme.typography.headlineMedium
                            2 -> MaterialTheme.typography.headlineSmall
                            else -> MaterialTheme.typography.titleMedium
                        },
                        fontWeight = FontWeight.Bold,
                        textAlign = TextAlign.Center
                    )
                }
            } else {
                val isListItem = trimmedLine.startsWith("- ") || trimmedLine.startsWith("* ")
                val contentText = if (isListItem) {
                    trimmedLine.substring(2).trim()
                } else {
                    trimmedLine
                }

                val annotatedString = buildAnnotatedString {
                    // **bold** and __underlined__ (they can wrap each other): the marks themselves aren't shown.
                    var bold = false
                    var underline = false
                    fun appendStyled(piece: String) {
                        if (piece.isEmpty()) return
                        if (!bold && !underline) {
                            append(piece)
                            return
                        }
                        withStyle(
                            SpanStyle(
                                fontWeight = if (bold) FontWeight.Bold else null,
                                textDecoration = if (underline) TextDecoration.Underline else null,
                            ),
                        ) { append(piece) }
                    }
                    fun appendMarked(piece: String) {
                        var at = 0
                        inlineMarkRegex.findAll(piece).forEach { mark ->
                            appendStyled(piece.substring(at, mark.range.first))
                            if (mark.value == "**") bold = !bold else underline = !underline
                            at = mark.range.last + 1
                        }
                        appendStyled(piece.substring(at))
                    }
                    var lastIndex = 0
                    markdownLinkRegex.findAll(contentText).forEach { result ->
                        appendMarked(contentText.substring(lastIndex, result.range.first))
                        
                        val match = result.value
                        val link = if (match.startsWith("@")) "https://github.com/${match.substring(1)}" else match
                        
                        pushStringAnnotation(tag = "URL", annotation = link)
                        withStyle(style = SpanStyle(
                            color = MaterialTheme.colorScheme.primary, 
                            fontWeight = if (match.startsWith("@")) FontWeight.Bold else FontWeight.Normal,
                            textDecoration = if (match.startsWith("@")) TextDecoration.None else TextDecoration.Underline
                        )) {
                            append(match)
                        }
                        pop()
                        lastIndex = result.range.last + 1
                    }
                    appendMarked(contentText.substring(lastIndex))
                }

                Column(modifier = Modifier.fillMaxWidth()) {
                    Row(modifier = Modifier.fillMaxWidth()) {
                        if (isListItem) {
                            Text(
                                text = stringResource(R.string.list_bullet),
                                modifier = Modifier.padding(end = 8.dp),
                                style = MaterialTheme.typography.bodyLarge
                            )
                        }
                        ClickableText(
                            text = annotatedString,
                            style = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
                            onClick = { offset ->
                                annotatedString.getStringAnnotations(tag = "URL", start = offset, end = offset)
                                    .firstOrNull()?.let { annotation ->
                                        uriHandler.openUri(annotation.item)
                                    }
                            }
                        )
                    }
                    
                    if (isListItem) {
                        Spacer(modifier = Modifier.height(4.dp))
                        HorizontalDivider(
                            thickness = 0.5.dp,
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f)
                        )
                    }
                }
            }
        }
    }
}
