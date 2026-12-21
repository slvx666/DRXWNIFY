/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.ui.screens.settings

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.text.format.DateUtils
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.navigation.NavController
import com.metrolist.music.LocalPlayerAwareWindowInsets
import com.metrolist.music.R
import com.metrolist.music.friends.FriendsHub
import com.metrolist.music.nearby.Nearby
import com.metrolist.music.nearby.NearbyService
import com.metrolist.music.ui.component.IconButton
import com.metrolist.music.ui.component.Material3SettingsGroup
import com.metrolist.music.ui.component.Material3SettingsItem
import com.metrolist.music.ui.screens.friends.FriendAvatar
import com.metrolist.music.ui.utils.backToMain
import kotlinx.coroutines.delay

/**
 * Settings → People nearby: one big button that starts the search (with how long it has run),
 * the people met, and a few settings written for people who don't care how Bluetooth works.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NearbySettings(navController: NavController) {
    val context = LocalContext.current
    remember { Nearby.init(context) }
    val run by Nearby.run.collectAsState()
    val problem by Nearby.problem.collectAsState()
    val settings by Nearby.settings.collectAsState()
    val encounters by Nearby.encounters.collectAsState()
    val hidden by Nearby.hidden.collectAsState()
    val waiting by Nearby.waiting.collectAsState()
    val friends by FriendsHub.friends.collectAsState()
    val profile by FriendsHub.profile.collectAsState()

    var permissionDialog by remember { mutableStateOf(false) }
    var choice by remember { mutableStateOf<String?>(null) }
    var hiddenDialog by remember { mutableStateOf(false) }
    var clearDialog by remember { mutableStateOf(false) }

    // Heard while offline (or with the search off): looked up now the screen is open.
    LaunchedEffect(Unit) {
        Nearby.pruneNow()
        Nearby.lookUpDue()
    }

    val enableBluetooth = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        Nearby.start(context)
    }
    fun startAfterPermissions() {
        if (!granted(context, NearbyService.requiredPermissions())) {
            permissionDialog = true
            return
        }
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter != null && !adapter.isEnabled) {
            // Started anyway after the answer: with Bluetooth still off it waits and resumes by itself.
            runCatching { enableBluetooth.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)) }
                .onFailure { Nearby.start(context) }
        } else {
            Nearby.start(context)
        }
    }
    val askPermissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        startAfterPermissions()
    }
    fun toggle() {
        if (run != null) {
            Nearby.stop(context)
            return
        }
        val hasBle = context.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE) &&
            context.getSystemService(BluetoothManager::class.java)?.adapter != null
        if (!hasBle) {
            Toast.makeText(context, R.string.nearby_no_bluetooth, Toast.LENGTH_LONG).show()
            return
        }
        val wanted = NearbyService.requiredPermissions() +
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) listOf(android.Manifest.permission.POST_NOTIFICATIONS) else emptyList()
        val missing = wanted.filterNot { granted(context, listOf(it)) }
        if (missing.isEmpty()) startAfterPermissions() else askPermissions.launch(missing.toTypedArray())
    }

    Column(
        Modifier
            .windowInsetsPadding(LocalPlayerAwareWindowInsets.current.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom))
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp),
    ) {
        Spacer(Modifier.windowInsetsPadding(LocalPlayerAwareWindowInsets.current.only(WindowInsetsSides.Top)))

        if (profile == null) {
            NoticeCard(
                title = stringResource(R.string.nearby_need_profile_title),
                text = stringResource(R.string.nearby_need_profile_text),
                button = stringResource(R.string.nearby_need_profile_button),
                onButton = { navController.navigate("friends") },
            )
        } else {
            PowerButton(run = run, onClick = ::toggle)
        }

        problem?.takeIf { run != null || it == Nearby.Problem.NO_PERMISSION }?.let { p ->
            Spacer(Modifier.height(12.dp))
            when (p) {
                Nearby.Problem.BLUETOOTH_OFF -> NoticeCard(
                    text = stringResource(R.string.nearby_problem_bt_off),
                    button = stringResource(R.string.nearby_problem_bt_on_button),
                    onButton = { runCatching { enableBluetooth.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)) } },
                )
                Nearby.Problem.NO_PERMISSION -> NoticeCard(
                    text = stringResource(R.string.nearby_problem_permission),
                    button = stringResource(R.string.nearby_open_settings),
                    onButton = { openAppSettings(context) },
                )
                Nearby.Problem.CANT_SHOW_MYSELF -> NoticeCard(text = stringResource(R.string.nearby_problem_cant_show))
                Nearby.Problem.SCAN_FAILED -> NoticeCard(text = stringResource(R.string.nearby_problem_scan))
            }
        }

        // ── Met ──────────────────────────────────────────────────────────────────────────────────
        Spacer(Modifier.height(24.dp))
        val shown = encounters.filter { it.pubkey !in hidden }
        Text(
            stringResource(R.string.nearby_met_title) + if (shown.isNotEmpty()) " · ${shown.size}" else "",
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(horizontal = 8.dp),
        )
        Text(
            stringResource(R.string.nearby_met_kept, Nearby.hoursText(context, settings.memory)),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
        )
        Spacer(Modifier.height(8.dp))
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surfaceContainer,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(vertical = 6.dp)) {
                if (shown.isEmpty()) {
                    Text(
                        stringResource(R.string.nearby_met_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 14.dp),
                    )
                }
                shown.forEach { e ->
                    EncounterRow(
                        e = e,
                        isFriend = friends.any { it.pubkey == e.pubkey },
                        onOpen = { navController.navigate("friend/${e.pubkey}") },
                        onWrite = { navController.navigate("chat/${e.pubkey}") },
                        onAdd = {
                            FriendsHub.addFriend(e.pubkey, e.name)
                            Toast.makeText(context, context.getString(R.string.nearby_request_sent, e.name), Toast.LENGTH_LONG).show()
                        },
                        onHide = {
                            Nearby.hide(e.pubkey, e.name)
                            Toast.makeText(context, R.string.nearby_hidden_toast, Toast.LENGTH_SHORT).show()
                        },
                        onRemove = { Nearby.remove(e.pubkey) },
                    )
                }
                if (waiting > 0) {
                    Text(
                        stringResource(R.string.nearby_met_waiting, waiting),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 10.dp),
                    )
                }
            }
        }

        // ── Settings ─────────────────────────────────────────────────────────────────────────────
        Spacer(Modifier.height(24.dp))
        Material3SettingsGroup(
            title = stringResource(R.string.nearby_settings_title),
            items = listOf(
                Material3SettingsItem(
                    icon = painterResource(R.drawable.timer),
                    title = { Text(stringResource(R.string.nearby_limit_title)) },
                    description = { Text(limitLabel(settings.limit) + " · " + stringResource(R.string.nearby_limit_desc)) },
                    onClick = { choice = "limit" },
                ),
                Material3SettingsItem(
                    icon = painterResource(R.drawable.group),
                    title = { Text(stringResource(R.string.nearby_range_title)) },
                    description = { Text(rangeLabel(settings.range)) },
                    onClick = { choice = "range" },
                ),
                Material3SettingsItem(
                    icon = painterResource(if (settings.visible) R.drawable.visibility else R.drawable.visibility_off),
                    title = { Text(stringResource(R.string.nearby_visible_title)) },
                    description = {
                        Text(stringResource(if (settings.visible) R.string.nearby_visible_desc_on else R.string.nearby_visible_desc_off))
                    },
                    trailingContent = {
                        SettingSwitch(settings.visible) { on -> Nearby.update { it.copy(visible = on) } }
                    },
                    onClick = { Nearby.update { it.copy(visible = !it.visible) } },
                ),
                Material3SettingsItem(
                    icon = painterResource(R.drawable.notification),
                    title = { Text(stringResource(R.string.nearby_notify_title)) },
                    description = { Text(stringResource(R.string.nearby_notify_desc)) },
                    trailingContent = {
                        SettingSwitch(settings.notify) { on -> Nearby.update { it.copy(notify = on) } }
                    },
                    onClick = { Nearby.update { it.copy(notify = !it.notify) } },
                ),
                Material3SettingsItem(
                    icon = painterResource(R.drawable.history),
                    title = { Text(stringResource(R.string.nearby_memory_title)) },
                    description = { Text(memoryLabel(settings.memory)) },
                    onClick = { choice = "memory" },
                ),
                Material3SettingsItem(
                    icon = painterResource(R.drawable.block),
                    title = { Text(stringResource(R.string.nearby_hidden_title)) },
                    description = {
                        Text(
                            if (hidden.isEmpty()) stringResource(R.string.nearby_hidden_none)
                            else stringResource(R.string.nearby_hidden_count, hidden.size),
                        )
                    },
                    onClick = { if (hidden.isNotEmpty()) hiddenDialog = true },
                ),
                Material3SettingsItem(
                    icon = painterResource(R.drawable.delete),
                    title = { Text(stringResource(R.string.nearby_clear_title)) },
                    enabled = encounters.isNotEmpty() || waiting > 0,
                    onClick = { clearDialog = true },
                ),
            ),
        )

        // ── How it works ─────────────────────────────────────────────────────────────────────────
        Spacer(Modifier.height(24.dp))
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(painterResource(R.drawable.info), null, tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(10.dp))
                    Text(stringResource(R.string.nearby_how_title), style = MaterialTheme.typography.titleSmall)
                }
                listOf(
                    R.string.nearby_how_1, R.string.nearby_how_2, R.string.nearby_how_3,
                    R.string.nearby_how_4, R.string.nearby_how_5,
                ).forEach { res ->
                    Row {
                        Text("•  ", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
                        Text(
                            stringResource(res),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
        Spacer(Modifier.height(24.dp))
    }

    TopAppBar(
        title = { Text(stringResource(R.string.nearby_title)) },
        navigationIcon = {
            IconButton(onClick = navController::navigateUp, onLongClick = navController::backToMain) {
                Icon(painterResource(R.drawable.arrow_back), contentDescription = null)
            }
        },
    )

    // ── Dialogs ──────────────────────────────────────────────────────────────────────────────────
    when (choice) {
        "limit" -> ChoiceDialog(
            title = stringResource(R.string.nearby_limit_title),
            note = stringResource(R.string.nearby_limit_desc),
            options = Nearby.Limit.entries.map { limitLabel(it) },
            selected = settings.limit.ordinal,
            onPick = { i -> Nearby.update { it.copy(limit = Nearby.Limit.entries[i]) } },
            onDismiss = { choice = null },
        )
        "range" -> ChoiceDialog(
            title = stringResource(R.string.nearby_range_title),
            note = stringResource(R.string.nearby_range_note),
            options = Nearby.Range.entries.map { rangeLabel(it) },
            selected = settings.range.ordinal,
            onPick = { i -> Nearby.update { it.copy(range = Nearby.Range.entries[i]) } },
            onDismiss = { choice = null },
        )
        "memory" -> ChoiceDialog(
            title = stringResource(R.string.nearby_memory_title),
            note = null,
            options = Nearby.Memory.entries.map { memoryLabel(it) },
            selected = settings.memory.ordinal,
            onPick = { i -> Nearby.update { it.copy(memory = Nearby.Memory.entries[i]) } },
            onDismiss = { choice = null },
        )
    }

    if (permissionDialog) {
        AlertDialog(
            onDismissRequest = { permissionDialog = false },
            icon = { Icon(painterResource(R.drawable.bluetooth), null) },
            title = { Text(stringResource(R.string.nearby_perm_title)) },
            text = {
                Text(
                    stringResource(R.string.nearby_perm_text) +
                        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) "\n\n" + stringResource(R.string.nearby_perm_text_old) else "",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    permissionDialog = false
                    openAppSettings(context)
                }) { Text(stringResource(R.string.nearby_open_settings)) }
            },
            dismissButton = {
                TextButton(onClick = { permissionDialog = false }) { Text(stringResource(android.R.string.cancel)) }
            },
        )
    }

    if (hiddenDialog) {
        AlertDialog(
            onDismissRequest = { hiddenDialog = false },
            title = { Text(stringResource(R.string.nearby_hidden_title)) },
            text = {
                Column {
                    if (hidden.isEmpty()) Text(stringResource(R.string.nearby_hidden_none))
                    hidden.forEach { (pubkey, name) ->
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                            Text(name.ifBlank { "?" }, modifier = Modifier.weight(1f))
                            TextButton(onClick = { Nearby.unhide(pubkey) }) { Text(stringResource(R.string.nearby_unhide)) }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { hiddenDialog = false }) { Text(stringResource(android.R.string.ok)) }
            },
        )
    }

    if (clearDialog) {
        AlertDialog(
            onDismissRequest = { clearDialog = false },
            title = { Text(stringResource(R.string.nearby_clear_title)) },
            text = { Text(stringResource(R.string.nearby_clear_confirm)) },
            confirmButton = {
                TextButton(onClick = {
                    clearDialog = false
                    Nearby.clear()
                }) { Text(stringResource(R.string.nearby_clear)) }
            },
            dismissButton = {
                TextButton(onClick = { clearDialog = false }) { Text(stringResource(android.R.string.cancel)) }
            },
        )
    }
}

/** The big round on/off button with ripples while searching, and the time it has been on. */
@Composable
private fun PowerButton(run: Nearby.Run?, onClick: () -> Unit) {
    val context = LocalContext.current
    val on = run != null
    val now by produceState(System.currentTimeMillis(), run) {
        while (run != null) {
            value = System.currentTimeMillis()
            delay(1_000)
        }
    }
    val color by animateColorAsState(
        if (on) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHighest,
        label = "nearbyButton",
    )
    val iconColor by animateColorAsState(
        if (on) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
        label = "nearbyIcon",
    )
    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth().padding(top = 24.dp)) {
        Box(contentAlignment = Alignment.Center, modifier = Modifier.size(260.dp)) {
            if (on) {
                val waves = rememberInfiniteTransition(label = "nearbyWaves")
                repeat(3) { i ->
                    val t by waves.animateFloat(
                        initialValue = 0f,
                        targetValue = 1f,
                        animationSpec = infiniteRepeatable(
                            tween(2400, delayMillis = i * 800, easing = LinearEasing),
                            RepeatMode.Restart,
                        ),
                        label = "wave$i",
                    )
                    Box(
                        Modifier
                            .size(170.dp)
                            .scale(1f + t * 0.5f)
                            .graphicsLayer { alpha = (1f - t) * 0.35f }
                            .background(MaterialTheme.colorScheme.primary, CircleShape),
                    )
                }
            }
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(170.dp)
                    .clip(CircleShape)
                    .background(color)
                    .clickable(onClick = onClick),
            ) {
                Icon(painterResource(R.drawable.nearby_power), null, tint = iconColor, modifier = Modifier.size(72.dp))
            }
        }
        if (run != null) {
            Text(
                elapsed(now - run.startedAt),
                style = MaterialTheme.typography.displaySmall.copy(fontFeatureSettings = "tnum"),
                fontWeight = FontWeight.Medium,
            )
            Spacer(Modifier.height(4.dp))
            Text(stringResource(R.string.nearby_on_status), style = MaterialTheme.typography.titleMedium)
            Text(
                if (run.stopsAt > 0) {
                    stringResource(
                        R.string.nearby_until,
                        android.text.format.DateFormat.getTimeFormat(context).format(java.util.Date(run.stopsAt)),
                    )
                } else {
                    stringResource(R.string.nearby_no_limit)
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            Text(stringResource(R.string.nearby_tap_to_start), style = MaterialTheme.typography.headlineSmall)
            Spacer(Modifier.height(4.dp))
            Text(
                stringResource(R.string.nearby_off_hint),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(horizontal = 24.dp),
            )
        }
    }
}

