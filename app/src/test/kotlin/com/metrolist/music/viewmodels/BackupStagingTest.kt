package com.metrolist.music.viewmodels

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BackupStagingTest {
    @get:Rule val folder = TemporaryFolder()

    private fun archive(vararg names: String): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            names.forEach {
                zip.putNextEntry(ZipEntry(it))
                zip.write("new-$it".toByteArray())
                zip.closeEntry()
            }
        }
        return bytes.toByteArray()
    }

    private fun read(stage: BackupStaging, bytes: ByteArray) =
        stage.unpack(ByteArrayInputStream(bytes), "settings.preferences_pb", "song.db")

    @Test
    fun onlyInstallsValidatedFilesAndRetiresAbsentOldAccountData() {
        val live = folder.newFolder("live")
        val song = File(live, "song.db").apply { writeText("old") }
        val vk = File(live, "vk_library_exclusions.xml").apply { writeText("old account") }
        val playlist = File(live, "covers/one.jpg")
        BackupStaging(folder.root).use { stage ->
            val extracted = read(stage, archive("song.db", "settings.preferences_pb", "covers/one.jpg", "ignored"))
            assertEquals(3, extracted.size)
            assertEquals("old", song.readText())
            assertEquals("old account", vk.readText())
            stage.install(linkedMapOf(song to extracted.getValue("song.db"), vk to null, playlist to extracted.getValue("covers/one.jpg")))
        }
        assertEquals("new-song.db", song.readText())
        assertFalse(vk.exists())
        assertEquals("new-covers/one.jpg", playlist.readText())
        assertEquals(listOf("live"), folder.root.list()?.toList())
    }

    @Test
    fun lateFailureRollsBackDbSettingsAndBothPresentAndAbsentXml() {
        val live = folder.newFolder("live")
        val db = File(live, "song.db").apply { writeText("old DB") }
        val settings = File(live, "settings.preferences_pb").apply { writeText("old prefs") }
        val vk = File(live, "vk_saved_tracks.xml").apply { writeText("old VK") }
        val newlyAdded = File(live, "like_owners.xml")
        val failure = runCatching {
            BackupStaging(folder.root).use { stage ->
                val extracted = read(stage, archive("song.db", "settings.preferences_pb", "shared_prefs/like_owners.xml"))
                stage.install(linkedMapOf(
                    db to extracted.getValue("song.db"),
                    vk to null,
                    newlyAdded to extracted.getValue("shared_prefs/like_owners.xml"),
                    settings to extracted.getValue("settings.preferences_pb"),
                ), finish = {
                    assertTrue(newlyAdded.exists())
                    assertEquals("new-settings.preferences_pb", settings.readText())
                    error("failure after last move")
                })
            }
        }.exceptionOrNull()
        assertEquals("failure after last move", failure?.message)
        assertEquals("old DB", db.readText())
        assertEquals("old prefs", settings.readText())
        assertEquals("old VK", vk.readText())
        assertFalse(newlyAdded.exists())
        assertEquals(listOf("live"), folder.root.list()?.toList())
    }

    @Test
    fun rejectsTruncatedIncompleteAndNestedEntriesBeforeAnyInstall() {
        val valid = archive("settings.preferences_pb", "song.db")
        val bad = listOf(
            valid.copyOf(valid.size - 14),
            archive("settings.preferences_pb"),
            archive("song.db"),
            archive("song.db", "settings.preferences_pb", "covers/../out.jpg"),
            archive("song.db", "settings.preferences_pb", "shared_prefs/more/data.xml"),
            archive("settings.preferences_pb", "song.db", "shared_prefs/not-xml.bak"),
        )
        for (bytes in bad) {
            assertTrue(runCatching { BackupStaging(folder.root).use { read(it, bytes) } }.isFailure)
            assertTrue(folder.root.list().isNullOrEmpty())
        }
    }
}
