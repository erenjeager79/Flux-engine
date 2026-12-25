package com.flux.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * F3.1 bounded-pool semantics (P08 SS10, gate N-14).
 */
class FluxBoundedBuffersTest {

    @Test
    fun capacityCannotBeExceeded() {

        val pool = FluxBoundedBuffers(4, 16_384)
        val leases = mutableListOf<FluxBoundedBuffers.Lease>()

        repeat(4) {
            leases.add(
                pool.tryAcquire()
                    ?: throw AssertionError("lease $it missing")
            )
        }

        assertEquals(0, pool.availableCount)
        assertNull(pool.tryAcquire())

        leases.forEach { it.close() }
        assertEquals(4, pool.availableCount)
    }

    @Test
    fun exhaustionAllocatesNothing() {

        val pool = FluxBoundedBuffers(2, 32_768)
        val before = pool.allocatedBytes

        val a = pool.tryAcquire()!!
        val b = pool.tryAcquire()!!

        repeat(100) {
            assertNull(pool.tryAcquire())
        }

        assertEquals(before, pool.allocatedBytes)
        assertEquals(2L * 32_768L, pool.allocatedBytes)

        a.close()
        b.close()
    }

    @Test
    fun doubleCloseDoesNotDuplicateOwnership() {

        val pool = FluxBoundedBuffers(2, 16_384)

        val lease = pool.tryAcquire()!!
        lease.close()
        lease.close()
        lease.close()

        assertEquals(2, pool.availableCount)

        // Both slots still acquirable exactly once each.
        val x = pool.tryAcquire()!!
        val y = pool.tryAcquire()!!
        assertNull(pool.tryAcquire())
        assertTrue(x.bytes !== y.bytes)

        x.close()
        y.close()
        assertEquals(2, pool.availableCount)
    }

    @Test
    fun exceptionReleasesBuffer() {

        val pool = FluxBoundedBuffers(1, 16_384)

        try {
            pool.tryAcquire()!!.use {
                throw RuntimeException("boom")
            }
        } catch (expected: RuntimeException) {
            // expected
        }

        assertEquals(1, pool.availableCount)
        assertNotNull(pool.tryAcquire())
    }

    @Test
    fun noUseAfterRelease() {

        val pool = FluxBoundedBuffers(1, 16_384)
        val lease = pool.tryAcquire()!!

        lease.bytes[0] = 7
        lease.writeView(4).put(0, 9)

        lease.close()

        assertThrows(IllegalStateException::class.java) {
            lease.bytes
        }

        assertThrows(IllegalStateException::class.java) {
            lease.writeView(4)
        }
    }

    @Test
    fun repeatedAcquireReleaseCyclesConserve() {

        val pool = FluxBoundedBuffers(3, 16_384)

        repeat(1_000) {
            pool.tryAcquire()!!.use { lease ->
                lease.bytes[0] = (it % 251).toByte()
            }
        }

        assertEquals(3, pool.availableCount)
    }

    @Test
    fun concurrentAcquireReleaseConservesCapacity() {

        val capacity = 8
        val pool = FluxBoundedBuffers(capacity, 16_384)

        val outstanding = AtomicInteger(0)
        val peak = AtomicInteger(0)

        val workers = 16
        val executor = Executors.newFixedThreadPool(workers)
        val done = CountDownLatch(workers)

        repeat(workers) {

            executor.execute {

                try {

                    repeat(200) {

                        val lease = pool.tryAcquire()

                        if (lease != null) {

                            val now =
                                outstanding.incrementAndGet()

                            peak.accumulateAndGet(now) { a, b ->
                                maxOf(a, b)
                            }

                            lease.bytes[0] = 1

                            outstanding.decrementAndGet()
                            lease.close()
                        }
                    }

                } finally {

                    done.countDown()
                }
            }
        }

        assertTrue(done.await(30, TimeUnit.SECONDS))
        executor.shutdownNow()

        assertTrue(
            "peak outstanding ${peak.get()} exceeded capacity",
            peak.get() <= capacity
        )
        assertEquals(capacity, pool.availableCount)
    }

    @Test
    fun invalidConfigurationRejected() {

        assertThrows(IllegalArgumentException::class.java) {
            FluxBoundedBuffers(0, 16_384)
        }

        assertThrows(IllegalArgumentException::class.java) {
            FluxBoundedBuffers(65, 16_384)
        }

        assertThrows(IllegalArgumentException::class.java) {
            FluxBoundedBuffers(4, 1_024)
        }
    }
}
