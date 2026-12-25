package com.flux.engine

import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.Locale

data class IntegrityResult(
    val bytes: Long,
    val sha256: String,
    val signature: String
)

/** The stored bytes are not the requested file, so discard them. */
class FluxRejectedException(message: String) :
    IOException(message)

object FluxGuard {

    private const val BUFFER = 262144
    const val HEADER = 4096

    private val hex =
        "0123456789abcdef".toCharArray()

    private fun hashString(bytes: ByteArray): String {

        val result = StringBuilder(bytes.size * 2)

        for (b in bytes) {

            val value = b.toInt() and 255

            result.append(hex[value ushr 4])
            result.append(hex[value and 15])
        }

        return result.toString()
    }

    fun validHash(value: String): Boolean {
        return value.matches(
            Regex("[a-fA-F0-9]{64}")
        )
    }

    fun identify(
        header: ByteArray,
        length: Int,
        filename: String
    ): String {

        if (length == 0) {
            throw IOException("Empty downloaded file")
        }

        val text = String(
            header,
            0,
            length,
            Charsets.UTF_8
        ).removePrefix("\uFEFF")
            .trimStart()
            .lowercase(Locale.US)

        val html =
            text.startsWith("<!doctype html") ||
            text.startsWith("<html") ||
            text.startsWith("<head>") ||
            text.startsWith("<body>") ||
            text.startsWith("<script")

        if (html) {
            throw FluxRejectedException(
                "HTML webpage received instead of file"
            )
        }

        val extension = filename
            .substringAfterLast('.', "")
            .lowercase(Locale.US)

        val mp4 = length >= 12 &&
            String(
                header,
                4,
                4,
                Charsets.US_ASCII
            ) == "ftyp"

        val zip = length >= 4 &&
            header[0] == 0x50.toByte() &&
            header[1] == 0x4B.toByte()

        val pdf = length >= 5 &&
            String(
                header,
                0,
                5,
                Charsets.US_ASCII
            ) == "%PDF-"

        val jpeg = length >= 3 &&
            header[0] == 0xFF.toByte() &&
            header[1] == 0xD8.toByte() &&
            header[2] == 0xFF.toByte()

        val png = length >= 8 &&
            header[0] == 0x89.toByte() &&
            header[1] == 0x50.toByte() &&
            header[2] == 0x4E.toByte() &&
            header[3] == 0x47.toByte() &&
            header[4] == 0x0D.toByte() &&
            header[5] == 0x0A.toByte() &&
            header[6] == 0x1A.toByte() &&
            header[7] == 0x0A.toByte()

        val webm = length >= 4 &&
            header[0] == 0x1A.toByte() &&
            header[1] == 0x45.toByte() &&
            header[2] == 0xDF.toByte() &&
            header[3] == 0xA3.toByte()

        if (
            extension in setOf("mp4", "m4v", "m4a") &&
            !mp4
        ) {
            throw FluxRejectedException(
                "Missing expected MP4 signature"
            )
        }

        if (extension == "apk" && !zip) {
            throw FluxRejectedException(
                "Missing expected APK signature"
            )
        }

        return when {
            mp4 -> "ISO BMFF / MP4 family"
            zip -> "ZIP family"
            pdf -> "PDF"
            jpeg -> "JPEG"
            png -> "PNG"
            webm -> "WebM / Matroska family"
            else -> "Unrecognized / generic binary"
        }
    }

    /**
     * Round 13 (Task 32): the publication expectation must
     * be the server total captured at probe/open time,
     * never the engine's own byte accounting — expecting
     * `result.bytes` would bless a truncated transfer as
     * complete (the engine grading its own homework).
     * Both publication branches verify the WHOLE stored
     * file, so the server total is the right expectation
     * in fresh and resumed transfers alike. Falls back to
     * the engine figure only when no server total exists
     * (unknown-length response).
     */
    fun publicationExpectedSize(
        serverTotalBytes: Long,
        engineBytes: Long
    ): Long =
        if (serverTotalBytes > 0L) {
            serverTotalBytes
        } else {
            engineBytes
        }

    fun verify(
        input: InputStream,
        filename: String,
        expectedSize: Long,
        expectedHash: String,
        output: java.io.OutputStream? = null,

        // The beginning that was read before. [input] continues there.
        early: FluxEarlyHash.Part? = null,
        cancelled: () -> Boolean
    ): IntegrityResult {

        val digest = early?.digest
            ?: MessageDigest.getInstance("SHA-256")

        val buffer = ByteArray(BUFFER)
        val header = ByteArray(HEADER)

        var bytes = early?.bytes ?: 0L
        var headerSize = early?.header?.size ?: 0

        early?.header?.copyInto(header)

        while (true) {

            if (cancelled()) {
                throw IOException("Cancelled")
            }

            val count = input.read(buffer)

            if (count == -1) break
            if (count == 0) continue

            if (headerSize < HEADER) {

                val amount = minOf(
                    HEADER - headerSize,
                    count
                )

                System.arraycopy(
                    buffer,
                    0,
                    header,
                    headerSize,
                    amount
                )

                headerSize += amount
            }

            output?.write(buffer, 0, count)

            digest.update(buffer, 0, count)

            bytes += count

            if (
                expectedSize >= 0 &&
                bytes > expectedSize
            ) {
                throw FluxRejectedException(
                    "Unexpected extra stored bytes"
                )
            }
        }

        if (bytes != expectedSize) {
            throw FluxRejectedException(
                "Integrity failure: incorrect file size"
            )
        }

        val signature = identify(
            header,
            headerSize,
            filename
        )

        val hash = hashString(digest.digest())

        if (
            expectedHash.isNotEmpty() &&
            !hash.equals(expectedHash, true)
        ) {
            // Not a rejection of the stored bytes: the expected
            // value may simply have been typed incorrectly.
            throw IOException(
                "SHA-256 mismatch: file rejected"
            )
        }

        return IntegrityResult(
            bytes,
            hash,
            signature
        )
    }
}