@Composable
private fun EncounterRow(
    e: Nearby.Encounter,
    isFriend: Boolean,
    onOpen: () -> Unit,
    onWrite: () -> Unit,
    onAdd: () -> Unit,
    onHide: () -> Unit,
    onRemove: () -> Unit,
) {
    val context = LocalContext.current
    var menu by remember { mutableStateOf(false) }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = isFriend, onClick = onOpen)
            .padding(start = 16.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
    ) {
        FriendAvatar(e.pubkey, e.name, e.avatar, 44.dp)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(e.name, style = MaterialTheme.typography.titleSmall, maxLines = 1)
            val at = if (DateUtils.isToday(e.lastAt)) {
                android.text.format.DateFormat.getTimeFormat(context).format(java.util.Date(e.lastAt))
            } else {
                DateUtils.formatDateTime(
                    context, e.lastAt,
                    DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_ABBREV_MONTH,
                )
            }
            Text(
                stringResource(R.string.nearby_met_at, at) +
                    if (e.times > 1) " · " + pluralStringResource(R.plurals.nearby_times, e.times, e.times) else "",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
        }
        FilledTonalButton(onClick = if (isFriend) onWrite else onAdd) {
            Icon(
                painterResource(if (isFriend) R.drawable.chat_bubble else R.drawable.person_add),
                null,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(6.dp))
            Text(stringResource(if (isFriend) R.string.nearby_write else R.string.nearby_add_friend))
        }
        Box {
            androidx.compose.material3.IconButton(onClick = { menu = true }) {
                Icon(painterResource(R.drawable.more_vert), null)
            }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.nearby_hide)) },
                    leadingIcon = { Icon(painterResource(R.drawable.visibility_off), null) },
                    onClick = { menu = false; onHide() },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.nearby_remove)) },
                    leadingIcon = { Icon(painterResource(R.drawable.delete), null) },
                    onClick = { menu = false; onRemove() },
                )
            }
        }
    }
}

