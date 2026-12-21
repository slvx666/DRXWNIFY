package com.metrolist.music.playback.datasource

import java.util.concurrent.*
import org.junit.Assert.*
import org.junit.Test

class HlsPreparationTest {
    @Test fun cancellingPreparationClosesOnlyItsOwnCalls() {
        val client = okhttp3.OkHttpClient()
        val request = okhttp3.Request.Builder().url("https://example.invalid/segment").build()
        val active = client.newCall(request)
        val unrelated = client.newCall(request)
        val group = HlsCalls()
        group.run(active) {
            group.cancel()
            assertTrue(active.isCanceled())
            assertFalse(unrelated.isCanceled())
        }
        try {
            group.run(unrelated) { fail("late request started after cancellation") }
            fail("cancelled group accepted work")
        } catch (_: java.io.InterruptedIOException) {
            assertFalse(unrelated.isCanceled())
        }
    }

    @Test fun stalledPlaylistReleasesReaderAndAllowsRetry() {
        val pool = Executors.newSingleThreadExecutor()
        try {
            val loader = HlsPreparation<Int>(pool)
            val gate = CountDownLatch(1)
            try {
                loader.load("song", 100) { gate.await(); 1 }
                fail("stalled playlist returned")
            } catch (_: HlsStartupTimeout) {
                assertEquals(2, loader.load("song", 2000) { 2 })
            } finally { gate.countDown() }
        } finally { pool.shutdownNow() }
    }

    @Test fun secondReaderSharesWorkAndCanLeaveIndependently() {
        val pool = Executors.newFixedThreadPool(3)
        val gate = CountDownLatch(1)
        try {
            val loader = HlsPreparation<Int>(pool)
            val started = CountDownLatch(1)
            val first = pool.submit<Int> {
                loader.load("song", 3000) { started.countDown(); gate.await(); 42 }
            }
            assertTrue(started.await(2, TimeUnit.SECONDS))
            try {
                loader.load("song", 100) { error("duplicate load") }
                fail("expected timeout")
            } catch (_: HlsStartupTimeout) {
                gate.countDown()
                assertEquals(42, first.get(2, TimeUnit.SECONDS).toInt())
            }
        } finally { gate.countDown(); pool.shutdownNow() }
    }
}
