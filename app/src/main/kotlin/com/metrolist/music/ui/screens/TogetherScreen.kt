/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.animation.togetherWith
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import com.metrolist.music.R
import com.metrolist.music.friends.FriendsHub
import com.metrolist.music.ui.component.IconButton
import com.metrolist.music.ui.screens.friends.FriendsContent
import com.metrolist.music.ui.utils.backToMain

private val TAB_ORDER = listOf(TAB_CHATS, TAB_FRIENDS, TAB_LISTEN)

/**
 * The "two people" screen: listening together in a room, and friends (profile, what they play,
 * listening along with them). Opened on the Friends tab by an invite link.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TogetherScreen(
    navController: NavController,
    showBack: Boolean,
    initialTab: Int = TAB_FRIENDS,
) {
    var tab by rememberSaveable { mutableIntStateOf(initialTab) }
    val invite by FriendsHub.invite.collectAsState()
    LaunchedEffect(invite) { if (invite != null) tab = TAB_FRIENDS }
    // Something to forward (a share button's "To chats"): only the chats, a tap on one sends it there.
    val forwarding by com.metrolist.music.friends.ChatHub.forward.collectAsState()
    val isForwarding = forwarding != null
    LaunchedEffect(isForwarding) { if (isForwarding) tab = TAB_CHATS }
    val cancelForward = androidx.compose.runtime.remember(showBack, navController) {
        {
            com.metrolist.music.friends.ChatHub.cancelForward()
            if (showBack) navController.navigateUp()
            Unit
        }
    }
    androidx.activity.compose.BackHandler(enabled = isForwarding) { cancelForward() }

    // See-through with an experimental theme: its art (under the pages) shows between the rows.
    val themed = com.metrolist.music.ui.theme.LocalAppThemePreset.current.group == com.metrolist.music.ui.theme.AppThemePreset.Group.EXPERIMENTAL
    Column(Modifier.fillMaxSize().background(if (themed) androidx.compose.ui.graphics.Color.Transparent else MaterialTheme.colorScheme.background)) {
        TopAppBar(
            title = {
                androidx.compose.animation.AnimatedContent(isForwarding, label = "title") { f ->
                    Text(stringResource(if (f) R.string.chat_forward_title else R.string.together))
                }
            },
            navigationIcon = {
                if (isForwarding) {
                    androidx.compose.material3.IconButton(onClick = cancelForward) {
                        Icon(painterResource(R.drawable.close), contentDescription = null)
                    }
                } else if (showBack) {
                    IconButton(onClick = navController::navigateUp, onLongClick = navController::backToMain) {
                        Icon(painterResource(R.drawable.arrow_back), contentDescription = null)
                    }
                }
            },
        )
        // Shown left to right: Chats, Friends, Listen together (the constants keep their old values).
        // The tabs lie side by side in a pager: the neighbours stay built, so going to one is only a
        // slide (building Friends while it slid in made it stutter). They are built a moment after
        // the screen itself, to keep its own opening (and coming back from a chat) light.
        val pager = androidx.compose.foundation.pager.rememberPagerState(initialPage = TAB_ORDER.indexOf(tab).coerceAtLeast(0)) { TAB_ORDER.size }
        var neighbours by androidx.compose.runtime.remember { mutableIntStateOf(0) }
        LaunchedEffect(Unit) {
            // After the bottom bar has slid away (its spring takes ~0.9 s): built during the slide,
            // the two other tabs cost frames and the bar went off in jerks.
            kotlinx.coroutines.delay(1_100)
            neighbours = 1
        }
        // A tab picked (tapped, an invite, a forward): the pager goes there; a swipe: the tab follows.
        LaunchedEffect(tab) {
            val page = TAB_ORDER.indexOf(tab).coerceAtLeast(0)
            if (pager.currentPage != page) {
                pager.animateScrollToPage(page, animationSpec = androidx.compose.animation.core.tween(320, easing = androidx.compose.animation.core.FastOutSlowInEasing))
            }
        }
        LaunchedEffect(pager.settledPage) { tab = TAB_ORDER[pager.settledPage] }
        androidx.compose.animation.AnimatedVisibility(!isForwarding) {
            TogetherTabRow(
                pager = pager,
                selectedTab = tab,
                onSelectTab = { tab = it },
            )
        }
        androidx.compose.foundation.pager.HorizontalPager(
            state = pager,
            beyondViewportPageCount = neighbours,
            // Forwarding shows only the chats.
            userScrollEnabled = !isForwarding,
            key = { TAB_ORDER[it] },
            modifier = Modifier.weight(1f),
        ) { page ->
            Box(Modifier.fillMaxSize()) {
                when (TAB_ORDER[page]) {
                    TAB_LISTEN -> ListenTogetherScreen(navController, embedded = true)
                    TAB_CHATS -> com.metrolist.music.ui.screens.friends.ChatsContent(navController)
                    else -> FriendsContent(navController, topPadding = 12.dp)
                }
            }
        }
    }
}

@Composable
private fun TogetherTabRow(
    pager: androidx.compose.foundation.pager.PagerState,
    selectedTab: Int,
    onSelectTab: (Int) -> Unit,
) {
    PrimaryTabRow(selectedTabIndex = pager.targetPage) {
        Tab(
            selected = selectedTab == TAB_CHATS,
            onClick = { onSelectTab(TAB_CHATS) },
            text = { ChatsTabLabel() },
        )
        Tab(
            selected = selectedTab == TAB_FRIENDS,
            onClick = { onSelectTab(TAB_FRIENDS) },
            text = { FriendsTabLabel() },
        )
        Tab(
            selected = selectedTab == TAB_LISTEN,
            onClick = { onSelectTab(TAB_LISTEN) },
            text = { Text(stringResource(R.string.listen_together)) },
        )
    }
}

@Composable
private fun ChatsTabLabel() {
    val unread by androidx.compose.runtime.remember { com.metrolist.music.friends.ChatHub.unreadTotal() }.collectAsState(0)
    BadgedBox(badge = { if (unread > 0) Badge { Text(unread.toString()) } }) {
        Text(stringResource(R.string.chats_title))
    }
}

@Composable
private fun FriendsTabLabel() {
    val requests by FriendsHub.requests.collectAsState()
    BadgedBox(badge = { if (requests.isNotEmpty()) Badge { Text(requests.size.toString()) } }) {
        Text(stringResource(R.string.friends_title))
    }
}

const val TAB_FRIENDS = 0
const val TAB_LISTEN = 1
const val TAB_CHATS = 2