@Composable
private fun NoticeCard(title: String? = null, text: String, button: String? = null, onButton: () -> Unit = {}) {
    Surface(
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.secondaryContainer,
        modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
    ) {
        Column(Modifier.padding(20.dp)) {
            title?.let {
                Text(it, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSecondaryContainer)
                Spacer(Modifier.height(6.dp))
            }
            Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSecondaryContainer)
            button?.let {
                Spacer(Modifier.height(10.dp))
                FilledTonalButton(onClick = onButton) { Text(it) }
            }
        }
    }
}

@Composable
private fun SettingSwitch(checked: Boolean, onChange: (Boolean) -> Unit) {
    com.metrolist.music.ui.theme.ThemedSwitch(
        checked = checked,
        onCheckedChange = onChange,
        thumbContent = {
            Icon(
                painterResource(if (checked) R.drawable.check else R.drawable.close),
                contentDescription = null,
                modifier = Modifier.size(SwitchDefaults.IconSize),
            )
        },
    )
}

@Composable
private fun ChoiceDialog(
    title: String,
    note: String?,
    options: List<String>,
    selected: Int,
    onPick: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column {
                options.forEachIndexed { i, label ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .clickable { onPick(i); onDismiss() }
                            .padding(vertical = 4.dp),
                    ) {
                        RadioButton(selected = i == selected, onClick = { onPick(i); onDismiss() })
                        Spacer(Modifier.width(6.dp))
                        Text(label, style = MaterialTheme.typography.bodyLarge)
                    }
                }
                note?.let {
                    Spacer(Modifier.height(8.dp))
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(android.R.string.cancel)) }
        },
    )
}

