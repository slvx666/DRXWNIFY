package com.metrolist.music.playback.queues

internal data class FilteredQueue<T>(
    val items: List<T>,
    val selectedIndex: Int,
    val keptSelection: Boolean,
)

/** Preserve the selected row even when earlier rows are filtered out. */
internal fun <T> filterQueue(items: List<T>, selectedIndex: Int, keep: (T) -> Boolean): FilteredQueue<T> {
    val filtered = ArrayList<T>(items.size)
    var before = 0
    var selectedKept = false
    items.forEachIndexed { index, item ->
        if (keep(item)) {
            if (index < selectedIndex) before++
            if (index == selectedIndex) selectedKept = true
            filtered.add(item)
        }
    }
    return FilteredQueue(filtered, before.coerceAtMost((filtered.size - 1).coerceAtLeast(0)), selectedKept)
}
