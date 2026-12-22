package com.flux.engine.persistence

import com.flux.engine.FluxCoverageInterval
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * F4.4 pause/cancel/resume protocols (P12 SS09–SS11):
 * PAUSED only after quiescence + proven checkpoint, no
 * delete under an active writer, generation invalidation,
 * resume of exact durable gaps with identity validation.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FluxTaskProtocolTest {

    private lateinit var db: FluxDatabase
    private lateinit var checkpoints: FluxCheckpointService
    private lateinit var protocol: FluxTaskProtocol

    @Before
    fun setUp() {

        db = androidx.room.Room
            .inMemoryDatabaseBuilder(
                RuntimeEnvironment.getApplication(),
                FluxDatabase::class.java
            )
            .allowMainThreadQueries()
            .build()

        checkpoints = FluxCheckpointService(db) { 42_000L }
        protocol = FluxTaskProtocol(db, checkpoints) { 42_000L }
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun seed(
        state: String = "DOWNLOADING",
        generation: Long = 7L,
        revision: Long = 3L,
        expectedBytes: Long = 400L
    ) = runBlocking {

        db.tasks().insert(
            FluxTaskEntity(
                id = "task-1",
                generation = generation,
                state = state,
                executionPhase = "CRUISE",
                resourceReference = null,
                resourceHost = "example.invalid",
                strongETag = "\"v1\"",
                lastModified = null,
                expectedBytes = expectedBytes,
                stageRelativePath = "task-1.part",
                destinationReference = null,
                displayName = "sample.bin",
                mimeType = "application/octet-stream",
                durableBytes = 0L,
                retryCount = 0,
                retryNotBeforeEpochMs = null,
                priority = 0,
                requestedWorkers = 4,
                createdEpochMs = 100L,
                updatedEpochMs = 100L,
                checkpointRevision = revision,
                failureCategory = null
            )
        )
    }

    private fun seedRanges(generation: Long) = runBlocking {

        db.ranges().insertAll(
            listOf(
                FluxDurableRangeEntity("task-1", generation, 0L, 100L),
                FluxDurableRangeEntity("task-1", generation, 200L, 300L)
            )
        )
    }

    @Test
    fun pausePublishesOnlyAfterQuiesceAndCheckpoint() =
        runBlocking {

            seed()
            val order = mutableListOf<String>()

            val result = protocol.pause(
                taskId = "task-1",
                generation = 7L,
                quiesce = {

                    // PAUSING is durable before workers stop.
                    assertEquals(
                        "PAUSING",
                        db.tasks().get("task-1")?.state
                    )
                    order.add("quiesced")
                    listOf(FluxCoverageInterval(0L, 100L))
                },
                syncStorage = {

                    // Still PAUSING during sync+checkpoint.
                    val state = runBlocking {
                        db.tasks().get("task-1")?.state
                    }
                    order.add("sync:$state")
                }
            )

            assertEquals(
                FluxTaskProtocol.PauseResult.Paused,
                result
            )
            assertEquals(
                listOf("quiesced", "sync:PAUSING"),
                order
            )

            val task = db.tasks().get("task-1")
            assertEquals("PAUSED", task?.state)
            assertEquals(4L, task?.checkpointRevision)
            assertEquals(100L, task?.durableBytes)
        }

    @Test
    fun pauseCheckpointFailureStaysPausing() = runBlocking {

        seed()

        val result = protocol.pause(
            taskId = "task-1",
            generation = 7L,
            quiesce = { listOf(FluxCoverageInterval(0L, 100L)) },
            syncStorage = { throw IOException("fsync failed") }
        )

        assertEquals(
            FluxTaskProtocol.PauseResult.CheckpointFailed,
            result
        )
        assertEquals(
            "PAUSING",
            db.tasks().get("task-1")?.state
        )
        assertEquals(
            3L,
            db.tasks().get("task-1")?.checkpointRevision
        )
    }

    @Test
    fun pauseRuntimeFailureAlsoClassifiedNotThrown() =
        runBlocking {

            // F8.1 E-1 regression: database-layer failures
            // surface as runtime exceptions, not IOException.
            // Pause must classify them CheckpointFailed and
            // stay PAUSING instead of escaping to the caller.
            seed()

            val result = protocol.pause(
                taskId = "task-1",
                generation = 7L,
                quiesce = {
                    listOf(FluxCoverageInterval(0L, 100L))
                },
                syncStorage = {
                    throw IllegalStateException("db locked")
                }
            )

            assertEquals(
                FluxTaskProtocol.PauseResult.CheckpointFailed,
                result
            )
            assertEquals(
                "PAUSING",
                db.tasks().get("task-1")?.state
            )
            assertEquals(
                3L,
                db.tasks().get("task-1")?.checkpointRevision
            )
        }

    @Test
    fun pauseWhenNotDownloadingIsNoOp() = runBlocking {

        seed(state = "QUEUED")
        var quiesced = false

        val result = protocol.pause(
            taskId = "task-1",
            generation = 7L,
            quiesce = {
                quiesced = true
                emptyList()
            },
            syncStorage = { }
        )

        assertEquals(
            FluxTaskProtocol.PauseResult.NotActive,
            result
        )
        assertFalse(quiesced)
        assertEquals(
            "QUEUED",
            db.tasks().get("task-1")?.state
        )
    }

    @Test
    fun cancelQuiescesBeforeDeleteAndInvalidatesGeneration() =
        runBlocking {

            seed()
            val order = mutableListOf<String>()

            val result = protocol.cancel(
                taskId = "task-1",
                generation = 7L,
                quiesce = { order.add("quiesced") },
                deleteOwnedFiles = { order.add("deleted") }
            )

            assertEquals(
                FluxTaskProtocol.CancelResult.Cancelled,
                result
            )
            assertEquals(listOf("quiesced", "deleted"), order)

            val task = db.tasks().get("task-1")
            assertEquals("CANCELLED", task?.state)
            assertEquals(8L, task?.generation)

            // Stale-generation checkpoint must now fail.
            assertFalse(
                checkpoints.checkpoint(
                    "task-1", 7L, 3L, "CANCELLED",
                    listOf(FluxCoverageInterval(0L, 100L))
                ) { }
            )
        }

    @Test
    fun cancelTerminalTaskIsNoOp() = runBlocking {

        seed(state = "CANCELLED")
        var deleted = false

        val result = protocol.cancel(
            taskId = "task-1",
            generation = 7L,
            quiesce = { },
            deleteOwnedFiles = { deleted = true }
        )

        assertEquals(
            FluxTaskProtocol.CancelResult.AlreadyTerminal,
            result
        )
        assertFalse(deleted)
    }

    @Test
    fun resumeCopiesCoverageAndPlansExactGaps() = runBlocking {

        seed(state = "PAUSED")
        seedRanges(7L)

        val result = protocol.resume("task-1") { true }

        val resumed =
            result as FluxTaskProtocol.ResumeResult.Resumed
        assertEquals(8L, resumed.plan.generation)
        assertEquals(200L, resumed.plan.durableBytes)
        assertEquals(
            listOf(
                FluxCoverageInterval(100L, 200L),
                FluxCoverageInterval(300L, 400L)
            ),
            resumed.plan.missing
        )

        val task = db.tasks().get("task-1")
        assertEquals("DOWNLOADING", task?.state)
        assertEquals(8L, task?.generation)

        // Coverage preserved under both generations.
        assertEquals(
            2,
            db.ranges().forGeneration("task-1", 8L).size
        )
        assertEquals(
            2,
            db.ranges().forGeneration("task-1", 7L).size
        )
    }

    @Test
    fun resumeIdentityRejectedRollsBackToPaused() = runBlocking {

        seed(state = "PAUSED")
        seedRanges(7L)

        val result = protocol.resume("task-1") { false }

        assertEquals(
            FluxTaskProtocol.ResumeResult.IdentityRejected,
            result
        )
        assertEquals(
            "PAUSED",
            db.tasks().get("task-1")?.state
        )
        // No coverage copied under the new generation.
        assertTrue(
            db.ranges().forGeneration("task-1", 8L).isEmpty()
        )
        assertEquals(
            2,
            db.ranges().forGeneration("task-1", 7L).size
        )
    }

    @Test
    fun pauseResumeCyclePreservesCoverage() = runBlocking {

        seed()

        val paused = protocol.pause(
            taskId = "task-1",
            generation = 7L,
            quiesce = {
                listOf(
                    FluxCoverageInterval(0L, 100L),
                    FluxCoverageInterval(200L, 300L)
                )
            },
            syncStorage = { }
        )
        assertEquals(
            FluxTaskProtocol.PauseResult.Paused,
            paused
        )

        val resumed =
            protocol.resume("task-1") { true }
                as FluxTaskProtocol.ResumeResult.Resumed

        assertEquals(200L, resumed.plan.durableBytes)
        assertEquals(
            listOf(
                FluxCoverageInterval(100L, 200L),
                FluxCoverageInterval(300L, 400L)
            ),
            resumed.plan.missing
        )
    }
}
