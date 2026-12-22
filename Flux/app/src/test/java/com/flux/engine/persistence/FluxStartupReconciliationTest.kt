package com.flux.engine.persistence

import com.flux.engine.FluxCoverageInterval
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * F4.5 startup reconciliation (P13 SS10–SS12): interrupted
 * DOWNLOADING reconciles to PAUSED; PAUSED never auto-
 * resumes; CANCELLED never revives; missing/short/long/
 * preallocated stage files handled exactly.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FluxStartupReconciliationTest {

    private lateinit var db: FluxDatabase

    @Before
    fun setUp() {

        db = androidx.room.Room
            .inMemoryDatabaseBuilder(
                RuntimeEnvironment.getApplication(),
                FluxDatabase::class.java
            )
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun seed(
        state: String = "DOWNLOADING",
        stagePath: String? = "task-1.part",
        expectedBytes: Long? = 400L,
        generation: Long = 7L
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
                stageRelativePath = stagePath,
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
                checkpointRevision = 3L,
                failureCategory = null
            )
        )
    }

    private fun seedRanges(
        vararg ranges: Pair<Long, Long>,
        generation: Long = 7L
    ) = runBlocking {

        db.ranges().insertAll(
            ranges.map { (start, end) ->
                FluxDurableRangeEntity(
                    "task-1", generation, start, end
                )
            }
        )
    }

    private fun reconciliation(
        exists: Boolean,
        length: Long
    ): FluxStartupReconciliation =
        FluxStartupReconciliation(db, FluxFileProbe {
            ProbedFile(exists, length)
        }) { 42_000L }

    @Test
    fun interruptedDownloadingBecomesPausedReadyToResume() =
        runBlocking {

            seed()
            seedRanges(0L to 100L)

            val result = reconciliation(true, 400L)
                .reconcile("task-1")

            assertEquals(
                FluxStartupReconciliation.Outcome.READY_TO_RESUME,
                result.outcome
            )
            assertEquals("PAUSED", result.state)
            assertEquals(100L, result.durableBytes)
            assertEquals(
                listOf(FluxCoverageInterval(100L, 400L)),
                result.missing
            )
            assertEquals(
                "PAUSED",
                db.tasks().get("task-1")?.state
            )
        }

    @Test
    fun pausedIsNeverAutoResumed() = runBlocking {

        seed(state = "PAUSED")
        seedRanges(0L to 100L)

        val result = reconciliation(true, 400L)
            .reconcile("task-1")

        assertEquals(
            FluxStartupReconciliation.Outcome.READY_TO_RESUME,
            result.outcome
        )
        assertEquals(
            "PAUSED",
            db.tasks().get("task-1")?.state
        )
    }

    @Test
    fun cancelledIsNeverRevived() = runBlocking {

        seed(state = "CANCELLED")
        seedRanges(0L to 100L)

        val result = reconciliation(true, 400L)
            .reconcile("task-1")

        assertEquals(
            FluxStartupReconciliation.Outcome.LEFT_TERMINAL,
            result.outcome
        )
        val task = db.tasks().get("task-1")
        assertEquals("CANCELLED", task?.state)
        assertEquals(7L, task?.generation)
    }

    @Test
    fun pausingInterruptedReconcilesToPaused() = runBlocking {

        seed(state = "PAUSING")
        seedRanges(0L to 100L)

        val result = reconciliation(true, 400L)
            .reconcile("task-1")

        assertEquals(
            FluxStartupReconciliation.Outcome.READY_TO_RESUME,
            result.outcome
        )
        assertEquals(
            "PAUSED",
            db.tasks().get("task-1")?.state
        )
    }

    @Test
    fun missingFileInvalidatesClaimedCoverage() =
        runBlocking {

            seed()
            seedRanges(0L to 100L)

            val result = reconciliation(false, 0L)
                .reconcile("task-1")

            assertEquals(
                FluxStartupReconciliation.Outcome.RESTART_REQUIRED,
                result.outcome
            )
            assertEquals(0L, result.durableBytes)
            assertEquals(
                listOf(FluxCoverageInterval(0L, 400L)),
                result.missing
            )

            val task = db.tasks().get("task-1")
            assertEquals("PAUSED", task?.state)
            assertEquals(0L, task?.durableBytes)
            assertTrue(
                db.ranges().forGeneration("task-1", 7L)
                    .isEmpty()
            )
        }

    @Test
    fun noStagePathWithCoverageRequiresRestart() =
        runBlocking {

            seed(stagePath = null)
            seedRanges(0L to 100L)

            val result = reconciliation(true, 400L)
                .reconcile("task-1")

            assertEquals(
                FluxStartupReconciliation.Outcome.RESTART_REQUIRED,
                result.outcome
            )
            assertEquals(0L, result.durableBytes)
        }

    @Test
    fun shortFileTrimsCoverageToProvenBytes() =
        runBlocking {

            seed()
            seedRanges(0L to 300L)

            val result = reconciliation(true, 200L)
                .reconcile("task-1")

            assertEquals(
                FluxStartupReconciliation.Outcome.READY_TO_RESUME,
                result.outcome
            )
            assertEquals(200L, result.durableBytes)
            assertEquals(
                listOf(FluxCoverageInterval(200L, 400L)),
                result.missing
            )

            val ranges = db.ranges().forGeneration("task-1", 7L)
            assertEquals(1, ranges.size)
            assertEquals(200L, ranges[0].endExclusive)
        }

    @Test
    fun longFileExtraBytesAreNotAcceptedAsCoverage() =
        runBlocking {

            seed()
            seedRanges(0L to 100L)

            val result = reconciliation(true, 900L)
                .reconcile("task-1")

            assertEquals(100L, result.durableBytes)
            assertEquals(
                listOf(FluxCoverageInterval(100L, 400L)),
                result.missing
            )
        }

    @Test
    fun preallocatedFileIsNotCoverage() = runBlocking {

        seed()

        val result = reconciliation(true, 400L)
            .reconcile("task-1")

        assertEquals(0L, result.durableBytes)
        assertEquals(
            listOf(FluxCoverageInterval(0L, 400L)),
            result.missing
        )
    }

    @Test
    fun unknownTaskReportsNotFound() = runBlocking {

        val result = reconciliation(true, 400L)
            .reconcile("nope")

        assertEquals(
            FluxStartupReconciliation.Outcome.NOT_FOUND,
            result.outcome
        )
    }
}
