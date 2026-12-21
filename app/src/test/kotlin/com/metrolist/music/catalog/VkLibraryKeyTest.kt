package com.metrolist.music.catalog

import org.junit.Assert.*
import org.junit.Test

class VkLibraryKeyTest {
    @Test fun likesAndLegacyOwnersStayWithTheirVkLogin() {
        val first = VkLibraryKey.scope("27")
        val second = VkLibraryKey.scope("72")
        val owner = VkLibraryKey.ownerTag(first)
        assertEquals("VK@27", owner)
        assertEquals("VK", VkLibraryKey.ownerForSession("VK", owner, first))
        assertEquals("VK", VkLibraryKey.ownerForSession(owner, null, first))
        assertNotEquals("VK", VkLibraryKey.ownerForSession("VK", owner, second))
        assertNotEquals("VK", VkLibraryKey.ownerForSession(owner, null, second))
        assertEquals("SPOTIFY", VkLibraryKey.ownerForSession("SPOTIFY", owner, second))
        assertEquals("LOCAL", VkLibraryKey.ownerForSession("LOCAL", owner, first))
    }

    @Test fun roomAndRotatingAccessKeysReferToOneTrack() {
        assertEquals("-47_81", VkLibraryKey.base("mfb:src:VK:-47_81_old_private_suffix"))
        assertEquals("-47_81", VkLibraryKey.base("src:VK:-47_81_changed"))
        assertEquals("12_45", VkLibraryKey.base("src:VK:12_45"))
        assertNotEquals(VkLibraryKey.base("src:VK:12_45"), VkLibraryKey.base("src:VK:13_45"))
    }

    @Test fun anotherAccountCannotHideThisAccountsLikes() {
        assertEquals("v1:27:", VkLibraryKey.scope("27"))
        assertNotEquals(VkLibraryKey.scope("27"), VkLibraryKey.scope("72"))
        assertEquals("v1:local:", VkLibraryKey.scope(null))
        assertEquals("v1:local:", VkLibraryKey.scope("1:other"))
    }

    @Test fun changedAccessKeysAndReverseCopiesUseTheSameAccount() {
        val saved = mapOf("-9_45_old_key" to "576_24", "-9_45_other" to "720_82", "bad" to "576_24")
        assertEquals(setOf("576_24"), VkLibraryKey.counterparts("-9_45", "v1:576:", saved))
        assertEquals(setOf("-9_45"), VkLibraryKey.counterparts("576_24", "v1:576:", saved))
        assertTrue(VkLibraryKey.counterparts("576_24", "v1:720:", saved).isEmpty())
        assertTrue(VkLibraryKey.counterparts("-9_45", "v1:local:", saved).isEmpty())
    }

    @Test fun syncTreatsCopiesAndOriginalAsOneTrackOnlyForTheirOwner() {
        val groups = VkLibraryKey.copyGroups("v1:27:", mapOf(
            "-44_56_old" to "27_5", "-44_56_new" to "27_6", "27_5_key" to "27_7",
            "-44_56_another" to "72_8", "27_7" to "27_5",
        ))
        assertEquals(setOf("-44_56", "27_5", "27_6", "27_7"), groups.keys)
        assertEquals(1, groups.values.distinct().size)
        assertEquals(groups["-44_56"], groups["27_7"])
        assertNull(groups["72_8"])
    }

    @Test fun removingACopyBlocksItsOriginalAndRestoringItReleasesBoth() {
        val live = VkExclusionIndex.read("v1:27:", emptyMap<String, String>())
        val hidden = live.exclude("mfb:src:VK:27_12_access", "Трек", mapOf("-9_45_key" to "27_12"))
        val key = hidden.keyFor("src:VK:-9_45_next")
        assertEquals("v1:27:27_12", key)
        assertEquals("Трек", hidden.entries[key])
        val restored = hidden.restore(requireNotNull(key))
        assertTrue(restored.entries.isEmpty())
        assertNull(restored.keyFor("src:VK:27_12"))
        assertNull(restored.keyFor("src:VK:-9_45_key"))
    }

