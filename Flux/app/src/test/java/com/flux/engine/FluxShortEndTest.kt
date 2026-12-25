package com.flux.engine

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

/** How the last pieces are shared, with a fake clock. */
class FluxShortEndTest {

    private val second = 1_000_000_000L
    private val size = 40L * 1024 * 1024
    private var now = second

    private val schedule =
        FluxScheduler(0L, size, 2, 2, false, { now })

    private fun receive(lease: FluxLease, bytes: Long) {

        var left = bytes

        while (left > 0L) {

            val part = schedule.reserve(
                lease, minOf(left, 64L * 1024).toInt()
            ).second

            if (part <= 0) return

            schedule.committed(lease, part, 0L)
            left -= part
        }
    }

    /** Worker 0 is free, and worker 1 still needs [left] bytes. */
    private fun end(left: Long): FluxLease {

        val first = schedule.acquire(0, true)!!
        val other = schedule.acquire(1, true)!!

        receive(first, first.remaining)
        schedule.complete(first)

        receive(other, other.remaining - left)

        // Worker 0 takes everything that has no owner.
        while (schedule.left() > other.remaining) {
            val lease = schedule.acquire(0, true)!!
            receive(lease, lease.remaining)
            schedule.complete(lease)
        }

        other.call = OkHttpClient()
            .newCall(Request.Builder().url("https://a.b/").build())

        return other
    }

    @Test
    fun aSmallSlowEndIsDivided() {

        val slow = end(600L * 1024)

        // It would need six more seconds.
        slow.rate = 100_000.0

        val helper = schedule.acquire(0, true)!!

        assertNull(helper.copyOf)
        assertEquals(slow.end, helper.cursor)
        assertTrue("${slow.remaining}", slow.remaining < 400L * 1024)

        receive(slow, slow.remaining)
        schedule.complete(slow)
        receive(helper, helper.remaining)
        schedule.complete(helper)

        assertEquals(emptyList<Segment>(), schedule.missing())
    }

    @Test
    fun theTimesOfRequestsAreMeasured() {

        val server = MockWebServer()

        server.enqueue(
            MockResponse().setBody("a")
                .setHeadersDelay(200L, TimeUnit.MILLISECONDS)
        )
        server.enqueue(MockResponse().setBody("b"))
        server.start()

        try {
            val stats = FluxTransportStats()
            val client = OkHttpClient.Builder().eventListener(stats).build()

            repeat(2) {
                client.newCall(
                    Request.Builder().url(server.url("/f")).build()
                ).execute().use { assertNotNull(it.body?.string()) }
            }

            assertEquals(2, stats.answers.count.get())
            assertTrue(
                "${stats.answers.millis}", stats.answers.millis >= 190L
            )

            // The second request used the same connection.
            assertEquals(1, stats.opened.count.get())
        } finally {
            server.shutdown()
        }
    }
}
