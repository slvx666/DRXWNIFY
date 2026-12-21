package com.metrolist.music.portrait

import org.junit.Assert.*
import org.junit.Test

class ReleaseMatchTest {
    @Test fun exactRelease() {
        assertTrue(sameRelease(".m0lly", ".pig", ".m0lly", ".pig - EP"))
        assertTrue(sameRelease(".m0lly", "SKVLLCRVSH", "Cynthoni, onumi & .m0lly", "SKVLLCRVSH - Single"))
        assertFalse(sameRelease(".m0lly", ".pig", "Molly", ".pig - EP"))
        assertFalse(sameRelease(".m0lly", ".pig", ".m0lly", ".pig (Remix)"))
    }

    @Test fun inheritedStyles() {
        val tags = listOf("Doomgaze", "Post-Rock", "Shoegaze")
        assertEquals(tags, albumTags(emptyList(), tags))
        assertEquals(tags + "Alternative", albumTags(listOf("Alternative"), tags))
        assertEquals(tags, albumTags(listOf("Doomgaze"), tags))
    }

    @Test fun releaseSpecificTagsWin() {
        val own = listOf("Acoustic", "Folk")
        assertEquals(own, albumTags(own, listOf("Death Metal")))
        assertEquals(emptyList<String>(), albumTags(emptyList(), emptyList()))
    }

    @Test fun noPlaceholderGenres() {
        assertNull(storeGenre("Music"))
        assertNull(storeGenre(" Other "))
        assertEquals("Electronic", storeGenre("Electronic"))
        assertFalse(sameRelease(".m0lly", "concrete", "M0LLY", "concrete"))
    }

    @Test fun repeatedStylesOnly() {
        val releases = listOf("Hardcore", "Dubstep", "Dance", "Dubstep", "Hardcore", "Rock", "Rock", "Pop")
        assertEquals(listOf("Hardcore", "Dubstep", "Electronic"), recurringGenres("Electronic", releases))
        assertEquals(listOf("Rock"), recurringGenres("Rock", listOf("Blues")))
        assertTrue(recurringGenres(null, listOf("Dance")).isEmpty())
    }

    @Test fun releaseSubgenresBeforeCategories() {
        val styles = listOf("Atmospheric Black Metal", "Blackgaze", "Post-Black Metal", "Post-Metal", "Post-Rock")
        assertEquals(styles, specificGenres(listOf("Metal", "Modern Metal", "Heavy Metal") + styles))
        assertEquals(listOf("Hardcore", "Rock"), specificGenres(listOf("Rock", "Hardcore", "Rock")))
    }

    @Test fun sameNameNeedsIndependentMatches() {
        val known = listOf("Monocarcass", "Hollow Tape 666", "Ashtray")
        assertEquals(2, matchingReleases(known, listOf("MONOCARCASS", "Ashtray - Single")))
        assertEquals(1, matchingReleases(known, listOf("Ashtray", "Ashtray - Single", "Ashtray - EP")))
        assertEquals(0, matchingReleases(known, listOf("Ashtray (Remix)")))
        assertEquals(listOf("Alternative Rap", "Hip-Hop"), recurringGenres("Hip-Hop/Rap", listOf("Alternative Rap", "Alternative Rap", "Hip-Hop", "Rap")))
    }
}
