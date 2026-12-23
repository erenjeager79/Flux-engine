package com.flux.engine

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.ReadableByteChannel
import java.nio.channels.WritableByteChannel
import java.nio.file.Files
import kotlin.random.Random

/** Simulated storage failures. These are not phone results. */
class FluxPowerLossTest {

    /**
     * Remembers what a storage device would really hold: only data
     * written before the last completed force().
     */
    private class VolatileChannel(
        private val real: FileChannel,
        size: Int,
        private val durable: ByteArray = ByteArray(size)
    ) : FileChannel() {

        private val gate = Any()
        private var pending = mutableListOf<Pair<Long, ByteArray>>()

        @Volatile
        var failForce = false

        /** Unflushed blocks become rubbish, as after power loss. */
        fun afterPowerLoss(): ByteArray = synchronized(gate) {
            durable.copyOf().also { image ->
                for ((at, bytes) in pending) {
                    image.fill(
                        0x55,
                        at.toInt(),
                        at.toInt() + bytes.size
                    )
                }
            }
        }

        override fun write(source: ByteBuffer, position: Long): Int {

            val bytes = ByteArray(source.remaining())

            source.duplicate().get(bytes)

            return synchronized(gate) {
                pending.add(position to bytes)
                real.write(source, position)
            }
        }

        override fun force(metaData: Boolean) {

            if (failForce) throw IOException("Simulated flush error")

            synchronized(gate) {
                for ((at, bytes) in pending) {
                    bytes.copyInto(durable, at.toInt())
                }
                pending = mutableListOf()
            }
        }

        override fun size() = real.size()
        override fun read(d: ByteBuffer, p: Long) = real.read(d, p)
        override fun read(d: ByteBuffer) = real.read(d)
        override fun truncate(size: Long) = apply { real.truncate(size) }
        override fun position() = real.position()
        override fun position(p: Long) = apply { real.position(p) }
        override fun write(s: ByteBuffer) = error("Not positional")
        override fun read(d: Array<out ByteBuffer>, o: Int, l: Int) =
            error("Unused")
        override fun write(s: Array<out ByteBuffer>, o: Int, l: Int) =
            error("Unused")
        override fun transferTo(
            p: Long, c: Long, t: WritableByteChannel
        ) = error("Unused")
        override fun transferFrom(
            s: ReadableByteChannel, p: Long, c: Long
        ) = error("Unused")
        override fun map(
            m: MapMode, p: Long, s: Long
        ): MappedByteBuffer = error("Unused")
        override fun lock(p: Long, s: Long, x: Boolean): FileLock =
            error("Unused")
        override fun tryLock(p: Long, s: Long, x: Boolean): FileLock =
            error("Unused")
        override fun implCloseChannel() = real.close()
    }

    private val data = ByteArray(24 * 1024 * 1024 + 91) {
        (1 + (it * 17L + it / 997) % 250).toByte()
    }

    private fun <T> withServer(block: (Request, OkHttpClient) -> T): T {

        val server = MockWebServer()
        val client = OkHttpClient()

        server.dispatcher = object : Dispatcher() {

            override fun dispatch(
                request: RecordedRequest
            ): MockResponse {

                val (start, last) = Regex("""bytes=(\d+)-(\d+)""")
                    .matchEntire(request.getHeader("Range")!!)!!
                    .destructured
                    .let { (a, b) -> a.toInt() to b.toInt() }

                return MockResponse()
                    .setResponseCode(206)
                    .setHeader("ETag", "\"v1\"")
                    .setHeader(
                        "Content-Range",
                        "bytes $start-$last/${data.size}"
                    )
                    .setBody(
                        Buffer().write(data, start, last - start + 1)
                    )
            }
        }

        server.start()

        try {
            return block(
                Request.Builder().url(server.url("/f.bin")).build(),
                client
            )
        } finally {
            client.connectionPool.evictAll()
            server.shutdown()
        }
    }

    @Test
    fun unflushedDataIsAlwaysDownloadedAgain() = withServer { request, client ->

        val random = Random(20261222)
        var tested = 0

        repeat(12) { round ->

            val directory =
                Files.createTempDirectory("flux-power").toFile()

            val store = FluxPartialStore(directory)
            val url = request.url.toString()

            try {

                // Power is lost some time after a random journal.
                val stopAfter = random.nextInt(1, 6)
                val extra = random.nextLong(0L, 12L)
                var saves = 0
                var image: ByteArray? = null
                var journal: FluxSnapshot? = null

                lateinit var disk: VolatileChannel

                fun engine(
                    reopened: () -> FileChannel,
                    saved: (FluxSnapshot) -> Unit
                ) = FluxEngine(
                    client,
                    4,
                    recovery = object : FluxRecovery {
                        override fun load() = store.load(url)
                        override fun reopen(
                            response: Response, size: Long
                        ) = reopened()
                        override fun save(snapshot: FluxSnapshot) {
                            store.save(url, snapshot)
                            saved(snapshot)
                        }
                        override fun clear() = store.forget(url)
                    },
                    checkpointMs = 1L
                )

                RandomAccessFile(store.dataFile(url), "rw").use { file ->

                    disk = VolatileChannel(file.channel, data.size)

                    engine({ error("Nothing saved") }) {
                        if (++saves == stopAfter) {
                            Thread.sleep(extra)
                            image = disk.afterPowerLoss()
                            journal = it
                        }
                    }.download(request, 4) { _, _ -> disk }
                }

                // This run finished before the chosen journal.
                val lost = image ?: return@repeat

                tested++

                // The journal must not claim any lost byte.
                var from = 0L

                for (gap in journal!!.missing + Segment(
                    data.size.toLong(), data.size.toLong() + 1
                )) {
                    for (at in from until gap.start) {
                        if (lost[at.toInt()] != data[at.toInt()]) {
                            fail("Round $round claims lost byte $at")
                        }
                    }
                    from = gap.endExclusive
                }

                // Restart from what survived.
                store.dataFile(url).writeBytes(lost)
                store.save(url, journal!!)

                RandomAccessFile(store.dataFile(url), "rw").use { file ->

                    val next = engine({ file.channel }) {}

                    next.download(request, 4) { _, _ ->
                        error("Saved progress was discarded")
                    }

                    assertEquals(
                        journal!!.completed,
                        next.resumedBytes
                    )
                }

                assertArrayEquals(
                    data,
                    store.dataFile(url).readBytes()
                )

            } finally {
                directory.deleteRecursively()
            }
        }

        assertTrue("Only $tested rounds lost power", tested >= 6)
    }

    @Test
    fun failedFinalFlushIsNotReportedAsFinished() = withServer { request, client ->

        val file = Files.createTempFile("flux", ".partial").toFile()

        try {
            RandomAccessFile(file, "rw").use { opened ->

                val disk = VolatileChannel(opened.channel, data.size)

                disk.failForce = true

                val engine = FluxEngine(client, 4)

                try {
                    engine.download(request, 4) { _, _ -> disk }
                    fail("The flush error was ignored")
                } catch (_: FluxStorageException) {
                    // Expected.
                }

                assertTrue(!engine.publishing)
            }
        } finally {
            file.delete()
        }
    }
}
