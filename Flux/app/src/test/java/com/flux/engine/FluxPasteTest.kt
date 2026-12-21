package com.flux.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F5.5 paste parser (P16 SS10): HTTPS-only validation, no
 * arbitrary schemes, credentials rejected, multi-line
 * batches, and both duplicate policies.
 */
class FluxPasteTest {

    @Test
    fun singleHttpsLinkIsValid() {

        val result = FluxPasteParser.parse(
            "https://example.com/file.bin"
        )

        assertEquals(
            listOf("https://example.com/file.bin"),
            result.valid
        )
        assertTrue(result.invalid.isEmpty())
        assertEquals(0, result.duplicatesInBatch)
        assertEquals(0, result.skippedExisting)
    }

    @Test
    fun httpLinkRejectedAsUnsupportedScheme() {

        val result = FluxPasteParser.parse(
            "http://example.com/file.bin"
        )

        assertTrue(result.valid.isEmpty())
        assertEquals(
            FluxPasteInvalidReason.UNSUPPORTED_SCHEME,
            result.invalid.single().reason
        )
    }

    @Test
    fun arbitrarySchemesRejected() {

        val result = FluxPasteParser.parse(
            """
            ftp://example.com/file.bin
            intent://scan#Intent;scheme=zxing;end
            """.trimIndent()
        )

        assertTrue(result.valid.isEmpty())
        assertEquals(2, result.invalid.size)
        assertTrue(
            result.invalid.all {
                it.reason ==
                    FluxPasteInvalidReason.UNSUPPORTED_SCHEME
            }
        )
    }

    @Test
    fun credentialedUrlRejected() {

        val result = FluxPasteParser.parse(
            "https://user:pass@example.com/file.bin"
        )

        assertTrue(result.valid.isEmpty())
        assertEquals(
            FluxPasteInvalidReason.CREDENTIALS_NOT_ALLOWED,
            result.invalid.single().reason
        )
    }

    @Test
    fun malformedTextRejected() {

        val result = FluxPasteParser.parse(
            """
            not a url at all
            example.com/no-scheme.bin
            """.trimIndent()
        )

        assertTrue(result.valid.isEmpty())
        assertEquals(2, result.invalid.size)
        assertTrue(
            result.invalid.all {
                it.reason ==
                    FluxPasteInvalidReason.MALFORMED
            }
        )
    }

    @Test
    fun multiLineBatchTrimsAndIgnoresBlanks() {

        val result = FluxPasteParser.parse(
            """
              https://a.example/one.bin

            https://b.example/two.bin
            """.trimIndent()
        )

        assertEquals(
            listOf(
                "https://a.example/one.bin",
                "https://b.example/two.bin"
            ),
            result.valid
        )
        assertTrue(result.invalid.isEmpty())
    }

    @Test
    fun withinBatchDuplicatesRemovedAndCounted() {

        val result = FluxPasteParser.parse(
            """
            https://example.com/a.bin
            https://example.com/a.bin
            https://example.com/a.bin
            """.trimIndent()
        )

        assertEquals(1, result.valid.size)
        assertEquals(2, result.duplicatesInBatch)
    }

    @Test
    fun existingDuplicatesSkippedByDefault() {

        val result = FluxPasteParser.parse(
            "https://example.com/a.bin",
            existing = setOf("https://example.com/a.bin")
        )

        assertTrue(result.valid.isEmpty())
        assertEquals(1, result.skippedExisting)
    }

    @Test
    fun enqueueAnywayPolicyKeepsExisting() {

        val result = FluxPasteParser.parse(
            "https://example.com/a.bin",
            existing = setOf("https://example.com/a.bin"),
            policy = FluxDuplicatePolicy.ENQUEUE_ANYWAY
        )

        assertEquals(1, result.valid.size)
        assertEquals(0, result.skippedExisting)
    }

    @Test
    fun typedInputWinsOverClipboard() {

        // F8.1 I-1 regression: explicit typing must never
        // be silently overridden by clipboard content.
        assertEquals(
            "https://typed.example/a.bin",
            FluxPasteParser.chooseInput(
                typed = "https://typed.example/a.bin",
                clipboard = "https://clip.example/b.bin"
            )
        )
    }

    @Test
    fun clipboardUsedOnlyWhenFieldBlank() {

        assertEquals(
            "https://clip.example/b.bin",
            FluxPasteParser.chooseInput(
                typed = "   ",
                clipboard = "https://clip.example/b.bin"
            )
        )
        assertEquals(
            "",
            FluxPasteParser.chooseInput("", "")
        )
    }

    @Test
    fun mixedBatchReportsPerLineReasons() {

        val result = FluxPasteParser.parse(
            """
            https://ok.example/file.bin
            http://insecure.example/file.bin
            garbage
            """.trimIndent()
        )

        assertEquals(
            listOf("https://ok.example/file.bin"),
            result.valid
        )
        assertEquals(2, result.invalid.size)
        assertEquals(
            FluxPasteInvalidReason.UNSUPPORTED_SCHEME,
            result.invalid[0].reason
        )
        assertEquals(
            FluxPasteInvalidReason.MALFORMED,
            result.invalid[1].reason
        )
        assertEquals(
            "http://insecure.example/file.bin",
            result.invalid[0].line
        )
    }
}