    @Test fun staleAliasesAndUnrelatedLoginsCannotHideSongs() {
        val xml = mapOf("version" to 1, "v1:27:-5_9" to "One", "v1:72:-5_8" to "Two",
            "alias:v1:27:27_18" to "v1:27:-5_9", "alias:v1:27:27_20" to "v1:72:-5_8",
            "alias:v1:27:27_21" to "v1:27:27_18", "v1:27:3_7_private" to "Bad")
        val view = VkExclusionIndex.read("v1:27:", xml)
        assertEquals(1, view.entries.size)
        assertEquals("v1:27:-5_9", view.keyFor("src:VK:27_18"))
        assertNull(view.keyFor("src:VK:27_20"))
        assertNull(view.keyFor("src:VK:27_21"))
        assertNull(view.keyFor("src:VK:-5_8"))
    }

    @Test fun nonVkAndMalformedIdsStayOut() {
        listOf("", "src:VK:45", "mfb:spotify:123", "src:VK:0_1", "src:VK:1_0",
            "mfb:src:VK:1_-3", "src:VK:-_12", "src:VK:42_a", "src:VK:1_2xx",
            "src:YOUTUBE:13_7", "1_2").forEach { assertNull(it, VkLibraryKey.base(it)) }
    }

    @Test fun restoringReleasesLinkedOriginalsAndCopiesViaAliasesAndOwnedSavedLinks() {
        val xml = mapOf(
            "version" to 1,
            "v1:27:10_1" to "First",
            "alias:v1:27:27_3" to "v1:27:10_1",
            "v1:27:27_2" to "Second",
            "v1:27:72_9" to "Foreign copy",
        )
        val saved = mapOf("27_3_k" to "27_2_k", "27_3_other" to "72_9_k")
        val view = VkExclusionIndex.read("v1:27:", xml)

        for (start in listOf("v1:27:10_1", "v1:27:27_3", "v1:27:27_2")) {
            val restored = view.restore(start, saved)
            assertEquals(setOf("v1:27:72_9"), restored.entries.keys)
            assertTrue(restored.aliases.isEmpty())
            assertNull(restored.keyFor("src:VK:10_1"))
            assertNull(restored.keyFor("src:VK:27_3"))
            assertNull(restored.keyFor("src:VK:27_2"))
            assertEquals("v1:27:72_9", restored.keyFor("src:VK:72_9"))
        }

        val chain = view.restore("v1:27:27_5", mapOf("27_3_k" to "27_2_k", "27_2_a" to "27_4_b", "27_4_c" to "27_5_d"))
        assertEquals(setOf("v1:27:72_9"), chain.entries.keys)
        assertTrue(chain.aliases.isEmpty())

        assertSame(view, view.restore("v1:72:10_1", saved))
        assertSame(view, view.restore("v1:27:10_1_k", saved))

        val local = VkExclusionIndex.read("v1:local:", mapOf(
            "v1:local:10_1" to "First",
            "alias:v1:local:27_3" to "v1:local:10_1",
            "v1:local:27_2" to "Second",
        ))
        val localRestored = local.restore("v1:local:10_1", saved)
        assertEquals(setOf("v1:local:27_2"), localRestored.entries.keys)
        assertTrue(localRestored.aliases.isEmpty())
    }

