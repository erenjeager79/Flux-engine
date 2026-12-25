package com.flux.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FluxServerChecksumTest {

    // SHA-256 of an empty file.
    private val base64 = "47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU="

    private val hex =
        "e3b0c44298fc1c149afbf4c8996fb924" +
            "27ae41e4649b934ca495991b7852b855"

    private fun read(vararg headers: Pair<String, String>) =
        FluxServerChecksum.sha256(headers.toMap()::get)

    @Test
    fun wholeFileDigestsAreRead() {

        assertEquals(hex, read("Digest" to "SHA-256=$base64"))
        assertEquals(hex, read("Repr-Digest" to "sha-256=:$base64:"))
        assertEquals(
            hex,
            read("Digest" to "md5=AAAA==, sha-256=$base64")
        )
    }

    @Test
    fun otherHeadersAreNotMistakenForTheFile() {

        // Covers only one response, not the whole file.
        assertNull(read("Content-Digest" to "sha-256=:$base64:"))
        assertNull(read("Digest" to "sha-256=short"))
        assertNull(read("Digest" to "sha-512=$base64"))
        assertNull(read())
    }
}
