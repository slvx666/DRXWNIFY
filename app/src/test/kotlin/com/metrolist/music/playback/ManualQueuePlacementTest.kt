package com.metrolist.music.playback

import org.junit.Assert.assertEquals
import org.junit.Test

class ManualQueuePlacementTest {
    @Test
    fun automaticTracksLeaveTheFirstManualSlotFree() {
        assertEquals(ManualQueuePlacement(0, "queued"), manualQueuePlacement(listOf(null, null), listOf("queued"), false))
    }

    @Test
    fun appendGoesAfterAllManualTracksAndBeforeSuggestions() {
        assertEquals(
            ManualQueuePlacement(2, "album track"),
            manualQueuePlacement(listOf("first", "second", null), listOf("album track"), false),
        )
    }

    @Test
    fun playNextLeavesTheContinuationOfTheExistingManualTail() {
        assertEquals(
            ManualQueuePlacement(2, "playlist track"),
            manualQueuePlacement(listOf("first", "playlist track", null), listOf("play next"), true),
        )
    }
}
