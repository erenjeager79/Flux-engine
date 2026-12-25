package com.flux.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Phase 9 queue persistence: FIFO order and per-item hash
 * survive a save/load cycle (process death); unsafe or
 * duplicate lines never resurrect as transfers.
 */
class FluxTransferQueueStoreTest {

    private fun tempDir(): File =
        Files.createTempDirectory("flux-queue").toFile()

    private fun sample() = listOf(
        FluxQueuedItem("https://cdn.example.com/a/file.bin"),
        FluxQueuedItem(
            "https://cdn.example.com/b/file.bin?x=1&y=2",
            "a".repeat(64)
        ),
        FluxQueuedItem("https://cdn.example.com/c.bin")
    )

    @Test
    fun roundTripPreservesFifoOrderAndHash() {

        val dir = tempDir()
        val items = sample()

        FluxTransferQueueStore.save(dir, items)
        val loaded = FluxTransferQueueStore.load(dir)

        assertEquals(items, loaded)
    }

    @Test
    fun missingFileLoadsEmpty() {

        assertTrue(
            FluxTransferQueueStore.load(tempDir()).isEmpty()
        )
    }

    @Test
    fun emptyQueueRoundTrips() {

        val dir = tempDir()

        FluxTransferQueueStore.save(dir, emptyList())

        assertTrue(FluxTransferQueueStore.load(dir).isEmpty())
    }

    @Test
    fun malformedHeaderLoadsEmpty() {

        val dir = tempDir()
        File(
            dir,
            FluxTransferQueueStore.FILE_NAME
        ).writeText("nonsense\nitem=https%3A%2F%2Fx.example%2Ff\n")

        assertTrue(FluxTransferQueueStore.load(dir).isEmpty())
    }

    @Test
    fun nonHttpsDuplicatesAndBadHashDropped() {

        val dir = tempDir()

        // Store writes verbatim; load must filter.
        FluxTransferQueueStore.save(
            dir,
            listOf(
                FluxQueuedItem("http://cdn.example.com/a.bin"),
                FluxQueuedItem("https://cdn.example.com/b.bin"),
                FluxQueuedItem("https://cdn.example.com/b.bin"),
                FluxQueuedItem(
                    "https://cdn.example.com/c.bin",
                    "not-a-hash"
                ),
                FluxQueuedItem(
                    "https://user:pass@cdn.example.com/d.bin"
                )
            )
        )

        val loaded = FluxTransferQueueStore.load(dir)

        assertEquals(
            listOf(
                FluxQueuedItem("https://cdn.example.com/b.bin")
            ),
            loaded
        )
    }

    @Test
    fun clearRemovesQueue() {

        val dir = tempDir()

        FluxTransferQueueStore.save(dir, sample())
        FluxTransferQueueStore.clear(dir)

        assertTrue(FluxTransferQueueStore.load(dir).isEmpty())
    }
}
