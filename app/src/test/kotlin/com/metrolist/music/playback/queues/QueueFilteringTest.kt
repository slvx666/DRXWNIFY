package com.metrolist.music.playback.queues

import org.junit.Assert.assertEquals
import org.junit.Test

class QueueFilteringTest {
    @Test
    fun keepsSelectedRowAfterEarlierRowsAreRemoved() {
        assertEquals(FilteredQueue(listOf("b", "c"), 1, true), filterQueue(listOf("a", "b", "c"), 2) { it != "a" })
    }

    @Test
    fun selectedRowRemovedMovesToNextRemainingRow() {
        assertEquals(FilteredQueue(listOf("a", "c"), 1, false), filterQueue(listOf("a", "b", "c"), 1) { it != "b" })
    }

    @Test
    fun selectedLastRowRemovedFallsBackToPrevious() {
        assertEquals(FilteredQueue(listOf("a", "b"), 1, false), filterQueue(listOf("a", "b", "c"), 2) { it != "c" })
    }

    @Test
    fun allRowsRemovedHasSafeIndex() {
        assertEquals(FilteredQueue(emptyList<String>(), 0, false), filterQueue(listOf("a"), 0) { false })
    }
}
