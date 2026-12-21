package com.metrolist.music.playback.datasource

import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.*
import okhttp3.Call

/** A private group per preparation, never shared with active playback or downloads. */
internal class HlsCalls {
    private val calls = ConcurrentHashMap.newKeySet<Call>()
    @Volatile var cancelled = false
        private set

    fun <T> run(call: Call, block: (Call) -> T): T {
        calls.add(call)
        try {
            if (cancelled) throw InterruptedIOException("HLS preparation cancelled")
            return block(call)
        } finally {
            calls.remove(call)
        }
    }

    fun cancel() {
        cancelled = true
        calls.forEach { it.cancel() }
    }
}

internal class HlsStartupTimeout : IOException("HLS preparation deadline exceeded")

/** Join identical playlist requests. A skipped item must not cancel another reader. */
internal class HlsPreparation<T>(private val executor: Executor) {
    private class Entry<T>(val task: FutureTask<T>, val calls: HlsCalls, var readers: Int = 0)
    private val pending = mutableMapOf<String, Entry<T>>()

    fun load(key: String, timeoutMs: Long, prepare: (HlsCalls) -> T): T {
        val entry = synchronized(pending) {
            pending.getOrPut(key) {
                val calls = HlsCalls()
                Entry(FutureTask(Callable { prepare(calls) }), calls).also { executor.execute(it.task) }
            }.also { it.readers++ }
        }
        try {
            return entry.task.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            throw HlsStartupTimeout()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw InterruptedIOException("HLS reader interrupted").apply { initCause(e) }
        } catch (e: ExecutionException) {
            val cause = e.cause
            if (cause is Error) throw cause
            throw cause as? IOException ?: IOException("HLS preparation failed", cause)
        } finally {
            val last = synchronized(pending) {
                if (--entry.readers == 0) pending.remove(key) != null else false
            }
            if (last) {
                entry.task.cancel(true)
                entry.calls.cancel()
            }
        }
    }
}
