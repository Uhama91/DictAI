package com.kafkasl.phonewhisper

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class LivePreviewPipelineTest {
    @Test fun `burst of rapid emissions coalesces to latest snapshot off caller thread`() {
        val delivered = CopyOnWriteArrayList<String>()
        val transformThreads = CopyOnWriteArrayList<String>()
        val latch = CountDownLatch(1)
        val callerThread = Thread.currentThread().name

        val pipeline = LivePreviewPipeline<String>(
            coalesceMs = 60L,
            transform = { committed, tentative ->
                transformThreads.add(Thread.currentThread().name)
                "$committed|$tentative"
            },
            deliver = { value ->
                delivered.add(value)
                if (value == "final|ten") latch.countDown()
            },
        )
        try {
            repeat(9) { i -> pipeline.submit("part$i", "t$i") }
            pipeline.submit("final", "ten")
            assertTrue("Expected coalesced delivery", latch.await(2, TimeUnit.SECONDS))
            Thread.sleep(100)
            assertEquals("final|ten", delivered.last())
            assertTrue("Expected coalescing (< 5 deliveries), got ${delivered.size}", delivered.size <= 4)
            assertTrue("Transform must run off caller thread", transformThreads.all { it != callerThread })
        } finally {
            pipeline.close()
        }
    }

    @Test fun `cancel suppresses pending delivery`() {
        val delivered = CopyOnWriteArrayList<String>()
        val pipeline = LivePreviewPipeline<String>(
            coalesceMs = 80L,
            transform = { c, t -> "$c $t" },
            deliver = { delivered.add(it) },
        )
        try {
            pipeline.submit("should", "not arrive")
            pipeline.cancel()
            Thread.sleep(180)
            assertTrue("No delivery expected after cancel, got $delivered", delivered.isEmpty())
        } finally {
            pipeline.close()
        }
    }
}
