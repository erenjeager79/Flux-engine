package com.flux.engine

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** One slow connection must not hold up the end of the file. */
class FluxSlowEndTest {

    private fun content(size: Int) = ByteArray(size) {
        (1 + (it * 31L + it / 809) % 250).toByte()
    }

    // Files under 8 MiB are never split. So a further request for the
    // end can only be a second one for the same bytes.
    private var data = content(7 * 1024 * 1024 + 3)

    private val file = Files.createTempFile("flux-end", ".bin").toFile()
    private val server = MockWebServer()
    private val client = OkHttpClient.Builder()
        .readTimeout(40, TimeUnit.SECONDS)
        .build()

    private var tagged = true

    /** Changes the answer for a range (start, end, number of it). */
    @Volatile
    private var change: (Int, Int, Int, MockResponse) -> MockResponse =
        { _, _, _, normal -> normal }

    private val ranges = CopyOnWriteArrayList<Pair<Int, Int>>()

    private fun serve() {

        server.dispatcher = object : Dispatcher() {

            override fun dispatch(
                request: RecordedRequest
            ): MockResponse {

                val (from, to) = request.getHeader("Range")!!
                    .substringAfter('=').split('-').map { it.toInt() }

                val earlier = ranges.count { it.second == to }

                ranges.add(from to to)

                val normal = MockResponse()
                    .setResponseCode(206)
                    .setHeader(
                        "Content-Range", "bytes $from-$to/${data.size}"
                    )
                    .setBody(Buffer().write(data, from, to - from + 1))
                    .throttleBody(64 * 1024L, 10, TimeUnit.MILLISECONDS)

                if (tagged) normal.setHeader("ETag", "\"one\"")

                return change(from, to, earlier, normal)
            }
        }

        server.start()
    }

    @After
    fun tearDown() {
        client.connectionPool.evictAll()
        server.shutdown()
        file.delete()
    }

    private fun run(workers: Int = 4): FluxEngine {

        val engine = FluxEngine(
            client,
            4,
            recovery = if (tagged) null else object : FluxRecovery {
                override fun load(): FluxSnapshot? = null
                override fun reopen(response: Response, size: Long) =
                    error("Nothing is saved")
                override fun save(snapshot: FluxSnapshot) = Unit
                override fun clear() = Unit
            },
            unprovenFrom = 0L
        )

        RandomAccessFile(file, "rw").use { target ->
            target.setLength(0L)
            engine.download(
                Request.Builder().url(server.url("/f")).build(), workers
            ) { _, _ -> target.channel }
        }

        assertArrayEquals(data, file.readBytes())
        assertEquals(data.size.toLong(), engine.downloaded.get())

        // Without a tag, overlaps and samples add more.
        if (tagged) {
            val extra = engine.metrics.payloadBytes.get() - data.size
            val copied = engine.copiedEndBytes.get()

            assertTrue(
                "extra=$extra, copied=$copied",
                extra in 0L..copied + engine.tailSplits.get() * 131072L
            )
        }

        return engine
    }

    private fun seconds(action: () -> Unit): Double {
        val started = System.nanoTime()
        action()
        return (System.nanoTime() - started) / 1e9
    }

    /** About 100 KB per second. */
    private fun MockResponse.slow() =
        throttleBody(1024L, 10, TimeUnit.MILLISECONDS)

    private fun isEnd(to: Int) = to >= data.size - 1

    @Test
    fun aSlowEndIsRequestedAgain() {

        serve()

        change = { _, to, earlier, normal ->
            if (isEnd(to) && earlier == 0) normal.slow() else normal
        }

        lateinit var engine: FluxEngine

        assertTrue(seconds { engine = run() } < 7.0)
        assertTrue(engine.rescuedEnds >= 1)
        assertTrue(
            engine.metrics.payloadBytes.get() < data.size + 6_000_000L
        )
    }

    @Test
    fun aSilentConnectionIsNoLongerWaitedFor() {

        serve()

        change = { _, to, earlier, normal ->
            if (isEnd(to) && earlier == 0) {
                MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
            } else {
                normal
            }
        }

        lateinit var engine: FluxEngine

        assertTrue(seconds { engine = run() } < 8.0)
        assertTrue(engine.rescuedEnds >= 1)
    }

    @Test
    fun itWorksWithoutATag() {

        tagged = false
        serve()

        change = { _, to, earlier, normal ->
            if (isEnd(to) && earlier == 0) normal.slow() else normal
        }

        assertTrue(run().rescuedEnds >= 1)
    }

