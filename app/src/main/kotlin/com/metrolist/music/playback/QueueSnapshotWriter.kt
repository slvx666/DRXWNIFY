package com.metrolist.music.playback

import android.util.AtomicFile
import java.io.File
import java.io.ObjectOutputStream
import java.io.Serializable
import java.util.concurrent.atomic.AtomicLong

/** Serializes queue snapshots and prevents an older asynchronous save overwriting a newer one. */
internal class QueueSnapshotWriter(private val directory: File) {
    data class Failure(val name: String, val error: Throwable)

    private val sequence = AtomicLong()
    private val lock = Any()
    private var lastWritten = 0L

    fun nextSequence(): Long = sequence.incrementAndGet()

    fun write(version: Long, values: List<Pair<String, Serializable>>): List<Failure> = synchronized(lock) {
        if (version <= lastWritten) return@synchronized emptyList()
        val failures = mutableListOf<Failure>()
        values.forEach { (name, value) ->
            runCatching { writeFile(name, value) }.onFailure { failures.add(Failure(name, it)) }
        }
        lastWritten = version
        failures
    }

    private fun writeFile(name: String, value: Serializable) {
        val file = AtomicFile(directory.resolve(name))
        val stream = file.startWrite()
        try {
            val writer = ObjectOutputStream(stream)
            writer.writeObject(value)
            writer.flush()
            file.finishWrite(stream)
        } catch (error: Throwable) {
            file.failWrite(stream)
            throw error
        }
    }
}
