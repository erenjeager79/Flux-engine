package com.flux.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class FluxLearningStartTest {

    private val learning = FluxLearning(RuntimeEnvironment.getApplication())
    private val network = learning.network()

    private fun start(host: String, requested: Int = 0, most: Int = 16) =
        learning.decide(host, network, 0, requested, most).workers

    @Test
    fun oneGoodDownloadIsEnoughForABetterStart() {

        assertEquals(4, start("a.example"))

        learning.rememberStart("a.example", network, 8)

        assertEquals(8, start("a.example"))
        assertEquals(4, start("b.example"))

        // The user's choice and ceiling still come first.
        assertEquals(2, start("a.example", requested = 2))
        assertEquals(6, start("a.example", most = 6))

        learning.rememberStart("a.example", network, 12)

        assertEquals(12, start("a.example"))
    }

    @Test
    fun aServerWithDifferentFilesIsRemembered() {

        assertTrue(learning.trusts("a.example"))

        learning.distrust("a.example")

        assertFalse(learning.trusts("a.example"))
        assertTrue(learning.trusts("b.example"))
    }
}
