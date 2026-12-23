package com.flux.engine

import java.io.File
import java.net.URLDecoder
import java.net.URLEncoder

/** One download as the user asked for it. */
data class FluxOrder(
    // Names the saved progress, also after the link was replaced.
    val url: String,
    // Address to download from now.
    val link: String = url,
    val expectedHash: String = "",
    val workers: Int = 0,
    val transport: Int = 0,
    // The user pasted [link] to continue an unfinished file.
    val relinked: Boolean = false
)

/**
 * Remembers the current download, so that Android can restart it
 * after ending the app to free memory.
 */
class FluxOrderStore(private val directory: File) {

    data class Stored(
        val order: FluxOrder,
        // False after a pause, a stop or a failure.
        val running: Boolean
    )

    private val file = File(directory, "current-download.txt")

    @Synchronized
    fun save(order: FluxOrder, running: Boolean) {

        directory.mkdirs()

        val temporary = File(directory, file.name + ".tmp")

        temporary.writeText(
            listOf(
                VERSION,
                order.url,
                order.link,
                order.expectedHash,
                order.workers.toString(),
                order.transport.toString(),
                running.toString()
            ).joinToString("\n", postfix = "\n") {
                URLEncoder.encode(it, "UTF-8")
            }
        )

        if (!temporary.renameTo(file)) temporary.delete()
    }

    @Synchronized
    fun load(): Stored? = runCatching {

        val lines = file.readLines()
            .map { URLDecoder.decode(it, "UTF-8") }

        check(lines.size == 7 && lines[0] == VERSION)

        Stored(
            FluxOrder(
                lines[1],
                lines[2],
                lines[3],
                lines[4].toInt(),
                lines[5].toInt()
            ),
            lines[6].toBooleanStrict()
        )

    }.getOrNull()

    @Synchronized
    fun clear() {
        file.delete()
    }

    private companion object {
        const val VERSION = "flux-order-1"
    }
}
