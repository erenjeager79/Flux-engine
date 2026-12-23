package com.flux.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** Journals of files that are written directly to Downloads. */
class FluxPartialPlaceTest {

    private val url = "https://example.com/a?token=1"
    private val place = FluxPartialStore.Place(
        "https://example.com/b", "content://media/downloads/7"
    )

    private val snapshot = FluxSnapshot(
        1000L, "\"v\"", listOf(Segment(600L, 1000L))
    )

    private fun withStore(
        length: (String) -> Long?,
        block: (FluxPartialStore, File, MutableList<String>) -> Unit
    ) {
        val directory = Files.createTempDirectory("flux-place").toFile()
        val deleted = mutableListOf<String>()
        try {
            block(
                FluxPartialStore(directory, length) { deleted.add(it) },
                directory,
                deleted
            )
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun linkAndDestinationSurviveARestart() =
        withStore({ 600L }) { store, directory, deleted ->

            store.save(url, snapshot, place)

            val entry = FluxPartialStore(directory, { 600L })
                .entry(url)!!

            assertEquals(place, entry.place)
            assertEquals(place.link, entry.link)
            assertEquals(snapshot, entry.snapshot)

            store.discard(url)

            assertEquals(listOf(place.destination), deleted)
            assertNull(store.entry(url))
        }

    @Test
    fun unavailableDestinationIsNotResumedButKept() {

        var length: Long? = null

        withStore({ length }) { store, _, deleted ->

            store.save(url, snapshot, place)
            store.cleanOrphans()

            assertNull(store.load(url))
            assertTrue(deleted.isEmpty())

            // Too short to hold the saved bytes.
            length = 10L
            assertNull(store.load(url))

            length = 600L
            assertNotNull(store.load(url))
        }
    }

    @Test
    fun theOlderAppsFileIsNotRemovedWithoutBeingAsked() =
        withStore({ null }) { store, directory, _ ->

            val old = File(
                directory, FluxTransferSessionStore.STAGE_FILE_NAME
            )
            old.writeText("old")

            store.cleanOrphans(setOf(old.name))

            assertTrue(old.isFile)
        }

    @Test
    fun hugeFilesKeepExactRanges() = withStore({ null }) { store, _, _ ->

        val gb = 1_000_000_000L

        for (size in listOf(20 * gb, 50 * gb, 100 * gb)) {

            val scheduler = FluxScheduler(
                262144L, size, 8, 16, true, fastStart = true
            )

            // Finish many requests, leave the last ones half done.
            var stored = 262144L

            repeat(400) { round ->

                val lease = scheduler.acquire(round % 8)!!
                val whole = lease.end - lease.cursor
                var left = if (round >= 392) whole / 2 else whole

                while (left > 0L) {

                    val part = scheduler.reserve(
                        lease,
                        minOf(left, 1L shl 20).toInt()
                    ).second

                    scheduler.committed(lease, part, stored + part)

                    stored += part
                    left -= part
                }

                if (round < 392) scheduler.complete(lease)
            }

            val missing = scheduler.missing()

            assertEquals(size - stored, missing.sumOf { it.length })

            val saved = FluxSnapshot(size, "\"v\"", missing)

            assertTrue(saved.isValid())

            java.io.RandomAccessFile(store.dataFile(url), "rw").use {
                it.setLength(size)
            }

            store.save(url, saved)

            assertEquals(saved, store.load(url))
        }
    }
}
