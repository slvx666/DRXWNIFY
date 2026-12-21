package com.metrolist.music.ui.component

import com.metrolist.music.lyrics.LyricsEntry
import org.junit.Assert.assertEquals
import org.junit.Test

class LyricsAnchorTest {
    private fun line(i: Int) = LyricsListItem.Line(i, LyricsEntry(i * 1000L, "line"))

    @Test fun skippedBlankTimestampsStayAtPreviousVerse() {
        val rows = listOf(line(1), line(2), line(5))
        assertEquals(0, rows.anchorForLine(0))
        assertEquals(1, rows.anchorForLine(3))
        assertEquals(1, rows.anchorForLine(4))
        assertEquals(2, rows.anchorForLine(5))
        assertEquals(2, rows.anchorForLine(6))
    }

    @Test fun intervalRemainsVisibleUntilNextVerse() {
        val rows = listOf(line(1), line(2), LyricsListItem.Indicator(3, 8000, 3000, 11000, null), line(11))
        for (i in 3..10) assertEquals(2, rows.anchorForLine(i))
        assertEquals(3, rows.anchorForLine(11))
    }
}