    @Test
    fun aRefusedSecondRequestChangesNothing() {

        serve()

        change = { _, to, earlier, normal ->
            when {
                !isEnd(to) -> normal
                earlier == 0 ->
                    normal.throttleBody(4096L, 10, TimeUnit.MILLISECONDS)
                else -> MockResponse().setResponseCode(429)
            }
        }

        val engine = run()

        assertEquals(0, engine.rescuedEnds)
        assertEquals(0, engine.retries.get())
        assertEquals(1, ranges.count { isEnd(it.second) } - 1)
    }

    @Test
    fun aWrongSecondAnswerIsNeverStored() {

        serve()

        change = { from, to, earlier, normal ->
            when {
                !isEnd(to) -> normal
                earlier == 0 ->
                    normal.throttleBody(4096L, 10, TimeUnit.MILLISECONDS)
                else -> normal
                    .setHeader("ETag", "\"two\"")
                    .setBody(
                        Buffer().write(ByteArray(to - from + 1))
                    )
            }
        }

        assertEquals(0, run().rescuedEnds)
    }

    @Test
    fun healthyDownloadsRequestNothingTwice() {

        serve()

        val engine = run()

        assertEquals(0, engine.rescuedEnds)
        assertTrue(
            engine.metrics.payloadBytes.get() < data.size + 1_000_000L
        )
    }

    /** Both requests end at nearly the same time, in either order. */
    @Test
    fun everyOutcomeOfTheRaceIsCorrect() {

        data = content(10 * 1024 * 1024 + 3)
        serve()

        val random = java.util.Random(7)
        val copies = AtomicInteger(0)

        change = { _, to, earlier, normal ->
            val step = synchronized(random) { random.nextInt(12) + 1 }
            if (to > data.size / 2 && earlier < 2) {
                normal.throttleBody(
                    step * 1500L, 10, TimeUnit.MILLISECONDS
                )
            } else {
                normal
            }
        }

        repeat(8) {
            ranges.clear()
            copies.addAndGet(run(if (it % 2 == 0) 4 else 0).rescuedEnds)
        }

        assertTrue(copies.get() > 0)
    }

    // ---- The scheduler alone ----

    private var now = 1_000_000_000_000L

    private fun scheduler() = FluxScheduler(
        0L, 2L * 1024 * 1024, 2, 2, false, { now },
        ranges = listOf(
            Segment(0L, 1024L * 1024),
            Segment(1024L * 1024, 2L * 1024 * 1024)
        )
    )

    private fun FluxScheduler.write(lease: FluxLease, count: Int) {
        val (_, amount) = reserve(lease, count)
        committed(lease, amount, 0L)
    }

    @Test
    fun aRunningWriteKeepsItsBytes() {

        val schedule = scheduler()
        val slow = schedule.acquire(0)!!
        val fast = schedule.acquire(1)!!

        schedule.write(fast, 1024 * 1024)
        schedule.complete(fast)
        schedule.write(slow, 500 * 1024)

        // Too large to be split it is not, but it is stuck.
        now += 2_000_000_000L

        val copy = schedule.acquire(1, true)!!

        assertEquals(slow, copy.copyOf)

        // The first connection has begun to write 100 KiB more.
        schedule.reserve(slow, 100 * 1024)

        val rest = schedule.takeOver(copy)!!

        assertEquals(600L * 1024, rest.cursor)
        assertTrue(!slow.taken)
        assertEquals(500L * 1024, schedule.missing().first().start)

        schedule.committed(slow, 100 * 1024, 0L)
        schedule.complete(slow)
        schedule.write(rest, 1024 * 1024)
        schedule.complete(rest)

        assertTrue(schedule.missing().isEmpty())
        assertNull(schedule.acquire(0, true))
    }

    @Test
    fun aCopyThatComesTooLateIsWorthless() {

        val schedule = scheduler()
        val slow = schedule.acquire(0)!!
        val fast = schedule.acquire(1)!!

        schedule.write(fast, 1024 * 1024)
        schedule.complete(fast)
        schedule.write(slow, 500 * 1024)

        now += 2_000_000_000L

        val copy = assertCopy(schedule.acquire(1, true))

        schedule.write(slow, 1024 * 1024)
        schedule.complete(slow)

        assertTrue(!schedule.isUseful(copy))
        assertNull(schedule.takeOver(copy))
        assertTrue(schedule.missing().isEmpty())
    }

    private fun assertCopy(lease: FluxLease?): FluxLease {
        assertNotNull(lease?.copyOf)
        return lease!!
    }
}
