package com.flux.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException

class FluxGuardTest {

    @Test
    fun knownSHA256Matches() {

        val data = "abc".toByteArray()

        val expected =
            "ba7816bf8f01cfea414140de5dae2223" +
            "b00361a396177a9cb410ff61f20015ad"

        val result = FluxGuard.verify(
            ByteArrayInputStream(data),
            "fixture.bin",
            3L,
            expected
        ) { false }

        assertEquals(expected, result.sha256)
        assertEquals(3L, result.bytes)
    }

    @Test(expected = IOException::class)
    fun wrongChecksumRejected() {

        val data = "abc".toByteArray()

        FluxGuard.verify(
            ByteArrayInputStream(data),
            "fixture.bin",
            3L,
            "0".repeat(64)
        ) { false }
    }

    @Test(expected = IOException::class)
    fun webpageRejected() {

        val data =
            "<!DOCTYPE html><html>Error</html>".toByteArray()

        FluxGuard.verify(
            ByteArrayInputStream(data),
            "movie.mp4",
            data.size.toLong(),
            ""
        ) { false }
    }

    @Test(expected = IOException::class)
    fun fakeMP4Rejected() {

        val data =
            "not a video file".toByteArray()

        FluxGuard.verify(
            ByteArrayInputStream(data),
            "movie.mp4",
            data.size.toLong(),
            ""
        ) { false }
    }

    @Test
    fun mp4HeaderRecognized() {

        val data = byteArrayOf(
            0, 0, 0, 20,
            102, 116, 121, 112,
            105, 115, 111, 109,
            0, 0, 0, 0,
            105, 115, 111, 109
        )

        val result = FluxGuard.verify(
            ByteArrayInputStream(data),
            "video.mp4",
            data.size.toLong(),
            ""
        ) { false }

        assertTrue(
            result.signature.contains("MP4")
        )
    }

    @Test(expected = IOException::class)
    fun truncatedFileRejected() {

        val data = "abc".toByteArray()

        FluxGuard.verify(
            ByteArrayInputStream(data),
            "file.bin",
            500L,
            ""
        ) { false }
    }

    @Test(expected = IOException::class)
    fun emptyFileRejected() {

        FluxGuard.verify(
            ByteArrayInputStream(ByteArray(0)),
            "empty.bin",
            0L,
            ""
        ) { false }
    }

    @Test(expected = IOException::class)
    fun cancelledVerificationStops() {

        val data = ByteArray(1024)

        FluxGuard.verify(
            ByteArrayInputStream(data),
            "file.bin",
            data.size.toLong(),
            ""
        ) { true }
    }

    @Test
    fun hashFormatValidation() {

        assertTrue(
            FluxGuard.validHash("a".repeat(64))
        )

        assertFalse(
            FluxGuard.validHash("a".repeat(63))
        )

        assertFalse(
            FluxGuard.validHash("z".repeat(64))
        )
    }
}
