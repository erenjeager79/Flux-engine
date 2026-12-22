package com.flux.engine.persistence

import com.flux.engine.FluxCoverageInterval
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * F4.3 checkpoint protocol (P13 SS08): storage sync precedes
 * the Room transaction; sync failure leaves the database
 * byte-identical; stale revision/state aborts atomically;
 * overlapping durable intervals normalize before persist.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FluxCheckpointServiceTest {

    private lateinit var db: FluxDatabase
    private lateinit var service: FluxCheckpointService

    @Before
    fun setUp() {

        db = androidx.room.Room
            .inMemoryDatabaseBuilder(
                RuntimeEnvironment.getApplication(),
                FluxDatabase::class.java
            )
            .allowMainThreadQueries()
            .build()

        service = FluxCheckpointService(db) { 42_000L }
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun seededTask() = runBlocking {

        db.tasks().insert(
            FluxTaskEntity(
                id = "task-1",
                generation = 7L,
                state = "DOWNLOADING",
                executionPhase = "CRUISE",
                resourceReference = null,
                resourceHost = "example.invalid",
                strongETag = "\"v1\"",
                lastModified = null,
                expectedBytes = 1000L,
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
                checkpointRevision = 3L,
                failureCategory = null
            )
        )
    }

    @Test
    fun checkpointSyncsThenPersistsRevisionAndRanges() =
        runBlocking {

            seededTask()

            var synced = false
            val ok = service.checkpoint(
                taskId = "task-1",
                generation = 7L,
                expectedRevision = 3L,
                expectedState = "DOWNLOADING",
                intervals = listOf(
                    FluxCoverageInterval(0L, 100L),
                    FluxCoverageInterval(100L, 250L)
                ),
                syncStorage = { synced = true }
            )

            assertTrue(ok)
            assertTrue(synced)

            val task = db.tasks().get("task-1")
            assertEquals(250L, task?.durableBytes)
            assertEquals(4L, task?.checkpointRevision)
            assertEquals(42_000L, task?.updatedEpochMs)

            // Adjacent intervals normalized to one range row
            // pair replaced atomically for the generation.
            val ranges = db.ranges().forGeneration("task-1", 7L)
            assertEquals(1, ranges.size)
            assertEquals(0L, ranges[0].startInclusive)
            assertEquals(250L, ranges[0].endExclusive)
        }

    @Test
    fun syncFailureLeavesDatabaseUntouched() = runBlocking {

        seededTask()

        try {

            service.checkpoint(
                taskId = "task-1",
                generation = 7L,
                expectedRevision = 3L,
                expectedState = "DOWNLOADING",
                intervals = listOf(FluxCoverageInterval(0L, 100L)),
                syncStorage = { throw IOException("fsync failed") }
            )
            fail("sync failure must propagate")

        } catch (expected: IOException) {
            assertEquals("fsync failed", expected.message)
        }

        val task = db.tasks().get("task-1")
        assertEquals(0L, task?.durableBytes)
        assertEquals(3L, task?.checkpointRevision)
        assertTrue(
            db.ranges().forGeneration("task-1", 7L).isEmpty()
        )
    }

    @Test
    fun staleRevisionAbortsAtomically() = runBlocking {

        seededTask()

        // Establish a first checkpoint (revision 3 -> 4).
        assertTrue(
            service.checkpoint(
                "task-1", 7L, 3L, "DOWNLOADING",
                listOf(FluxCoverageInterval(0L, 100L))
            ) { }
        )

        // Replay with the stale revision: rejected whole.
        assertFalse(
            service.checkpoint(
                "task-1", 7L, 3L, "DOWNLOADING",
                listOf(FluxCoverageInterval(0L, 900L))
            ) { }
        )

        val task = db.tasks().get("task-1")
        assertEquals(100L, task?.durableBytes)
        assertEquals(4L, task?.checkpointRevision)
        assertEquals(
            1,
            db.ranges().forGeneration("task-1", 7L).size
        )
    }

    @Test
    fun wrongStateOrGenerationRejected() = runBlocking {

        seededTask()

        assertFalse(
            service.checkpoint(
                "task-1", 7L, 3L, "PAUSED",
                listOf(FluxCoverageInterval(0L, 100L))
            ) { }
        )
        assertFalse(
            service.checkpoint(
                "task-1", 99L, 3L, "DOWNLOADING",
                listOf(FluxCoverageInterval(0L, 100L))
            ) { }
        )

        assertTrue(
            db.ranges().forGeneration("task-1", 7L).isEmpty()
        )
        assertEquals(
            3L,
            db.tasks().get("task-1")?.checkpointRevision
        )
    }

    @Test
    fun overlappingIntervalsNormalizeBeforePersist() =
        runBlocking {

            seededTask()

            assertTrue(
                service.checkpoint(
                    "task-1", 7L, 3L, "DOWNLOADING",
                    listOf(
                        FluxCoverageInterval(0L, 100L),
                        FluxCoverageInterval(50L, 150L),
                        FluxCoverageInterval(400L, 500L)
                    )
                ) { }
            )

            assertEquals(
                250L,
                db.tasks().get("task-1")?.durableBytes
            )
            assertEquals(
                2,
                db.ranges().forGeneration("task-1", 7L).size
            )
        }
}
