package com.flux.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files

/** Journal storage on a real local filesystem. */
class FluxRecoveryTest {

    private val url = "https://example.com/file.bin?id=1"

    private fun withStore(
        block: (FluxPartialStore, File) -> Unit
    ) {

        val directory =
            Files.createTempDirectory("flux-store").toFile()

        try {
            block(FluxPartialStore(directory), directory)
        } finally {
            directory.deleteRecursively()
        }
    }

    private fun data(
        store: FluxPartialStore,
        length: Long,
        link: String = url
    ) {
        RandomAccessFile(store.dataFile(link), "rw").use {
            it.setLength(length)
        }
    }

    private val snapshot = FluxSnapshot(
        1000L,
        "\"v1\"",
        listOf(Segment(200L, 300L), Segment(600L, 1000L))
    )

    @Test
    fun journalRoundTripIsExact() = withStore { store, _ ->

        data(store, 600L)

        store.save(url, snapshot)

        assertEquals(snapshot, store.load(url))
        assertEquals(500L, store.load(url)!!.completed)
        assertEquals(url, store.entries().single().url)
    }

    @Test
    fun completedJournalKeepsNoMissingRanges() =
        withStore { store, _ ->

            data(store, 1000L)

            store.save(
                url,
                FluxSnapshot(1000L, "\"v1\"", emptyList())
            )

            assertEquals(1000L, store.load(url)!!.completed)
        }

    @Test
    fun everyDamagedByteInvalidatesTheJournal() =
        withStore { store, directory ->

            data(store, 600L)

            store.save(url, snapshot)

            val journal = directory.listFiles()!!
                .single { it.name.endsWith(".journal") }

            val original = journal.readBytes()

            for (index in original.indices) {

                val damaged = original.copyOf()

                damaged[index] =
                    (damaged[index].toInt() xor 1).toByte()

                journal.writeBytes(damaged)

                assertNull(store.load(url))
            }

            for (length in original.indices) {

                journal.writeBytes(original.copyOf(length))

                assertNull(store.load(url))
            }
        }

    @Test
    fun missingOrShortDataInvalidatesTheJournal() =
        withStore { store, _ ->

            data(store, 599L)

            store.save(url, snapshot)

            assertNull(store.load(url))

            store.dataFile(url).delete()

            assertNull(store.load(url))
        }

    @Test
    fun overlappingRangesAreRejected() {

        assertFalse(
            FluxSnapshot(
                1000L,
                "\"v1\"",
                listOf(Segment(0L, 300L), Segment(299L, 400L))
            ).isValid()
        )

        assertFalse(
            FluxSnapshot(
                1000L,
                "\"v1\"",
                listOf(Segment(900L, 1001L))
            ).isValid()
        )
    }

    @Test
    fun orphansAreRemovedButResumableDataIsKept() =
        withStore { store, directory ->

            val active = "https://example.com/active"

            data(store, 600L)
            store.save(url, snapshot)

            data(store, 10L, active)
            assertTrue(store.acquire(active))

            File(directory, "flux_1_123.partial").writeText("old")
            File(directory, "stale.journal.tmp").writeText("old")

            store.cleanOrphans()

            assertEquals(
                setOf(
                    store.dataFile(url).name,
                    store.dataFile(url).name
                        .replace(".partial", ".journal"),
                    store.dataFile(active).name
                ),
                directory.list()!!.toSet()
            )

            store.release(active)
            store.cleanOrphans()

            assertEquals(2, directory.list()!!.size)

            store.discard(url)

            assertEquals(0, directory.list()!!.size)
        }

    @Test
    fun oneTransferOwnsAUrlAtATime() = withStore { store, _ ->

        assertTrue(store.acquire(url))
        assertFalse(store.acquire(url))

        store.release(url)

        assertTrue(store.acquire(url))

        store.release(url)
    }
}
