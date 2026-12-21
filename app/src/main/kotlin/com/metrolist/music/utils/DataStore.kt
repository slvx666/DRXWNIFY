/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.utils

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.preferencesDataStore
import com.metrolist.music.extensions.toEnum
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.properties.ReadOnlyProperty

val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "settings")

/**
 * In-memory mirror of the Preferences DataStore.
 *
 * Why: the legacy `get(key)` operator was implemented as `runBlocking(IO) { data.first() }`
 * and is called ~500 times across the app, many of them from Composable init paths and
 * Service lifecycle methods on the main thread. Each call subscribes to the flow, awaits
 * first emission, unsubscribes вЂ” a few ms per call, but cumulative (and the very first
 * call blocks on disk I/O for 200ms-2s).
 *
 * After [installSnapshotCollector] runs, every subsequent read is a Map lookup. Reads
 * that happen before the collector has emitted still fall back to the original blocking
 * path, so behavior is unchanged for early-boot reads.
 */
@Volatile
private var prefsSnapshot: Preferences? = null

// Share the application collector. Each control observes just its key, so opening
// a screen does not start a DataStore subscription for every visible preference.
private val uiPreferences = mutableStateOf<Preferences?>(null)

fun installPreferencesSnapshotCollector(
    scope: CoroutineScope,
    dataStore: DataStore<Preferences>,
) {
    scope.launch(Dispatchers.IO) {
        dataStore.data.collect {
            prefsSnapshot = it
            uiPreferences.value = it
        }
    }
}

operator fun <T> DataStore<Preferences>.get(key: Preferences.Key<T>): T? {
    prefsSnapshot?.let { return it[key] }
    return runBlocking(Dispatchers.IO) {
        data.first()[key]
    }
}

fun <T> DataStore<Preferences>.get(
    key: Preferences.Key<T>,
    defaultValue: T,
): T {
    prefsSnapshot?.let { return it[key] ?: defaultValue }
    return runBlocking(Dispatchers.IO) {
        data.first()[key] ?: defaultValue
    }
}

fun <T> preference(
    context: Context,
    key: Preferences.Key<T>,
    defaultValue: T,
) = ReadOnlyProperty<Any?, T> { _, _ -> context.dataStore[key] ?: defaultValue }

inline fun <reified T : Enum<T>> enumPreference(
    context: Context,
    key: Preferences.Key<String>,
    defaultValue: T,
) = ReadOnlyProperty<Any?, T> { _, _ -> context.dataStore[key].toEnum(defaultValue) }

@Composable
fun <T> rememberPreference(
    key: Preferences.Key<T>,
    defaultValue: T,
): MutableState<T> {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()

    return remember(context, key, defaultValue) {
        val state = derivedStateOf(structuralEqualityPolicy()) {
            val prefs = uiPreferences.value
            if (prefs == null) context.dataStore[key] ?: defaultValue else prefs[key] ?: defaultValue
        }
        object : MutableState<T> {
            override var value: T
                get() = state.value
                set(value) {
                    coroutineScope.launch {
                        context.dataStore.edit {
                            it[key] = value
                        }
                    }
                }

            override fun component1() = value

            override fun component2(): (T) -> Unit = { value = it }
        }
    }
}

@Composable
inline fun <reified T : Enum<T>> rememberEnumPreference(
    key: Preferences.Key<String>,
    defaultValue: T,
): MutableState<T> {
    val stored = rememberPreference(key, defaultValue.name)
    return remember(stored, defaultValue) {
        object : MutableState<T> {
            override var value: T
                get() = stored.value.toEnum(defaultValue)
                set(value) { stored.value = value.name }

            override fun component1() = value
            override fun component2(): (T) -> Unit = { value = it }
        }
    }
}
