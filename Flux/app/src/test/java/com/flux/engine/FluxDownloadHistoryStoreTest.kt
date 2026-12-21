package com.flux.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Done-history persistence (owner round 6: background-
 * completed files had no in-app trace). Entries survive
 * relaunch, stay capped, and malformed lines are dropped
 * instead of breaking the whole record.
 */
class FluxDownloadHistoryStoreTest {

    private fun tempDir(): File =
        Files.createTempDirectory("flux-history").toFile()

    private fun entry(i: Int) = FluxHistoryEntry(
        url = "https://cdn.example.com/file$i.bin",
        displayName = "file$i.bin",
        bytes = 1000L * (i + 1),
        sha256 = "%064x".format(i + 1),
        completedAtMillis = 1700000000000L + i
    )

    @Test
    fun roundTripPreservesFields() {

        val dir = tempDir()
        val e = entry(7).copy(displayName = "My File (1).bin")

        FluxDownloadHistoryStore.append(dir, e)
        val loaded = FluxDownloadHistoryStore.load(dir)

        assertEquals(listOf(e), loaded)
    }

    @Test
    fun appendKeepsOrderAndCapsAtMax() {

        val dir = tempDir()

        repeat(FluxDownloadHistoryStore.MAX_ENTRIES + 5) {
            FluxDownloadHistoryStore.append(dir, entry(it))
        }

        val loaded = FluxDownloadHistoryStore.load(dir)

        assertEquals(
            FluxDownloadHistoryStore.MAX_ENTRIES,
            loaded.size
        )
        // Oldest dropped; newest last.
        assertEquals("file54.bin", loaded.last().displayName)
        assertEquals("file5.bin", loaded.first().displayName)
    }

    @Test
    fun malformedLinesDroppedNotFatal() {

        val dir = tempDir()
        val good = entry(3)

        FluxDownloadHistoryStore.append(dir, good)

        val file = File(
            dir,
            FluxDownloadHistoryStore.FILE_NAME
        )
        file.appendText("entry=garbage-without-tabs\n")
        file.appendText(
            "entry=http%3A%2F%2Fx.example%2Ff.bin\tf.bin\t" +
                "10\t" + "a".repeat(64) + "\t1\n"
        )

        assertEquals(
            listOf(good),
            FluxDownloadHistoryStore.load(dir)
        )
    }

    @Test
    fun removeDeletesOnlyMatchingEntry() {

        val dir = tempDir()
        val keep = entry(1)
        val drop = entry(2)

        FluxDownloadHistoryStore.append(dir, keep)
        FluxDownloadHistoryStore.append(dir, drop)

        FluxDownloadHistoryStore.remove(dir, drop)

        assertEquals(
            listOf(keep),
            FluxDownloadHistoryStore.load(dir)
        )
    }

    @Test
    fun removeMissingEntryIsNoOp() {

        val dir = tempDir()
        val keep = entry(1)

        FluxDownloadHistoryStore.append(dir, keep)
        FluxDownloadHistoryStore.remove(dir, entry(99))

        assertEquals(
            listOf(keep),
            FluxDownloadHistoryStore.load(dir)
        )
    }

    @Test
    fun missingFileLoadsEmptyAndClearWorks() {

        val dir = tempDir()

        assertTrue(FluxDownloadHistoryStore.load(dir).isEmpty())

        FluxDownloadHistoryStore.append(dir, entry(1))
        FluxDownloadHistoryStore.clear(dir)

        assertTrue(FluxDownloadHistoryStore.load(dir).isEmpty())
    }
}
