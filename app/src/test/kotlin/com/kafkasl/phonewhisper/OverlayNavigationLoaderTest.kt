package com.kafkasl.phonewhisper

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class OverlayNavigationLoaderTest {
    @Test fun `superseding load ignores stale earlier result`() {
        val delivered = CopyOnWriteArrayList<String>()
        val firstGate = CountDownLatch(1)
        val secondDone = CountDownLatch(1)

        val loader = OverlayNavigationLoader(
            deliver = { runnable -> runnable.run() },
        )
        try {
            loader.load(
                work = {
                    firstGate.await(2, TimeUnit.SECONDS)
                    "stale"
                },
                onResult = { delivered.add(it) },
            )
            loader.load(
                work = { "fresh" },
                onResult = {
                    delivered.add(it)
                    secondDone.countDown()
                },
            )
            assertTrue(secondDone.await(2, TimeUnit.SECONDS))
            firstGate.countDown()
            Thread.sleep(100)
            assertEquals(listOf("fresh"), delivered.toList())
        } finally {
            loader.close()
        }
    }

    @Test fun `cancel suppresses in-flight navigation snapshot`() {
        val delivered = CopyOnWriteArrayList<String>()
        val gate = CountDownLatch(1)
        val loader = OverlayNavigationLoader(deliver = { it.run() })
        try {
            loader.load(
                work = {
                    gate.await(2, TimeUnit.SECONDS)
                    "cancelled-snapshot"
                },
                onResult = { delivered.add(it) },
            )
            loader.cancel()
            gate.countDown()
            Thread.sleep(100)
            assertTrue(delivered.isEmpty())
        } finally {
            loader.close()
        }
    }

    @Test fun `folderCounts computes all counts in a single pass over notes`() {
        val notes = listOf(
            TranscriptNote("1", "A", "body", 1L, 1L, folderId = "f1"),
            TranscriptNote("2", "B", "body", 2L, 2L, folderId = "f1"),
            TranscriptNote("3", "C", "body", 3L, 3L, folderId = "f2"),
            TranscriptNote("4", "D", "body", 4L, 4L, folderId = null),
        )
        val counts = OverlayNavigationLoader.countByFolder(notes)
        assertEquals(2, counts["f1"])
        assertEquals(1, counts["f2"])
        assertEquals(1, counts[null])
    }
}
