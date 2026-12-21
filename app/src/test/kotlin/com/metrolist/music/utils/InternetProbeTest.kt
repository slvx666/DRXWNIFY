package com.metrolist.music.utils

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InternetProbeTest {
    @Test fun slowThirdHostDoesNotBlockRecovery() = runBlocking {
        val replies = Channel<Boolean>(3)
        replies.send(false)
        replies.send(true)
        assertTrue(withTimeout(1000) { firstSuccessfulProbe(replies, 3) })
    }

    @Test fun allFailedMeansOffline() = runBlocking {
        val replies = Channel<Boolean>(3)
        repeat(3) { replies.send(false) }
        assertFalse(withTimeout(1000) { firstSuccessfulProbe(replies, 3) })
    }
}