    @Test fun writeToRemovesStaleAndConflictingAliasesWhileKeepingOtherScopes() {
        val disk = mutableMapOf<String, Any>(
            "version" to 1,
            "v1:27:5_6" to 1,
            "v1:27:-47_81" to "Orig",
            "v1:27:12_7" to "Separate",
            "alias:v1:27:12_7" to "v1:27:-47_81",
            "alias:v1:27:27_33" to "v1:27:-47_81",
            "alias:v1:27:27_44" to "v1:27:999_999",
            "alias:v1:27:27_55" to "v1:72:-47_81",
            "alias:v1:27:27_66_key" to "v1:27:-47_81",
            "alias:v1:27:27_77" to "v1:27:27_33",
            "v1:27:-47_81_key" to "Bad key",
            "v1:27:01_2" to "Leading zero",
            "alias:alias:v1:27:27_88" to "v1:27:-47_81",
            "v1:72:-47_81" to "Other account",
            "alias:v1:72:72_1" to "v1:72:-47_81",
            "v1:270:1_2" to "Prefix collision",
        )
        val view = VkExclusionIndex.read("v1:27:", disk)
        val restored = view.restore("v1:27:12_7")
        restored.writeTo(disk, disk::remove, disk::put)

        assertFalse(disk.containsKey("v1:27:12_7"))
        assertFalse(disk.containsKey("alias:v1:27:12_7"))
        assertFalse(disk.containsKey("alias:v1:27:27_44"))
        assertFalse(disk.containsKey("alias:v1:27:27_55"))
        assertFalse(disk.containsKey("alias:v1:27:27_66_key"))
        assertFalse(disk.containsKey("alias:v1:27:27_77"))
        assertFalse(disk.containsKey("v1:27:-47_81_key"))
        assertFalse(disk.containsKey("v1:27:01_2"))
        assertEquals(1, disk["version"])
        assertEquals(1, disk["v1:27:5_6"])
        assertEquals("v1:27:-47_81", disk["alias:alias:v1:27:27_88"])
        assertEquals("Other account", disk["v1:72:-47_81"])
        assertEquals("v1:72:-47_81", disk["alias:v1:72:72_1"])
        assertEquals("Prefix collision", disk["v1:270:1_2"])

        val reloaded = VkExclusionIndex.read("v1:27:", disk)
        assertEquals(setOf("v1:27:-47_81"), reloaded.entries.keys)
        assertNull(reloaded.keyFor("src:VK:12_7"))
        assertEquals("v1:27:-47_81", reloaded.keyFor("src:VK:27_33"))
    }

    @Test fun unlikingAGroupMergesOfflineEntriesAndRepointsAliasesWithoutChains() {
        val xml = mapOf(
            "version" to 1,
            "v1:27:-47_81" to "Orig",
            "alias:v1:27:27_10" to "v1:27:-47_81",
            "v1:27:27_20" to "Copy",
            "alias:v1:27:27_25" to "v1:27:27_20",
            "v1:27:55_66" to "Unrelated",
            "alias:v1:27:27_99" to "v1:27:55_66",
            "v1:27:72_88" to "Foreign",
        )
        val saved = mapOf("-47_81_new" to "27_20_new", "-47_81_old" to "27_30", "-47_81_other" to "72_88")
        val view = VkExclusionIndex.read("v1:27:", xml)
        val merged = view.exclude("src:VK:27_20_third", "Copy", saved)
        val disk = xml.toMutableMap<String, Any>()
        merged.writeTo(disk, disk::remove, disk::put)
        val reloaded = VkExclusionIndex.read("v1:27:", disk)

        assertEquals(3, reloaded.entries.size)
        for (hit in listOf("src:VK:-47_81", "src:VK:27_10", "src:VK:27_20", "src:VK:27_25", "src:VK:27_30")) {
            assertEquals("v1:27:27_20", reloaded.keyFor(hit))
        }
        assertEquals("v1:27:55_66", reloaded.keyFor("src:VK:27_99"))
        assertEquals("v1:27:72_88", reloaded.keyFor("src:VK:72_88"))
        for ((alias, target) in reloaded.aliases) {
            assertFalse(alias in reloaded.entries)
            assertTrue(target in reloaded.entries)
        }
        assertSame(reloaded, reloaded.exclude("src:VK:27_30_other", "Copy", saved))
    }
}
