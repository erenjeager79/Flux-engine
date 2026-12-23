package com.flux.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F4.7 notification policy (P14): redaction by construction
 * (render inputs are a sanitized display name + counts —
 * URLs/credentials/paths have no path into the text),
 * percent math, and the update throttle.
 */
class FluxNotificationsTest {

    @Test
    fun sanitizeCollapsesControlAndWhitespace() {

        assertEquals(
            "my file.bin",
            FluxNotificationPolicy.sanitizeName(
                "my\nfile.bin"
            )
        )
        assertEquals(
            "a b c",
            FluxNotificationPolicy.sanitizeName("  a   b\tc ")
        )
    }

    @Test
    fun sanitizeRejectsBlankAndNull() {

        assertNull(FluxNotificationPolicy.sanitizeName(null))
        assertNull(FluxNotificationPolicy.sanitizeName(""))
        assertNull(FluxNotificationPolicy.sanitizeName("   "))
        assertNull(FluxNotificationPolicy.sanitizeName("\n\t"))
    }

    @Test
    fun sanitizeTruncatesToByteBudgetOnCharBoundary() {

        // 70 two-byte chars = 140 bytes > 120 budget.
        val name = "é".repeat(70)
        val cleaned = FluxNotificationPolicy.sanitizeName(name)

        assertTrue(cleaned != null)
        val value = cleaned!!
        assertTrue(
            value.toByteArray(Charsets.UTF_8).size <= 120
        )
        // No replacement char leaking from a split sequence.
        assertFalse(value.contains('\uFFFD'))
    }

    @Test
    fun renderPercentAndBody() {

        val rendered = FluxNotificationPolicy.render(
            displayName = "sample.bin",
            state = "DOWNLOADING",
            downloaded = 512L,
            total = 2048L
        )

        assertEquals(25, rendered.progressPercent)
        assertEquals(
            "sample.bin — 25%",
            rendered.title
        )
        assertEquals("512 B of 2 KiB", rendered.body)
    }

    @Test
    fun renderUnknownTotalIsIndeterminate() {

        val rendered = FluxNotificationPolicy.render(
            displayName = "sample.bin",
            state = "DOWNLOADING",
            downloaded = 2048L,
            total = null
        )

        assertNull(rendered.progressPercent)
        assertEquals(
            "sample.bin — downloading",
            rendered.title
        )
        assertEquals("2 KiB", rendered.body)
    }

    @Test
    fun renderTerminalStates() {

        val paused = FluxNotificationPolicy.render(
            "sample.bin", "PAUSED", 0L, 100L
        )
        assertEquals("sample.bin — paused", paused.title)

        val cancelled = FluxNotificationPolicy.render(
            "sample.bin", "CANCELLED", 10L, 100L,
            cancelled = true
        )
        assertEquals(
            "sample.bin — cancelled",
            cancelled.title
        )

        val failed = FluxNotificationPolicy.render(
            "sample.bin", "FAILED", 10L, 100L,
            failed = true
        )
        assertEquals("sample.bin — failed", failed.title)
    }

    @Test
    fun renderFallsBackToGenericName() {

        val rendered = FluxNotificationPolicy.render(
            null, "DOWNLOADING", 0L, null
        )
        assertEquals("Download — downloading", rendered.title)
    }

    @Test
    fun renderNeverContainsControlCharacters() {

        val rendered = FluxNotificationPolicy.render(
            displayName = "evil\r\nname\u0007.bin",
            state = "DOWNLOADING",
            downloaded = 1L,
            total = 2L
        )

        assertFalse(
            rendered.title.any {
                it.code < 0x20 || it.code == 0x7F
            }
        )
        assertFalse(
            rendered.body.any {
                it.code < 0x20 || it.code == 0x7F
            }
        )
    }

    @Test
    fun percentClampsAndHandlesZeroTotal() {

        assertEquals(
            100,
            FluxNotificationPolicy.render(
                "f", "DOWNLOADING", 9999L, 100L
            ).progressPercent
        )
        assertNull(
            FluxNotificationPolicy.render(
                "f", "DOWNLOADING", 0L, 0L
            ).progressPercent
        )
    }

    @Test
    fun throttleRequiresChangeAndInterval() {

        val throttle = FluxNotificationThrottle()

        assertTrue(throttle.shouldPost(1_000L, 10))
        // Same percent: suppressed regardless of time.
        assertFalse(throttle.shouldPost(5_000L, 10))
        // Changed percent but inside MIN_UPDATE_MS: suppressed.
        assertFalse(throttle.shouldPost(1_100L, 20))
        // Changed and interval elapsed: posts.
        assertTrue(throttle.shouldPost(1_300L, 20))
    }

    @Test
    fun throttleTerminalAlwaysPosts() {

        val throttle = FluxNotificationThrottle()

        assertTrue(throttle.shouldPost(1_000L, 10))
        assertTrue(
            throttle.shouldPost(
                1_010L, 10, terminal = true
            )
        )
    }

    @Test
    fun throttleIndeterminatePostsOnFirstCallOnly() {

        val throttle = FluxNotificationThrottle()

        assertTrue(throttle.shouldPost(0L, null))
        assertFalse(throttle.shouldPost(10_000L, null))
        assertTrue(
            throttle.shouldPost(
                10_010L, null, terminal = true
            )
        )
    }
}
