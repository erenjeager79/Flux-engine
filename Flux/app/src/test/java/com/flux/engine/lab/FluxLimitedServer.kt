package com.flux.engine.lab

import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * A small web server with the limits of real download servers. Its
 * file is calculated from the position, so its size costs no memory.
 */
class FluxLimitedServer(
    private val size: Long,
    private val bytesPerSecondEach: Long = 20_000_000L,
    private val delayMs: Long = 20L
) : AutoCloseable {

    /** Most answers at once. More are refused with [refusal]. */
    @Volatile
    var allowed = Int.MAX_VALUE

    /** An HTTP status, or 0 to close the connection. */
    @Volatile
    var refusal = 429

    @Volatile
    var retryAfter: String? = null

    /** The next answers that are refused although there is room. */
    val refuseNext = AtomicInteger(0)

    /** Open answers stay silent, like after a lost network. */
    @Volatile
    var silent = false

    /** Breaks one connection after every so many bytes. */
    @Volatile
    var breakEvery = Long.MAX_VALUE

    val serving = AtomicInteger(0)
    val refused = AtomicInteger(0)
    val requests = AtomicInteger(0)
    val sent = AtomicLong(0L)

    // System.nanoTime() of every request.
    val times: MutableList<Long> =
        Collections.synchronizedList(ArrayList())

    private val open = Collections.synchronizedSet(HashSet<Socket>())
    private val socket =
        ServerSocket(0, 200, InetAddress.getLoopbackAddress())

    val url = "http://127.0.0.1:${socket.localPort}/file.bin"

    init {
        daemon {
            while (!socket.isClosed) {
                val client = try {
                    socket.accept()
                } catch (_: Exception) {
                    return@daemon
                }
                open.add(client)
                daemon {
                    try {
                        client.use { talk(it) }
                    } catch (_: Exception) {
                        // The other side closed the connection.
                    } finally {
                        open.remove(client)
                    }
                }
            }
        }
    }

    private fun daemon(work: () -> Unit) {
        Thread(work).apply { isDaemon = true }.start()
    }

    private fun talk(client: Socket) {

        client.tcpNoDelay = true

        val input = client.getInputStream().bufferedReader()
        val output = client.getOutputStream()

        while (true) {

            var range = 0L..size - 1
            var partial = false

            input.readLine() ?: return

            while (true) {
                val line = input.readLine() ?: return
                if (line.isEmpty()) break
                if (line.startsWith("Range:", true)) {
                    val (from, to) = line.substringAfter("bytes=")
                        .trim().split("-")
                    range = from.toLong()..(to.toLongOrNull() ?: size - 1)
                    partial = true
                }
            }

            times.add(System.nanoTime())
            requests.incrementAndGet()

            Thread.sleep(delayMs)

            val room = serving.incrementAndGet() <= allowed

            try {
                if (!room || refuseNext.getAndUpdate {
                        maxOf(0, it - 1)
                    } > 0
                ) {
                    refused.incrementAndGet()
                    if (refusal == 0) return
                    val wait = retryAfter
                        ?.let { "Retry-After: $it\r\n" }.orEmpty()
                    output.write(
                        ("HTTP/1.1 $refusal No\r\n$wait" +
                            "Content-Length: 0\r\n\r\n").toByteArray()
                    )
                    output.flush()
                    continue
                }

                val length = range.last - range.first + 1

                output.write(
                    (
                        (if (partial) "HTTP/1.1 206 Partial Content\r\n" +
                            "Content-Range: bytes ${range.first}-" +
                            "${range.last}/$size\r\n"
                        else "HTTP/1.1 200 OK\r\n") +
                            "ETag: \"one\"\r\n" +
                            "Accept-Ranges: bytes\r\n" +
                            "Content-Type: application/octet-stream\r\n" +
                            "Content-Length: $length\r\n\r\n"
                        ).toByteArray()
                )

                body(output, range.first, range.last + 1)
                output.flush()
            } finally {
                serving.decrementAndGet()
            }
        }
    }

    private fun body(output: OutputStream, from: Long, to: Long) {

        val block = ByteArray(32 * 1024)
        val started = System.nanoTime()
        var position = from

        while (position < to) {

            while (silent) Thread.sleep(50L)

            val count = minOf(block.size.toLong(), to - position).toInt()

            fill(block, position, count)
            output.write(block, 0, count)
            position += count

            val before = sent.getAndAdd(count.toLong())
            if (
                breakEvery < Long.MAX_VALUE &&
                before / breakEvery != (before + count) / breakEvery
            ) throw java.io.IOException("Break")

            val due = (position - from) * 1_000_000_000L /
                bytesPerSecondEach
            val early = due - (System.nanoTime() - started)
            if (early > 1_000_000L) Thread.sleep(early / 1_000_000L)
        }
    }

    override fun close() {
        silent = false
        socket.close()
        synchronized(open) { open.toList() }
            .forEach { runCatching { it.close() } }
    }

    companion object {

        /** Every position has its own value within about 16 MiB. */
        fun fill(target: ByteArray, position: Long, count: Int) {
            for (i in 0 until count) {
                val at = position + i
                target[i] = (at + (at shr 8) * 31 + (at shr 16) * 7)
                    .toByte()
            }
        }

        /** First wrong position of [file], or -1. */
        fun firstError(file: java.io.File, size: Long): Long {

            if (file.length() != size) return minOf(file.length(), size)

            val read = ByteArray(1024 * 1024)
            val wanted = ByteArray(read.size)
            var position = 0L

            file.inputStream().use { input ->
                while (position < size) {
                    val count = input.readNBytes(read, 0, read.size)
                    fill(wanted, position, count)
                    for (i in 0 until count) {
                        if (read[i] != wanted[i]) return position + i
                    }
                    position += count
                }
            }

            return -1L
        }
    }
}
