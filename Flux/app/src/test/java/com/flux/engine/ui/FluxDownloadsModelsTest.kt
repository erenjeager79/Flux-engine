package com.flux.engine.ui

import com.flux.engine.FluxHistoryEntry
import com.flux.engine.FluxQueuedItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P16 hosting step: downloads-list model assembly from
 * the three authoritative sources (active snapshot,
 * persisted FIFO queue, Done history). Ordering, honest
 * action flags, and stable ids are the contract — the
 * Compose screen renders exactly this list.
 */
class FluxDownloadsModelsTest {

    private fun activeSnapshot() = FluxCardSnapshot(

        id = "primary",
        state = "DOWNLOADING",
        displayName = "live.bin",
        downloadedBytes = 50L,
        totalBytes = null,
        currentBytesPerSecond = null,
        averageBytesPerSecond = null,
        stableBytesPerSecond = null,
        activeWorkers = 4,
        canPause = true,
        canResume = false,
        canCancel = true,
        canRetry = false,
        canOpen = false
    )

    private fun historyEntry(name: String, at: Long) =
        FluxHistoryEntry(

            url = "https://cdn.example.com/$name",
            displayName = name,
            bytes = 2048L,
            sha256 = "a".repeat(64),
            completedAtMillis = at
        )

    @Test
    fun emptySourcesYieldEmptyList() {

        assertTrue(
            FluxDownloadsModels.build(
                null, emptyList(), emptyList()
            ).isEmpty()
        )
    }

    @Test
    fun activeSnapshotBecomesFirstCard() {

        val models = FluxDownloadsModels.build(
            activeSnapshot(), emptyList(), emptyList()
        )

        assertEquals(1, models.size)
        assertEquals("primary", models[0].id)
        assertEquals("Downloading", models[0].stateLabel)
        assertTrue(models[0].canPause)
        assertTrue(models[0].canCancel)
    }

    @Test
    fun queuedItemsKeepFifoOrderWithCancelOnly() {

        val queued = listOf(

            FluxQueuedItem("https://cdn.example.com/a.bin"),
            FluxQueuedItem("https://cdn.example.com/b.bin")
        )

        val models = FluxDownloadsModels.build(
            null, queued, emptyList()
        )

        assertEquals(2, models.size)
        assertEquals("a.bin", models[0].displayName)
        assertEquals("b.bin", models[1].displayName)
        assertEquals("Queued", models[0].stateLabel)
        assertTrue(models[0].canCancel)
        assertFalse(models[0].canPause)
        assertFalse(models[0].canResume)
        assertFalse(models[0].canOpen)
    }

    @Test
    fun historyIsNewestFirstAndComplete() {

        val history = listOf(

            historyEntry("old.bin", 1000L),
            historyEntry("new.bin", 2000L)
        )

        val models = FluxDownloadsModels.build(
            null, emptyList(), history
        )

        assertEquals(2, models.size)
        assertEquals("new.bin", models[0].displayName)
        assertEquals("old.bin", models[1].displayName)
        assertEquals("Completed", models[0].stateLabel)
        assertEquals(2048L, models[0].downloadedBytes)
        assertEquals(2048L, models[0].totalBytes)
        assertFalse(models[0].canCancel)
        assertFalse(models[0].canOpen)
        // Owner round 7: Done cards grant delete-from-storage.
        assertTrue(models[0].canDelete)
    }

    @Test
    fun combinedOrderIsActiveThenQueuedThenDone() {

        val models = FluxDownloadsModels.build(

            activeSnapshot(),

            listOf(
                FluxQueuedItem("https://cdn.example.com/q.bin")
            ),

            listOf(historyEntry("done.bin", 3000L))
        )

        assertEquals(
            listOf("Downloading", "Queued", "Completed"),
            models.map { it.stateLabel }
        )

        // Ids are stable for the same underlying item and
        // unique across the three sources.
        assertEquals(
            FluxDownloadsModels.queuedId(
                "https://cdn.example.com/q.bin"
            ),
            models[1].id
        )
        assertEquals(
            3,
            models.map { it.id }.toSet().size
        )
    }
}
