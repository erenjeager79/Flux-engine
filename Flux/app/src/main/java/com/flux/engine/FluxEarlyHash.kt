package com.flux.engine

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.security.MessageDigest

/**
 * Calculates the file's SHA-256 while it still downloads, so that a
 * large file does not have to be read again at the end.
 *
 * It only reads the finished beginning of the file, which is never
 * written again. The bytes come from the file itself, after Android has
 * accepted them, so the result can also be compared with a checksum.
 */
class FluxEarlyHash(
    private val channel: FileChannel,

    // Length of the finished beginning. Negative ends the calculation.
    private val finished: () -> Long,
    private val pollMs: Long = 1_000L,
    private val bytesPerSecond: Long = 200_000_000L
) {

    /** The part that is done. [digest] continues after [bytes]. */
    class Part(
        val bytes: Long,
        val digest: MessageDigest,
        val header: ByteArray
    )

    private val digest = MessageDigest.getInstance("SHA-256")
    private val header = java.io.ByteArrayOutputStream()
    private var position = 0L

    @Volatile
    private var running = true

    @Volatile
    private var valid = true

    private val thread = Thread({ work() }, "flux-hash").apply {
        isDaemon = true
        priority = Thread.MIN_PRIORITY
    }

    fun start(): FluxEarlyHash = apply { thread.start() }

    /** Ends the thread. Null if the file must be read completely. */
    fun stop(): Part? {

        running = false

        // Never interrupted, because that would close the channel.
        while (true) {
            try {
                thread.join()
                break
            } catch (_: InterruptedException) {
                return null
            }
        }

        return if (valid && position > 0L) {
            Part(position, digest, header.toByteArray())
        } else {
            null
        }
    }

    private fun work() {

        val buffer = ByteBuffer.allocate(BLOCK)

        try {
            while (running) {

                val end = finished()

                if (end < 0L || end < position) {
                    valid = false
                    return
                }

                if (end - position < BLOCK) {
                    pause(pollMs)
                    continue
                }

                buffer.clear()

                val count = channel.read(buffer, position)

                if (count <= 0) {
                    valid = false
                    return
                }

                if (header.size() < FluxGuard.HEADER) {
                    header.write(
                        buffer.array(), 0,
                        minOf(FluxGuard.HEADER - header.size(), count)
                    )
                }

                digest.update(buffer.array(), 0, count)
                position += count

                // Leaves the storage free for the download.
                pause(count * 1000L / bytesPerSecond)
            }
        } catch (_: IOException) {
            valid = false
        }
    }

    private fun pause(ms: Long) {
        val until = System.nanoTime() + ms * 1_000_000L
        while (running) {
            val left = (until - System.nanoTime()) / 1_000_000L
            if (left <= 0L) return
            Thread.sleep(minOf(left, 50L))
        }
    }

    private companion object {
        const val BLOCK = 1024 * 1024
    }
}
