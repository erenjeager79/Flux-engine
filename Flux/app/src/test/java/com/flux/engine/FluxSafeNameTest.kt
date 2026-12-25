package com.flux.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets

/**
 * F1.8 filename-safety tests (P15 sections 10-11).
 *
 * Server-provided and URL-derived names are untrusted: traversal,
 * control/bidi characters must be neutralized and truncation must
 * respect UTF-8 byte budgets without losing extensions or splitting
 * Unicode code points.
 */
class FluxSafeNameTest {

    private fun utf8(value: String): Int =
        value.toByteArray(StandardCharsets.UTF_8).size

    @Test
    fun pathTraversalIsNeutralized() {

        val result = FluxSafeName.sanitize("../../etc/passwd")

        assertEquals("_.._etc_passwd", result)
        assertFalse(result.contains('/'))
        assertFalse(result.contains('\\'))
    }

    @Test
    fun unsafePunctuationIsReplaced() {

        val result = FluxSafeName.sanitize("a/b\\c:d*e?f\"g<h>i|j")

        assertEquals("a_b_c_d_e_f_g_h_i_j", result)
    }

    @Test
    fun controlCharactersAreReplaced() {

        val result = FluxSafeName.sanitize("bad\u0001name\u007F.mkv")

        assertEquals("bad_name_.mkv", result)
    }

    @Test
    fun bidiOverridesAreRemoved() {

        val result = FluxSafeName.sanitize("evil\u202Etxt.exe")

        assertEquals("eviltxt.exe", result)
        assertFalse(result.contains('\u202E'))
    }

    @Test
    fun blankAndDotsOnlyFallBackToSafeGeneratedName() {

        assertEquals(
            "FLUX-download.bin",
            FluxSafeName.sanitize("   ")
        )
        assertEquals(
            "FLUX-download.bin",
            FluxSafeName.sanitize("...")
        )
    }

    @Test
    fun leadingHiddenDotAndTrailingDotsAreStripped() {

        assertEquals(
            "hiddenfile",
            FluxSafeName.sanitize(".hiddenfile")
        )
        assertEquals(
            "name.pdf",
            FluxSafeName.sanitize("name.pdf. ")
        )
    }

    @Test
    fun ordinaryNameWithSpacesIsPreserved() {

        assertEquals(
            "normal file (2024).pdf",
            FluxSafeName.sanitize("normal file (2024).pdf")
        )
    }

    @Test
    fun longNamePreservesSimpleExtensionWithinByteBudget() {

        val result = FluxSafeName.sanitize("a".repeat(250) + ".pdf")

        assertEquals(180, utf8(result))
        assertTrue(result.endsWith(".pdf"))
    }

    @Test
    fun longNamePreservesCompoundExtensionWithinByteBudget() {

        val result = FluxSafeName.sanitize("b".repeat(250) + ".tar.gz")

        assertEquals(180, utf8(result))
        assertTrue(result.endsWith(".tar.gz"))
    }

    @Test
    fun longNameWithoutExtensionTruncatesToBudget() {

        val result = FluxSafeName.sanitize("c".repeat(300))

        assertEquals(180, utf8(result))
        assertFalse(result.contains('.'))
    }

    @Test
    fun overlongSuffixIsDroppedRatherThanEmitted() {

        val result = FluxSafeName.sanitize(
            "d".repeat(200) + "." + "e".repeat(30)
        )

        assertEquals(180, utf8(result))
        assertFalse(result.contains('.'))
    }

    @Test
    fun unicodeTruncationNeverSplitsCodePoint() {

        val emoji = "\uD83D\uDE00"
        val result = FluxSafeName.sanitize(
            emoji.repeat(100) + ".png"
        )

        assertEquals(180, utf8(result))
        assertTrue(result.endsWith(".png"))
        // 44 whole emoji (176 bytes) + ".png": no split surrogates.
        assertEquals(
            48,
            result.codePointCount(0, result.length)
        )
    }

    @Test
    fun minimumBudgetIsEnforced() {

        assertThrows(IllegalArgumentException::class.java) {
            FluxSafeName.sanitize("x", 31)
        }
    }

    @Test
    fun collisionSuffixReSanitizationStaysWithinBudget() {

        val name = FluxSafeName.sanitize("a".repeat(250) + ".pdf")
        val dot = name.lastIndexOf('.')
        val base = name.substring(0, dot)
        val ext = name.substring(dot)

        val unique = FluxSafeName.sanitize(
            base.take(80) + "_999999" + ext
        )

        assertTrue(unique.endsWith(".pdf"))
        assertTrue(unique.contains("_999999"))
        assertTrue(utf8(unique) <= 180)
    }
}
