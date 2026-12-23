package com.flux.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class FluxOrderTest {

    private fun withFolder(block: (File) -> Unit) {

        val folder = Files.createTempDirectory("flux-order").toFile()

        try {
            block(folder)
        } finally {
            folder.deleteRecursively()
        }
    }

    @Test
    fun theOrderSurvivesARestart() = withFolder { folder ->

        val order = FluxOrder(
            "https://a.test/x?a=1&b=é\n",
            "https://b.test/new",
            "ab".repeat(32),
            8,
            2
        )

        FluxOrderStore(folder).save(order, true)

        val stored = FluxOrderStore(folder).load()!!

        assertEquals(order, stored.order)
        assertTrue(stored.running)

        FluxOrderStore(folder).save(order, false)
        assertFalse(FluxOrderStore(folder).load()!!.running)

        FluxOrderStore(folder).clear()
        assertNull(FluxOrderStore(folder).load())
    }

    @Test
    fun aDamagedOrderIsIgnored() = withFolder { folder ->

        val store = FluxOrderStore(folder)

        store.save(FluxOrder("https://a.test/x"), true)

        val file = folder.listFiles()!!.single()
        val lines = file.readLines()

        for (count in lines.indices) {
            file.writeText(lines.take(count).joinToString("\n"))
            assertNull(store.load())
        }
    }

    @Test
    fun theOlderAppsRecordIsMovedNotLost() = withFolder { folder ->

        val session = FluxTransferSession(
            url = "https://a.test/x",
            etag = "\"v1\"",
            totalBytes = 100L,
            stageFileName = "active.partial",
            coverage = listOf(FluxCoverageInterval(0L, 50L))
        )

        FluxTransferSessionStore.save(folder, session)
        FluxTransferSessionStore.retire(folder)

        assertNull(FluxTransferSessionStore.load(folder))

        // Repeating it changes nothing.
        FluxTransferSessionStore.retire(folder)

        assertEquals(
            session,
            FluxTransferSessionStore.load(
                folder, FluxTransferSessionStore.RETIRED_NAME
            )
        )
    }

    @Test
    fun namesComeFromTheServerAndAreCorrectedByContent() {

        val named = FluxNaming.fromHeaders(
            "attachment; filename=\"film.bin\"",
            "application/octet-stream; charset=x",
            "https://a.test/abc",
            "https://a.test/start"
        )

        assertEquals("film.bin", named.name)
        assertEquals("application/octet-stream", named.mime)

        val matroska = byteArrayOf(
            0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte()
        ) + "\u0042\u0082\u0088matroska".toByteArray() + ByteArray(64)

        assertEquals(
            "film.mkv", FluxNaming.corrected(named, matroska).name
        )

        // A specific extension from the server is kept.
        val text = FluxNaming.Named("notes.txt", "text/plain")

        assertEquals(text, FluxNaming.corrected(text, matroska))
        assertEquals(named, FluxNaming.corrected(named, null))
    }
}
