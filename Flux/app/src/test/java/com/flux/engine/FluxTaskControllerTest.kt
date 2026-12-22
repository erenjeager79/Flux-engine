package com.flux.engine

import java.util.concurrent.atomic.AtomicInteger
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F4.1 controller extraction (P12 SS02/SS05): application-
 * scoped controller owns task creation, generation-based
 * supersede/cancel, finish clearing, and diagnostics —
 * the Activity is a client only.
 */
class FluxTaskControllerTest {

    private fun countingController(
        created: AtomicInteger
    ): FluxTaskController =
        FluxTaskController { config ->

            created.incrementAndGet()

            FluxEngine(
                config.client,
                config.learnedWorkers,
                config.headerGatedActivation,
                config.adaptiveV2,
                config.rangeV2,
                config.tailPlanV2,
                config.storageGate
            )
        }

    private fun config() =
        FluxTaskConfig(OkHttpClient())

    @Test
    fun startRegistersActiveAndBumpsGeneration() {

        val created = AtomicInteger(0)
        val controller = countingController(created)

        val first = controller.start(config())
        assertEquals(1L, controller.generation)
        assertSame(first, controller.active)
        assertEquals(1, created.get())

        val second = controller.start(config())
        assertEquals(2L, controller.generation)
        assertSame(second, controller.active)
        assertEquals(2, created.get())
    }

    @Test
    fun startSupersedesAndCancelsPreviousTask() {

        val controller = countingController(AtomicInteger(0))

        val first = controller.start(config())
        assertFalse(first.isCancelled())

        controller.start(config())

        assertTrue(
            "superseded task must be cancelled",
            first.isCancelled()
        )
    }

    @Test
    fun finishClearsOnlyTheMatchingTask() {

        val controller = countingController(AtomicInteger(0))

        val first = controller.start(config())
        val second = controller.start(config())

        controller.finish(first)
        assertSame(second, controller.active)

        controller.finish(second)
        assertNull(controller.active)
    }

    @Test
    fun cancelWithoutTaskIsFalseAndDiagnosticsFallsBack() {

        val controller = countingController(AtomicInteger(0))

        assertFalse(controller.cancelActive())

        val idle = controller.diagnosticsText()
        assertTrue(idle.contains("FLUX DIAGNOSTICS"))
        assertTrue(idle.contains("Phase: BOOT"))

        controller.start(config())
        assertTrue(controller.cancelActive())

        val activeText = controller.diagnosticsText()
        assertTrue(activeText.contains("FLUX DIAGNOSTICS"))
        assertFalse(activeText.contains("http"))
    }
}
