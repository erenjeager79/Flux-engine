package com.flux.engine

/**
 * Lets connections go on receiving while the phone saves its storage.
 *
 * Received blocks wait in memory, and one thread writes them in order.
 * A byte counts as stored only after [write] has returned. So before a
 * range changes its owner or ends, its worker must call [await].
 *
 * If the memory is full, workers wait, like without this class. After
 * one error nothing more is written, and every worker gets the error.
 */
class FluxWriteBehind(
    bytes: Long,
    private val write: (FluxLease, Long, ByteArray, Int) -> Unit
) {
    private class Block(
        val lease: FluxLease,
        val position: Long,
        val data: ByteArray,
        val count: Int
    )

    private val most = (bytes / BLOCK).toInt().coerceAtLeast(1)

    private val gate = Object()
    private val free = ArrayDeque<ByteArray>()
    private val waiting = ArrayDeque<Block>()

    // Blocks of each range that are not stored yet.
    private val open = HashMap<FluxLease, Int>()

    private var allocated = 0
    private var closed = false
    private var failure: Throwable? = null

    /** Most memory that was needed. */
    val usedBytes: Long
        get() = synchronized(gate) { allocated.toLong() * BLOCK }

    private val thread = Thread({ run() }, "flux-writer").apply {
        isDaemon = true
        start()
    }

    /** Copies [count] bytes, and waits if there is no memory left. */
    fun put(
        lease: FluxLease,
        position: Long,
        source: ByteArray,
        count: Int
    ) {
        require(count in 1..BLOCK)

        val data = take()

        System.arraycopy(source, 0, data, 0, count)

        synchronized(gate) {
            open[lease] = (open[lease] ?: 0) + 1
            waiting.addLast(Block(lease, position, data, count))
            gate.notifyAll()
        }
    }

    private fun take(): ByteArray {

        synchronized(gate) {

            while (true) {

                check(!closed) { "Writer closed" }

                failure?.let { throw it }

                free.removeLastOrNull()?.let { return it }

                if (allocated < most) {
                    try {
                        return ByteArray(BLOCK).also { allocated++ }
                    } catch (e: OutOfMemoryError) {
                        // Some blocks exist and come back.
                        if (allocated == 0) throw e
                    }
                }

                waitHere()
            }
        }
    }

    /**
     * Returns when everything received for [lease] is stored. Throws
     * the storage error if that is not possible.
     */
    fun await(lease: FluxLease) {

        synchronized(gate) {

            while (open.containsKey(lease)) waitHere()

            failure?.let { throw it }
        }
    }

    /** Ends the thread. All ranges must have ended before. */
    fun close() {

        synchronized(gate) {
            closed = true
            gate.notifyAll()
        }

        var interrupted = false

        while (thread.isAlive) {
            try {
                thread.join()
            } catch (_: InterruptedException) {
                interrupted = true
            }
        }

        if (interrupted) Thread.currentThread().interrupt()
    }

    // The end of a write is always near. Giving up earlier could count
    // bytes twice.
    private fun waitHere() {
        try {
            gate.wait()
        } catch (_: InterruptedException) {
            // Nothing interrupts these threads. See [await].
        }
    }

    private fun run() {

        while (true) {

            val block: Block
            val usable: Boolean

            synchronized(gate) {

                while (waiting.isEmpty()) {
                    if (closed) return
                    gate.wait()
                }

                block = waiting.removeFirst()
                usable = failure == null
            }

            val error = if (!usable) null else try {
                write(block.lease, block.position, block.data, block.count)
                null
            } catch (e: Throwable) {
                e
            }

            synchronized(gate) {

                if (error != null) failure = error

                free.addLast(block.data)

                val left = open.getValue(block.lease) - 1

                if (left == 0) {
                    open.remove(block.lease)
                } else {
                    open[block.lease] = left
                }

                gate.notifyAll()
            }
        }
    }

    companion object {

        const val BLOCK = 131072

        private const val MOST = 24L * 1024 * 1024

        /** Enough for a flush of 0.4 s at 60 MB/s, if there is memory. */
        fun reasonable(heap: Long = Runtime.getRuntime().maxMemory()) =
            minOf(MOST, heap / 8)
    }
}
