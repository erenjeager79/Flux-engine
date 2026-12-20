package com.flux.engine

import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong

class FluxPassiveWatchdogTest {

    private val client = OkHttpClient()

    private fun newCall(): Call {

        val request = Request.Builder()
            .url("https://example.com/fixture.bin")
            .build()

        return client.newCall(request)
    }

    private class TestClock {

        private val time = AtomicLong(0L)

        fun now(): Long = time.get()

        fun advance(milliseconds: Long) {

            require(milliseconds >= 0L)

            time.addAndGet(
                milliseconds * 1_000_000L
            )
        }
    }

    @Test
    fun slowCallIsObservedButNeverCancelled() {

        val clock = TestClock()
        val metrics = FluxMetrics()

        val watchdog = FluxWatchdog(
            metrics,
            clock::now
        )

        val call = newCall()

        watchdog.register(call)

        clock.advance(30_000L)

        watchdog.inspect(10L, 100L)

        assertFalse(call.isCanceled())

        assertEquals(
            1,
            metrics.stalls.get()
        )

        assertEquals(
            0,
            metrics.rescued.get()
        )

        assertEquals(
            30_000L,
            metrics.longestStall.get()
        )

        watchdog.remove(call)
    }

    @Test
    fun continuousStallIsCountedOnlyOnce() {

        val clock = TestClock()
        val metrics = FluxMetrics()

        val watchdog = FluxWatchdog(
            metrics,
            clock::now
        )

        val call = newCall()

        watchdog.register(call)

        repeat(100) {

            clock.advance(1_000L)

            watchdog.inspect(20L, 100L)
        }

        assertEquals(
            1,
            metrics.stalls.get()
        )

        assertFalse(call.isCanceled())

        assertEquals(
            0,
            metrics.rescued.get()
        )

        assertEquals(
            100_000L,
            metrics.longestStall.get()
        )

        watchdog.remove(call)
    }

    @Test
    fun progressAllowsANewStallEpisode() {

        val clock = TestClock()
        val metrics = FluxMetrics()

        val watchdog = FluxWatchdog(
            metrics,
            clock::now
        )

        val call = newCall()

        watchdog.register(call)

        clock.advance(25_000L)
        watchdog.inspect(10L, 100L)

        assertEquals(
            1,
            metrics.stalls.get()
        )

        watchdog.progress(call)

        clock.advance(25_000L)
        watchdog.inspect(40L, 100L)

        assertEquals(
            2,
            metrics.stalls.get()
        )

        assertFalse(call.isCanceled())

        watchdog.remove(call)
    }

    @Test
    fun tailStallDoesNotCancelCall() {

        val clock = TestClock()
        val metrics = FluxMetrics()

        val watchdog = FluxWatchdog(
            metrics,
            clock::now
        )

        val slow = newCall()
        val moving = newCall()

        watchdog.register(slow)
        watchdog.register(moving)

        clock.advance(7_000L)

        watchdog.progress(moving)

        watchdog.inspect(95L, 100L)

        assertFalse(slow.isCanceled())
        assertFalse(moving.isCanceled())

        assertEquals(
            1,
            metrics.stalls.get()
        )

        assertEquals(
            0,
            metrics.rescued.get()
        )

        watchdog.remove(slow)
        watchdog.remove(moving)
    }

    @Test
    fun simultaneousStallsDoNotCancelAnyWorker() {

        val clock = TestClock()
        val metrics = FluxMetrics()

        val watchdog = FluxWatchdog(
            metrics,
            clock::now
        )

        val calls = List(8) {
            newCall()
        }

        calls.forEach {
            watchdog.register(it)
        }

        clock.advance(45_000L)

        watchdog.inspect(50L, 100L)

        calls.forEach {

            assertFalse(it.isCanceled())

            watchdog.remove(it)
        }

        assertEquals(
            8,
            metrics.stalls.get()
        )

        assertEquals(
            0,
            metrics.rescued.get()
        )
    }

    @Test
    fun removedCallIsNotMonitored() {

        val clock = TestClock()
        val metrics = FluxMetrics()

        val watchdog = FluxWatchdog(
            metrics,
            clock::now
        )

        val call = newCall()

        watchdog.register(call)
        watchdog.remove(call)

        clock.advance(60_000L)

        watchdog.inspect(95L, 100L)

        assertEquals(
            0,
            metrics.stalls.get()
        )

        assertFalse(call.isCanceled())
    }

    @Test
    fun explicitCancellationRemainsEffective() {

        val clock = TestClock()
        val metrics = FluxMetrics()

        val watchdog = FluxWatchdog(
            metrics,
            clock::now
        )

        val call = newCall()

        watchdog.register(call)

        call.cancel()

        clock.advance(30_000L)

        watchdog.inspect(80L, 100L)

        assertTrue(call.isCanceled())

        assertEquals(
            0,
            metrics.rescued.get()
        )

        watchdog.remove(call)
    }
}
