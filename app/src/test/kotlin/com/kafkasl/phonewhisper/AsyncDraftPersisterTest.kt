package com.kafkasl.phonewhisper

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class AsyncDraftPersisterTest {
    @Test fun `debounces rapid draft saves to latest payload off caller thread`() {
        val written = CopyOnWriteArrayList<String>()
        val threads = CopyOnWriteArrayList<String>()
        val latch = CountDownLatch(1)
        val callerThread = Thread.currentThread().name

        val persister = AsyncDraftPersister<String>(
            debounceMs = 80L,
            writer = { payload ->
                threads.add(Thread.currentThread().name)
                written.add(payload)
                if (payload == "v5") latch.countDown()
            },
        )
        try {
            persister.schedule("v1")
            persister.schedule("v2")
            persister.schedule("v3")
            persister.schedule("v4")
            persister.schedule("v5")
            assertTrue("Expected debounced write", latch.await(2, TimeUnit.SECONDS))
            Thread.sleep(120)
            assertEquals(listOf("v5"), written.toList())
            assertTrue("Write must run off caller thread", threads.all { it != callerThread })
        } finally {
            persister.close()
        }
    }

    @Test fun `flushNow writes latest pending payload immediately and synchronously`() {
        val written = CopyOnWriteArrayList<String>()
        val persister = AsyncDraftPersister<String>(
            debounceMs = 5_000L,
            writer = { written.add(it) },
        )
        try {
            persister.schedule("draft-before-pause")
            assertTrue(written.isEmpty())
            persister.flushNow()
            assertEquals(listOf("draft-before-pause"), written.toList())
        } finally {
            persister.close()
        }
    }

    @Test fun `cancelPending prevents phantom writes after draft clear`() {
        val written = CopyOnWriteArrayList<String>()
        val persister = AsyncDraftPersister<String>(
            debounceMs = 80L,
            writer = { written.add(it) },
        )
        try {
            persister.schedule("stale-draft")
            persister.cancelPending()
            Thread.sleep(180)
            assertTrue("No write expected after cancelPending, got $written", written.isEmpty())
        } finally {
            persister.close()
        }
    }
}
