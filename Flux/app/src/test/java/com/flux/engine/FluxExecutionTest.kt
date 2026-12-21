package com.flux.engine

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F4.6 execution registry + tokens (P12 SS05–SS07): stale
 * cleanup cannot remove a new execution, duplicate
 * registration is refused, per-task serialization holds
 * while distinct tasks run in parallel, and the controller's
 * token lifecycle gates callbacks by generation.
 */
class FluxExecutionTest {

    private val taskId = FluxTaskId("task-a")

    private fun token(generation: Long) =
        FluxExecutionToken(taskId, generation)

    @Test
    fun registerOwnsReleaseSemantics() {

        val registry = FluxExecutionRegistry()
        val token = token(1L)

        assertFalse(registry.owns(token))
        assertTrue(registry.register(token))
        assertTrue(registry.owns(token))
        assertEquals(1, registry.activeCount())

        assertTrue(registry.release(token))
        assertFalse(registry.owns(token))
        assertEquals(0, registry.activeCount())
    }

    @Test
    fun staleReleaseCannotRemoveNewExecution() {

        val registry = FluxExecutionRegistry()
        val first = token(1L)
        val second = token(2L)

        assertTrue(registry.register(first))
        assertTrue(registry.release(first))
        assertTrue(registry.register(second))

        // Stale cleanup carrying generation 1 must be harmless.
        assertFalse(registry.release(first))
        assertTrue(registry.owns(second))
        assertEquals(second, registry.tokenFor(taskId))
    }

    @Test
    fun duplicateRegistrationRejected() {

        val registry = FluxExecutionRegistry()

        assertTrue(registry.register(token(1L)))
        assertFalse(registry.register(token(2L)))
        assertTrue(registry.owns(token(1L)))
    }

    @Test
    fun tokenAndIdValidation() {

        assertThrows(IllegalArgumentException::class.java) {
            FluxExecutionToken(taskId, 0L)
        }
        assertThrows(IllegalArgumentException::class.java) {
            FluxTaskId("  ")
        }
    }

    @Test
    fun concurrentRegisterReleaseKeepsSingleOwnerInvariant() {

        val registry = FluxExecutionRegistry()
        val violations = AtomicInteger(0)
        val successes = AtomicInteger(0)
        val startLatch = CountDownLatch(1)

        val threads = (0 until 8).map { threadIndex ->

            Thread {

                startLatch.await()

                repeat(2_000) { iteration ->

                    val mine = FluxExecutionToken(
                        taskId,
                        threadIndex * 1_000_000L + iteration + 1L
                    )

                    if (registry.register(mine)) {

                        successes.incrementAndGet()

                        // Only our own release can remove our
                        // token; ownership must be stable here.
                        if (!registry.owns(mine)) {
                            violations.incrementAndGet()
                        }

                        registry.release(mine)

                        if (registry.owns(mine)) {
                            violations.incrementAndGet()
                        }
                    }
                }
            }
        }

        threads.forEach { it.start() }
        startLatch.countDown()
        threads.forEach { it.join(30_000) }

        assertEquals(0, violations.get())
        assertTrue(successes.get() > 0)

        registry.tokenFor(taskId)?.let {
            assertTrue(registry.release(it))
        }
        assertEquals(0, registry.activeCount())
        assertNull(registry.tokenFor(taskId))
    }

    @Test
    fun serializerOrdersSameTaskCommands() = runBlocking {

        val serializer = FluxTaskCommandSerializer()
        val inFlight = AtomicInteger(0)
        val maxInFlight = AtomicInteger(0)

        suspend fun work() {

            serializer.withTask(taskId) {

                val now = inFlight.incrementAndGet()
                maxInFlight.updateAndGet { v -> maxOf(v, now) }
                delay(30)
                inFlight.decrementAndGet()
            }
        }

        val a = async(Dispatchers.Default) { work() }
        val b = async(Dispatchers.Default) { work() }
        a.await()
        b.await()

        assertEquals(1, maxInFlight.get())
    }

    @Test
    fun serializerDoesNotBlockOtherTasks() = runBlocking {

        val serializer = FluxTaskCommandSerializer()
        val gate = CountDownLatch(1)
        val released = AtomicInteger(0)

        val a = async(Dispatchers.Default) {

            serializer.withTask(FluxTaskId("task-a")) {

                if (gate.await(5, TimeUnit.SECONDS)) {
                    released.incrementAndGet()
                }
            }
        }

        delay(100)

        val b = async(Dispatchers.Default) {

            serializer.withTask(FluxTaskId("task-b")) {
                gate.countDown()
            }
        }

        b.await()
        a.await()

        assertEquals(1, released.get())
    }

    @Test
    fun controllerTokenLifecycleGatesCallbacks() {

        val controller = FluxTaskController()

        assertNull(controller.currentToken())

        val firstTask = controller.start(
            FluxTaskConfig(OkHttpClient())
        )
        val firstToken = controller.currentToken()
        assertEquals(1L, firstToken?.generation)
        assertTrue(controller.accepts(firstToken!!))

        val secondTask = controller.start(
            FluxTaskConfig(OkHttpClient())
        )
        assertTrue(
            "superseded engine must be cancelled",
            firstTask.isCancelled()
        )
        val secondToken = controller.currentToken()
        assertEquals(2L, secondToken?.generation)

        // Stale generation: rejected everywhere.
        assertFalse(controller.accepts(firstToken))
        assertFalse(controller.finish(firstToken))
        assertEquals(secondTask, controller.active)
        assertEquals(1, controller.registryActiveCount())

        assertTrue(controller.finish(secondToken!!))
        assertNull(controller.active)
        assertFalse(controller.accepts(secondToken))
        assertEquals(0, controller.registryActiveCount())
    }
}
