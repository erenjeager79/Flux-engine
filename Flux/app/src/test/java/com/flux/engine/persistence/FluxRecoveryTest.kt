package com.flux.engine.persistence

import com.flux.engine.FluxCoverageInterval
import com.flux.engine.FluxNetworkDecision
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * F4.9 process-death/reboot recovery (P14 SS12–SS13):
 * manual pause is durable user intent and is never revived;
 * interrupted executions reconcile to PAUSED and are only
 * ELIGIBLE for auto-resume under explicit policy + network
 * allowance; terminal tasks never revive; invalidated
 * coverage requires the user.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FluxRecoveryTest {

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
        id: String = "task-1",
        state: String = "DOWNLOADING"
    ) = runBlocking {

        db.tasks().insert(
            FluxTaskEntity(
                id = id,
                generation = 7L,
                state = state,
                executionPhase = "CRUISE",
                resourceReference = null,
                resourceHost = "example.invalid",
                strongETag = "\"v1\"",
                lastModified = null,
                expectedBytes = 400L,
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

        db.ranges().insert(
            FluxDurableRangeEntity(id, 7L, 0L, 100L)
        )
    }

    private fun recovery(
        exists: Boolean = true,
        length: Long = 400L,
        decision: FluxNetworkDecision =
            FluxNetworkDecision.ALLOW,
        autoResumeInterrupted: Boolean = true
    ): FluxProcessRecovery {

        val reconciliation = FluxStartupReconciliation(
            db,
            FluxFileProbe { ProbedFile(exists, length) }
        ) { 42_000L }

        return FluxProcessRecovery(
            db = db,
            reconciliation = reconciliation,
            networkDecision = { decision },
            autoResumeInterrupted = autoResumeInterrupted
        )
    }

    @Test
    fun manuallyPausedNeverAutoResumed() = runBlocking {

        seed(state = "PAUSED")

        val outcome = recovery()
            .recover(listOf("task-1")).single()

        assertEquals(
            FluxRecoveryAction.AWAITING_USER,
            outcome.action
        )
        assertEquals(100L, outcome.durableBytes)
        assertEquals(
            "PAUSED",
            db.tasks().get("task-1")?.state
        )
    }

    @Test
    fun interruptedDownloadingEligibleWhenAllowed() =
        runBlocking {

            seed(state = "DOWNLOADING")

            val outcome = recovery()
                .recover(listOf("task-1")).single()

            assertEquals(
                FluxRecoveryAction.ELIGIBLE_AUTO_RESUME,
                outcome.action
            )
            // Reconciled resting state, not execution.
            assertEquals("PAUSED", outcome.state)
            assertEquals(
                "PAUSED",
                db.tasks().get("task-1")?.state
            )
        }

    @Test
    fun interruptedWaitsWhenAutoResumeDisabled() =
        runBlocking {

            seed(state = "DOWNLOADING")

            val outcome = recovery(
                autoResumeInterrupted = false
            ).recover(listOf("task-1")).single()

            assertEquals(
                FluxRecoveryAction.AWAITING_USER,
                outcome.action
            )
        }

    @Test
    fun interruptedWaitsForWifiWhenPolicyBlocks() =
        runBlocking {

            seed(state = "DOWNLOADING")

            val outcome = recovery(
                decision = FluxNetworkDecision.WAIT_FOR_WIFI
            ).recover(listOf("task-1")).single()

            assertEquals(
                FluxRecoveryAction.WAITING_FOR_WIFI,
                outcome.action
            )
        }

    @Test
    fun cancelledNeverRevived() = runBlocking {

        seed(state = "CANCELLED")

        val outcome = recovery()
            .recover(listOf("task-1")).single()

        assertEquals(
            FluxRecoveryAction.NEVER_REVIVE,
            outcome.action
        )
        assertEquals(
            "CANCELLED",
            db.tasks().get("task-1")?.state
        )
    }

    @Test
    fun missingStageFileRequiresUserRestart() =
        runBlocking {

            seed(state = "DOWNLOADING")

            val outcome = recovery(exists = false)
                .recover(listOf("task-1")).single()

            assertEquals(
                FluxRecoveryAction.AWAITING_USER,
                outcome.action
            )
            assertEquals(0L, outcome.durableBytes)
            assertEquals(
                listOf(FluxCoverageInterval(0L, 400L)),
                outcome.missing
            )
        }

    @Test
    fun unknownTaskNeverRevived() = runBlocking {

        val outcome = recovery()
            .recover(listOf("nope")).single()

        assertEquals(
            FluxRecoveryAction.NEVER_REVIVE,
            outcome.action
        )
    }
}
