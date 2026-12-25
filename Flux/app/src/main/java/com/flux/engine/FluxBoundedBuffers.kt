package com.flux.engine

import java.io.Closeable
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean

/**
 * F3.1 strictly bounded buffer pool (P08 SS04, gate N-14).
 *
 * Capacity is fixed at construction and every slot is
 * allocated up front: tryAcquire never allocates on
 * exhaustion, it returns null and the caller must coordinate
 * (bounded waiting / permits), never busy-spin. Lease access
 * after close() throws; double close is a no-op and can never
 * duplicate ownership. A lease is restricted to one exclusive
 * owner; a returned array/view must never be retained or used
 * after closure, and must not be released while a write still
 * references it.
 */
class FluxBoundedBuffers(
    val capacity: Int,
    val bufferBytes: Int
) {

    init {
        require(capacity in 1..64)
        require(bufferBytes in 16_384..524_288)
    }

    internal class Slot(val bytes: ByteArray) {
        val view: ByteBuffer = ByteBuffer.wrap(bytes)
    }

    private val available = ArrayBlockingQueue<Slot>(capacity)

    init {
        repeat(capacity) {
            available.add(Slot(ByteArray(bufferBytes)))
        }
    }

    val availableCount: Int
        get() = available.size

    val allocatedBytes: Long
        get() = capacity.toLong() * bufferBytes

    fun tryAcquire(): Lease? {
        val slot = available.poll() ?: return null
        return Lease(slot)
    }

    inner class Lease internal constructor(
        private val slot: Slot
    ) : Closeable {

        private val released = AtomicBoolean(false)

        val bytes: ByteArray
            get() {
                check(!released.get()) {
                    "Buffer lease already released"
                }
                return slot.bytes
            }

        fun writeView(length: Int): ByteBuffer {
            check(!released.get()) {
                "Buffer lease already released"
            }
            require(length in 0..bufferBytes)

            val view = slot.view
            view.clear()
            view.limit(length)

            return view
        }

        override fun close() {
            if (released.compareAndSet(false, true)) {
                slot.view.clear()
                check(available.offer(slot))
            }
        }
    }
}
