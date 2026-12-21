package com.flux.engine.persistence

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * F4.2 Room integration (Robolectric, in-memory): schema
 * shape/version, CAS transition and checkpoint updates,
 * durable-range cascade, publication journal round-trip.
 * No destructive migration fallback is configured anywhere;
 * schema v1 is the first shipped shape.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FluxRoomDaoTest {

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

    private fun task(
        id: String = "task-1",
        generation: Long = 7L,
        state: String = "QUEUED"
    ): FluxTaskEntity =
        FluxTaskEntity(
            id = id,
            generation = generation,
            state = state,
            executionPhase = "BOOT",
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

    @Test
    fun schemaVersionAndTablesAreVersion1() {

        val readable = db.openHelper.readableDatabase
        assertEquals(1, readable.version)

        val names = mutableSetOf<String>()
        readable.query(
            "SELECT name FROM sqlite_master WHERE type = 'table'"
        ).use { cursor ->

            while (cursor.moveToNext()) {
                names.add(cursor.getString(0))
            }
        }

        assertTrue(names.contains("flux_tasks"))
        assertTrue(names.contains("flux_durable_ranges"))
        assertTrue(names.contains("flux_publication_journal"))
        assertTrue(names.contains("room_master_table"))
    }

    @Test
    fun insertAndGetRoundTrips() = runBlocking {

        db.tasks().insert(task())

        val loaded = db.tasks().get("task-1")
        assertNotNull(loaded)
        assertEquals("QUEUED", loaded?.state)
        assertEquals(7L, loaded?.generation)
        assertEquals(3L, loaded?.checkpointRevision)

        assertEquals(
            "task-1",
            db.tasks().observe("task-1").first()?.id
        )
    }

    @Test
    fun transitionCasSucceedsOnce() = runBlocking {

        db.tasks().insert(task())

        assertEquals(
            1,
            db.tasks().transition(
                "task-1", 7L, "QUEUED", "RUNNING", 200L
            )
        )
        assertEquals(
            "RUNNING",
            db.tasks().get("task-1")?.state
        )

        // Stale expected state and stale generation both fail.
        assertEquals(
            0,
            db.tasks().transition(
                "task-1", 7L, "QUEUED", "RUNNING", 300L
            )
        )
        assertEquals(
            0,
            db.tasks().transition(
                "task-1", 99L, "RUNNING", "PAUSED", 300L
            )
        )
    }

    @Test
    fun checkpointUpdateIsRevisionGuarded() = runBlocking {

        db.tasks().insert(task())

        assertEquals(
            1,
            db.tasks().updateCheckpoint(
                id = "task-1",
                generation = 7L,
                expectedRevision = 3L,
                newRevision = 4L,
                expectedState = "QUEUED",
                bytes = 500L,
                now = 200L
            )
        )

        // Replay with the old revision must not advance twice.
        assertEquals(
            0,
            db.tasks().updateCheckpoint(
                id = "task-1",
                generation = 7L,
                expectedRevision = 3L,
                newRevision = 5L,
                expectedState = "QUEUED",
                bytes = 900L,
                now = 300L
            )
        )

        val loaded = db.tasks().get("task-1")
        assertEquals(500L, loaded?.durableBytes)
        assertEquals(4L, loaded?.checkpointRevision)
    }

    @Test
    fun durableRangesCascadeWithTask() = runBlocking {

        db.tasks().insert(task())
        db.ranges().insertAll(
            listOf(
                FluxDurableRangeEntity("task-1", 7L, 0L, 100L),
                FluxDurableRangeEntity("task-1", 7L, 100L, 250L)
            )
        )

        assertEquals(
            2,
            db.ranges().forGeneration("task-1", 7L).size
        )

        db.tasks().deleteById("task-1")

        assertNull(db.tasks().get("task-1"))
        assertTrue(
            db.ranges().forGeneration("task-1", 7L).isEmpty()
        )
    }

    @Test
    fun publicationJournalRoundTripsAndAdvances() = runBlocking {

        db.tasks().insert(task())
        db.publications().insert(
            FluxPublicationJournalEntity(
                taskId = "task-1",
                resourceVersion = "\"v1\"",
                generation = 7L,
                publicationOperationId = "op-1",
                stageOwnership = "stage/task-1.part",
                destinationReference = null,
                expectedBytes = 1000L,
                expectedChecksum = "abc",
                computedChecksum = null,
                phase = "STAGE_READY",
                lastConfirmedBoundary = null,
                cleanupObligation = false,
                failureCategory = null,
                updatedEpochMs = 100L
            )
        )

        assertEquals(
            "STAGE_READY",
            db.publications().get("task-1")?.phase
        )

        assertEquals(
            1,
            db.publications().advancePhase(
                "task-1", "STAGE_READY", "READY_TO_PUBLISH", 200L
            )
        )
        assertEquals(
            0,
            db.publications().advancePhase(
                "task-1", "STAGE_READY", "PUBLISH_COMMITTED", 300L
            )
        )
        assertEquals(
            "READY_TO_PUBLISH",
            db.publications().get("task-1")?.phase
        )
    }
}
