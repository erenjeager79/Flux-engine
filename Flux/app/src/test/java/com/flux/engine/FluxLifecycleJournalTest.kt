package com.flux.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Round 10 evidence journal contract: append order is
 * preserved for readback, the file is capped, control
 * characters can never break the one-event-per-line
 * format, and a missing journal reads as empty.
 */
class FluxLifecycleJournalTest {

    private fun tempDir(): File =
        Files.createTempDirectory("flux-journal").toFile()

    @Test
    fun appendPreservesOrderAndTailLimits() {

        val dir = tempDir()

        FluxLifecycleJournal.append(dir, "SESSION_SAVE", "a=1")
        FluxLifecycleJournal.append(dir, "SESSION_LOAD", "b=2")
        FluxLifecycleJournal.append(dir, "SESSION_CLEAR", "c=3")

        val all = FluxLifecycleJournal.tail(dir, 30)
        assertEquals(3, all.size)
        assertTrue(all[0].contains("SESSION_SAVE"))
        assertTrue(all[1].contains("SESSION_LOAD"))
        assertTrue(all[2].contains("SESSION_CLEAR"))

        val lastTwo = FluxLifecycleJournal.tail(dir, 2)
        assertEquals(2, lastTwo.size)
        assertTrue(lastTwo[0].contains("SESSION_LOAD"))
        assertTrue(lastTwo[1].contains("SESSION_CLEAR"))
    }

    @Test
    fun appendCapsAtMaxLines() {

        val dir = tempDir()

        repeat(FluxLifecycleJournal.MAX_LINES + 25) {
            FluxLifecycleJournal.append(dir, "EV$it", "i=$it")
        }

        val tail = FluxLifecycleJournal.tail(
            dir, FluxLifecycleJournal.MAX_LINES + 50
        )

        assertEquals(
            FluxLifecycleJournal.MAX_LINES,
            tail.size
        )
        assertTrue(tail.last().contains("EV224"))
    }

    @Test
    fun sanitizesControlsAndMissingFileIsEmpty() {

        val dir = tempDir()

        assertTrue(FluxLifecycleJournal.tail(dir).isEmpty())

        FluxLifecycleJournal.append(
            dir, "EV\tENT", "line1\nline2\ttabbed"
        )

        val tail = FluxLifecycleJournal.tail(dir)

        assertEquals(1, tail.size)
        assertTrue(!tail[0].contains("\t\t"))
        assertTrue(tail[0].contains("line1 line2 tabbed"))
        // Exactly timestamp/event/detail columns survive.
        assertEquals(3, tail[0].split("\t").size)
    }
}
