/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.catalog

import android.content.Context
import timber.log.Timber
import java.io.File

/**
 * Every heart the listener presses in the app, with its exact time: the only trustworthy answer to
 * "what was liked this month".
 *
 * A song's saved like date can't answer it: syncs and full reads of an account rewrote it many
 * times ("now" for hundreds of old likes), and the accounts' own "added at" is just as unreliable
 * (moving local likes into Spotify saved them there anew). So the month's "top by likes" counts
 * only what is written here, and only for a period the journal covers from its start; before the
 * journal existed there is simply no such page (nothing made up). Started 2026-12-01.
 *
 * Written from [com.metrolist.music.db.entities.SongEntity.toggleLike], which only the listener's
 * own actions call (the player's heart, the menus, the notification), never a sync.
 */
object LikeJournal {
    private const val FILE = "like_journal.tsv"

    /** A period counts as covered when the journal started at most this long after its start. */
    private const val GRACE_MS = 2L * 24 * 60 * 60 * 1000

    @Volatile private var file: File? = null
    @Volatile private var startMs: Long = 0L
    private val lock = Any()

    fun init(context: Context) {
        val f = File(context.applicationContext.filesDir, FILE)
        synchronized(lock) {
            runCatching {
                if (!f.exists()) f.writeText("start\t${System.currentTimeMillis()}\n")
                startMs = f.bufferedReader().use { it.readLine() }
                    ?.split('\t')?.getOrNull(1)?.toLongOrNull() ?: System.currentTimeMillis()
            }.onFailure { Timber.w(it, "LikeJournal: cannot open") }
            file = f
        }
        writer.execute { logDays(f) }
    }

    /** Hearts per day (likes / unlikes) in the log: shows a day when many likes were taken back at once. */
    private fun logDays(f: File) {
        runCatching {
            val days = java.util.TreeMap<String, IntArray>()
            val fmt = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.ROOT)
            synchronized(lock) {
                f.bufferedReader().useLines { lines ->
                    lines.drop(1).forEach { line ->
                        val parts = line.split('\t')
                        val ts = parts.getOrNull(0)?.toLongOrNull() ?: return@forEach
                        val day = days.getOrPut(fmt.format(java.util.Date(ts))) { IntArray(2) }
                        if (parts.getOrNull(1) == "1") day[0]++ else day[1]++
                    }
                }
            }
            days.forEach { (day, n) -> Timber.i("LikeJournal: %s liked %d, unliked %d", day, n[0], n[1]) }
        }
    }

    /** The listener liked ([liked] true) or unliked the song [songId] just now. */
    fun record(songId: String, liked: Boolean) {
        val f = file ?: return
        if (songId.isBlank()) return
        val at = System.currentTimeMillis()
        // Off the main thread: a heart must never wait for the disk.
        writer.execute {
            synchronized(lock) {
                runCatching { f.appendText("$at\t${if (liked) 1 else 0}\t$songId\n") }
                    .onFailure { Timber.w(it, "LikeJournal: cannot write") }
            }
        }
    }

    private val writer = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "like-journal").apply { isDaemon = true } }

    /**
     * The songs liked in [fromMs]..[toMs] and still liked at its end (a like taken back the same
     * month doesn't count), or null when the journal doesn't cover the period — the caller then
     * shows nothing rather than guessing.
     */
    fun likedIn(fromMs: Long, toMs: Long): Set<String>? {
        val f = file ?: return null
        if (startMs <= 0L || startMs > fromMs + GRACE_MS) return null
        val last = HashMap<String, Boolean>()
        synchronized(lock) {
            runCatching {
                f.bufferedReader().useLines { lines ->
                    lines.drop(1).forEach { line ->
                        val parts = line.split('\t')
                        val ts = parts.getOrNull(0)?.toLongOrNull() ?: return@forEach
                        if (ts < fromMs || ts >= toMs) return@forEach
                        val id = parts.getOrNull(2)?.takeIf { it.isNotBlank() } ?: return@forEach
                        last[id] = parts.getOrNull(1) == "1"
                    }
                }
            }.onFailure { Timber.w(it, "LikeJournal: cannot read"); return null }
        }
        return last.filterValues { it }.keys
    }
}
