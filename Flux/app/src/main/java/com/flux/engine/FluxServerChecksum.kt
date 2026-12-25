package com.flux.engine

import okio.ByteString.Companion.decodeBase64

/**
 * SHA-256 of the complete file, if the server states it.
 *
 * `Repr-Digest` and the older `Digest` describe the whole file even
 * on a partial response. `Content-Digest` only covers the bytes of
 * one response, so it is not used.
 */
object FluxServerChecksum {

    private val ENTRY = Regex(
        """(?:^|,)\s*sha-256=:?([A-Za-z0-9+/]{43}=):?\s*(?=,|$)""",
        RegexOption.IGNORE_CASE
    )

    fun sha256(header: (String) -> String?): String? =
        listOf("Repr-Digest", "Digest").firstNotNullOfOrNull { name ->
            header(name)
                ?.let { ENTRY.find(it) }
                ?.groupValues?.get(1)
                ?.decodeBase64()
                ?.takeIf { it.size == 32 }
                ?.hex()
        }
}
