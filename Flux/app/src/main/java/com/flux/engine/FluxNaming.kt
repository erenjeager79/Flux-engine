package com.flux.engine

/** Chooses the name and type of a file from headers and content. */
object FluxNaming {

    data class Named(val name: String, val mime: String)

    /** Extensions that servers often get wrong. */
    private val DOUBTFUL =
        setOf("bin", "zip", "mkv", "webm", "mp4", "mov", "m4v")

    fun fromHeaders(
        disposition: String?,
        contentType: String?,
        finalUrl: String,
        originalUrl: String
    ): Named {

        val mime = contentType?.substringBefore(';')?.trim()
            ?.ifEmpty { null }
            ?: "application/octet-stream"

        return Named(
            FluxSafeName.sanitize(
                FluxFileNameResolver.resolve(
                    disposition, finalUrl, originalUrl, mime
                )
            ),
            mime
        )
    }

    /** Corrects [named] if the first bytes clearly contradict it. */
    fun corrected(named: Named, head: ByteArray?): Named {

        if (head == null || head.isEmpty()) return named

        val dot = named.name.lastIndexOf('.')

        val extension =
            if (dot > 0) named.name.substring(dot + 1).lowercase()
            else null

        if (extension != null && extension !in DOUBTFUL) return named

        val better = FluxContentSniffer.correctedName(named.name, head)
            ?: FluxContentSniffer.contradictionCorrection(
                named.name, head
            )
            ?: return named

        return Named(
            FluxSafeName.sanitize(better.first),
            better.second.mimeType
        )
    }
}
