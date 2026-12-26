package com.looker.droidify.utility

import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ProgressInputStreamTest {

    @Test
    fun `eof -1 does not decrement reported count and throttling coalesces rapid reads`() {
        val payload = ByteArray(100) { 1 }
        val reported = mutableListOf<Long>()
        val stream = ByteArrayInputStream(payload).getProgress(minIntervalNanos = 1_000_000_000L) {
            reported += it
        }

        val buf = ByteArray(25)
        while (stream.read(buf) != -1) {
            // Drain stream in 4 chunks
        }
        stream.close()

        assertTrue(reported.isNotEmpty())
        assertEquals(100L, reported.last())
        assertTrue(reported.size <= 2, "Expected throttled callbacks, got $reported")
    }
}