@Composable
private fun limitLabel(limit: Nearby.Limit) = stringResource(
    when (limit) {
        Nearby.Limit.M30 -> R.string.nearby_limit_m30
        Nearby.Limit.H1 -> R.string.nearby_limit_h1
        Nearby.Limit.H2 -> R.string.nearby_limit_h2
        Nearby.Limit.H4 -> R.string.nearby_limit_h4
        Nearby.Limit.NONE -> R.string.nearby_limit_none
    },
)

@Composable
private fun rangeLabel(range: Nearby.Range) = stringResource(
    when (range) {
        Nearby.Range.CLOSE -> R.string.nearby_range_close
        Nearby.Range.CAR -> R.string.nearby_range_car
        Nearby.Range.ROOM -> R.string.nearby_range_room
    },
)

@Composable
private fun memoryLabel(memory: Nearby.Memory) = stringResource(
    when (memory) {
        Nearby.Memory.DAY -> R.string.nearby_memory_day
        Nearby.Memory.THREE_DAYS -> R.string.nearby_memory_3days
        Nearby.Memory.WEEK -> R.string.nearby_memory_week
    },
)

private fun elapsed(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0)
    return "%02d:%02d:%02d".format(s / 3600, (s % 3600) / 60, s % 60)
}

private fun granted(context: Context, permissions: List<String>) = permissions.all {
    ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
}

private fun openAppSettings(context: Context) {
    runCatching {
        context.startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }
}
