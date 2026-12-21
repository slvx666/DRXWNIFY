package com.metrolist.music.viewmodels

import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.util.zip.CRC32
import java.util.zip.CheckedInputStream
import java.util.zip.ZipFile

/**
 * Everything lives under the app's private no-backup directory, on the same
 * filesystem as its database. No live file is opened for writing during extraction.
 */
internal class BackupStaging(parent: File) : Closeable {
    private val dir = Files.createTempDirectory(parent.toPath(), "profile-").toFile()
    private var keepForRecovery = false

    fun file(name: String): File = dir.resolve(name)

    fun unpack(input: InputStream, settings: String, database: String): Map<String, File> {
        val archive = file("input.zip")
        archive.outputStream().use { input.copyTo(it) }
        val files = linkedMapOf<String, File>()
        // ZipFile requires a complete central directory, even if a truncated stream
        // happened to contain both the database and settings.
        ZipFile(archive).use { zip ->
            val entries = zip.entries()
            val buffer = ByteArray(64 * 1024)
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                if (entry.isDirectory) continue
                val name = entry.name
                if (name != settings && name != database) {
                    if (!name.startsWith("shared_prefs/") && !name.startsWith("covers/")) continue
                    val leaf = name.substringAfter('/')
                    require(leaf.isNotBlank() && leaf != "." && leaf != "..")
                    require(leaf.none { it == '/' || it == '\\' || it == '\u0000' || it == ':' })
                    if (name.startsWith("shared_prefs/")) require(leaf.endsWith(".xml"))
                }
                check(name !in files && entry.size >= 0)
                val target = file(name)
                val parent = checkNotNull(target.parentFile)
                check(parent.isDirectory || parent.mkdirs())
                val crc = CRC32()
                var size = 0L
                CheckedInputStream(zip.getInputStream(entry), crc).use { source ->
                    target.outputStream().buffered().use { out ->
                        while (true) {
                            val count = source.read(buffer)
                            if (count < 0) break
                            size += count
                            check(size <= entry.size)
                            out.write(buffer, 0, count)
                        }
                    }
                }
                check(size == entry.size && crc.value == entry.crc)
                files[name] = target
            }
        }
        check(files.getValue(database).length() > 0)
        check(settings in files)
        archive.delete()
        return files
    }

    /**
     * A missing account file means the backup predates that feature. Move the
     * previous file aside with the rest of the profile so it cannot leak across
     * accounts. Every move is reversible until the final operation succeeds.
     */
    fun install(
        targets: Map<File, File?>,
        before: () -> Unit = {},
        finish: () -> Unit = {},
    ) {
        for ((target, source) in targets) {
            require(source == null || source.isFile)
            val parent = checkNotNull(target.parentFile)
            check(parent.isDirectory || parent.mkdirs())
            require(!target.exists() || target.isFile)
        }
        val moved = mutableListOf<Pair<File, File?>>()
        before()
        try {
            for ((target, source) in targets) {
                val old = if (target.exists()) file("previous-${moved.size}") else null
                if (old != null) move(target, old)
                moved.add(target to old)
                if (source != null) move(source, target)
            }
            finish()
        } catch (failure: Throwable) {
            for ((target, old) in moved.asReversed()) {
                try {
                    if (old == null) Files.deleteIfExists(target.toPath()) else move(old, target)
                } catch (rollback: Throwable) {
                    keepForRecovery = true
                    failure.addSuppressed(rollback)
                }
            }
            throw failure
        }
    }

    private fun move(from: File, to: File) {
        Files.move(from.toPath(), to.toPath(), ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
    }

    override fun close() {
        if (!keepForRecovery) dir.deleteRecursively()
    }
}
