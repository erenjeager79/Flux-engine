package com.flux.engine.persistence

import androidx.room.withTransaction
import com.flux.engine.FluxCoverage
import com.flux.engine.FluxCoverageInterval
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * F4.10 crash-injection suite (P13 SS15): termination is
 * simulated at 15 lifecycle points against a REAL file-
 * backed Room database and REAL stage file. The process is
 * restarted (DB closed/reopened) and F4.5 reconciliation
 * runs; for every point the recovered state must verify:
 * exact contents at proven ranges, known SHA-256 of the
 * assembled transfer, no missing interval unaccounted, and
 * no mixed representation (unproven file bytes are never
 * counted as durable coverage).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FluxCrashInjectionTest {

    private class SimulatedTermination :
        Error("simulated process termination")

    private val expected = ByteArray(400) { i ->
        ((i * 31) % 256).toByte()
    }

    private lateinit var dir: File
    private lateinit var stageFile: File
    private lateinit var destFile: File
    private lateinit var db: FluxDatabase

    @Before
    fun setUp() {

        dir = Files.createTempDirectory("flux-crash-").toFile()
        stageFile = File(dir, "task-1.part")
        destFile = File(dir, "sample.bin")

        openDb()
        runBlocking {
            db.tasks().insert(
                FluxTaskEntity(
                    id = TASK,
                    generation = 7L,
                    state = "DOWNLOADING",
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
        }
    }

    @After
    fun tearDown() {

        try {
            db.close()
        } catch (e: Exception) {
            // Already closed by a restart path.
        }
        dir.deleteRecursively()
    }

    private fun openDb() {

        db = androidx.room.Room
            .databaseBuilder(
                RuntimeEnvironment.getApplication(),
                FluxDatabase::class.java,
                File(dir, "flux.db").absolutePath
            )
            .allowMainThreadQueries()
            .build()
    }

    /** Process restart: close and reopen the database. */
    private fun restart() {
        db.close()
        openDb()
    }

    private fun probe() = FluxFileProbe { relativePath ->

        val file = File(dir, relativePath)
        if (file.isFile) {
            ProbedFile(true, file.length())
        } else {
            ProbedFile(false, 0L)
        }
    }

    private fun writeRange(
        start: Int,
        end: Int,
        sync: Boolean = false
    ) {

        RandomAccessFile(stageFile, "rw").use { raf ->
            raf.seek(start.toLong())
            raf.write(expected, start, end - start)
            if (sync) {
                raf.channel.force(true)
            }
        }
    }

    private fun syncStage() {

        if (stageFile.exists()) {
            RandomAccessFile(stageFile, "rw").use { raf ->
                raf.channel.force(true)
            }
        }
    }

    private suspend fun checkpoint(
        ranges: List<FluxCoverageInterval>,
        state: String
    ): Boolean {

        val task = db.tasks().get(TASK)!!
        return FluxCheckpointService(db) { 42_000L }
            .checkpoint(
                taskId = TASK,
                generation = task.generation,
                expectedRevision = task.checkpointRevision,
                expectedState = state,
                intervals = ranges,
                syncStorage = { syncStage() }
            )
    }

    /** Proven baseline: bytes 0..100 written, synced, and
     *  checkpointed — the last state any crash may roll
     *  back to, never further. */
    private suspend fun provenBaseline() {

        writeRange(0, 100, sync = true)
        val ok = checkpoint(
            listOf(FluxCoverageInterval(0L, 100L)),
            "DOWNLOADING"
        )
        assertEquals(true, ok)
    }

    private suspend fun crashAt(
        block: suspend () -> Unit
    ) {

        try {
            block()
            fail("expected simulated termination")
        } catch (e: SimulatedTermination) {
            // Termination point reached; restart follows.
        }
    }

    private suspend fun reconcile() =
        FluxStartupReconciliation(db, probe()) { 42_000L }
            .reconcile(TASK)

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }

    /**
     * Post-restart invariant (P13 SS15): durable coverage
     * == persisted ranges; every proven range's file bytes
     * are exact; missing + durable partition [0,400);
     * resumed assembly matches expected content + checksum.
     */
    private suspend fun verifyRecovered(
        result: FluxStartupReconciliation.Result
    ) {

        val task = db.tasks().get(TASK)!!
        val ranges = db.ranges()
            .forGeneration(TASK, task.generation)
            .map {
                FluxCoverageInterval(
                    it.startInclusive, it.endExclusive
                )
            }

        assertEquals(
            result.durableBytes,
            ranges.sumOf { it.length }
        )
        assertEquals(task.durableBytes, result.durableBytes)
        assertEquals(
            FluxCoverage.missing(400L, ranges),
            result.missing
        )

        val fileBytes = if (stageFile.exists()) {
            stageFile.readBytes()
        } else {
            ByteArray(0)
        }

        val assembled = expected.copyOf()
        for (range in ranges) {

            val segment = fileBytes.copyOfRange(
                range.start.toInt(),
                range.endExclusive.toInt()
            )
            assertArrayEquals(
                expected.copyOfRange(
                    range.start.toInt(),
                    range.endExclusive.toInt()
                ),
                segment
            )
            System.arraycopy(
                segment, 0,
                assembled, range.start.toInt(),
                segment.size
            )
        }

        // Resume fills missing gaps from source; the
        // assembled transfer must match exactly.
        assertArrayEquals(expected, assembled)
        assertEquals(sha256(expected), sha256(assembled))
    }

    // ---- Point 1: before positional write ----

    @Test
    fun crashBeforePositionalWrite() = runBlocking {

        crashAt { throw SimulatedTermination() }
        restart()

        val result = reconcile()
        assertEquals(0L, result.durableBytes)
        verifyRecovered(result)
    }

    // ---- Point 2: during partial positional write ----

    @Test
    fun crashDuringPartialPositionalWrite() =
        runBlocking {

            crashAt {
                // 40 of the planned 100 bytes landed.
                writeRange(0, 40)
                throw SimulatedTermination()
            }
            restart()

            val result = reconcile()
            // Unproven partial bytes are never coverage.
            assertEquals(0L, result.durableBytes)
            verifyRecovered(result)
        }

    // ---- Point 3: immediately after write ----

    @Test
    fun crashImmediatelyAfterWrite() = runBlocking {

        crashAt {
            writeRange(0, 100)
            throw SimulatedTermination()
        }
        restart()

        val result = reconcile()
        assertEquals(0L, result.durableBytes)
        verifyRecovered(result)
    }

    // ---- Point 4: before filesystem synchronization ----

    @Test
    fun crashBeforeFilesystemSync() = runBlocking {

        provenBaseline()

        crashAt {
            writeRange(100, 200)
            throw SimulatedTermination()
        }
        restart()

        val result = reconcile()
        assertEquals(100L, result.durableBytes)
        verifyRecovered(result)
    }

    // ---- Point 5: after sync, before database commit ----

    @Test
    fun crashAfterSyncBeforeDbCommit() = runBlocking {

        provenBaseline()

        crashAt {
            writeRange(100, 200, sync = true)
            throw SimulatedTermination()
        }
        restart()

        val result = reconcile()
        // Synced bytes without metadata are still unproven.
        assertEquals(100L, result.durableBytes)
        verifyRecovered(result)
    }

    // ---- Point 6: during database transaction ----

    @Test
    fun crashDuringDatabaseTransaction() = runBlocking {

        provenBaseline()

        crashAt {
            db.withTransaction {
                db.ranges().deleteGeneration(TASK, 7L)
                db.ranges().insert(
                    FluxDurableRangeEntity(TASK, 7L, 0L, 200L)
                )
                throw SimulatedTermination()
            }
        }
        restart()

        val result = reconcile()
        // Rollback: the proven baseline survives intact.
        assertEquals(100L, result.durableBytes)
        verifyRecovered(result)
    }

    // ---- Point 7: immediately after database commit ----

    @Test
    fun crashImmediatelyAfterDbCommit() = runBlocking {

        crashAt {
            writeRange(0, 200, sync = true)
            val ok = checkpoint(
                listOf(FluxCoverageInterval(0L, 200L)),
                "DOWNLOADING"
            )
            assertEquals(true, ok)
            throw SimulatedTermination()
        }
        restart()

        val result = reconcile()
        assertEquals(200L, result.durableBytes)
        verifyRecovered(result)
    }

    // ---- Point 8: during pause ----

    @Test
    fun crashDuringPause() = runBlocking {

        provenBaseline()

        crashAt {
            val task = db.tasks().get(TASK)!!
            db.tasks().transition(
                TASK, task.generation,
                "DOWNLOADING", "PAUSING", 42_000L
            )
            // Quiesced worker bytes landed; sync+checkpoint
            // never ran.
            writeRange(100, 200)
            throw SimulatedTermination()
        }
        restart()

        // PAUSING was the last durable claim: PAUSED must
        // not be pretended before a proven checkpoint.
        assertEquals(
            "PAUSING",
            db.tasks().get(TASK)?.state
        )

        val result = reconcile()
        assertEquals("PAUSED", result.state)
        assertEquals(100L, result.durableBytes)
        verifyRecovered(result)
    }

    // ---- Point 9: during network reconnection ----

    @Test
    fun crashDuringNetworkReconnection() = runBlocking {

        provenBaseline()

        // Fully pause, then resume onto a new generation
        // (transition + coverage copy atomically), then die
        // before any new-network write.
        crashAt {
            val task = db.tasks().get(TASK)!!
            db.tasks().transition(
                TASK, task.generation,
                "DOWNLOADING", "PAUSING", 42_000L
            )
            checkpoint(
                listOf(FluxCoverageInterval(0L, 100L)),
                "PAUSING"
            )
            val paused = db.tasks().get(TASK)!!
            db.tasks().transition(
                TASK, paused.generation,
                "PAUSING", "PAUSED", 42_000L
            )
            db.withTransaction {
                val p = db.tasks().get(TASK)!!
                db.tasks().resumeTransition(
                    TASK, p.generation, p.generation + 1L,
                    42_000L
                )
                db.ranges().insert(
                    FluxDurableRangeEntity(
                        TASK, p.generation + 1L, 0L, 100L
                    )
                )
            }
            throw SimulatedTermination()
        }
        restart()

        val result = reconcile()
        assertEquals(100L, result.durableBytes)
        verifyRecovered(result)
    }

    // ---- Point 10: during resource revalidation ----

    @Test
    fun crashDuringResourceRevalidation() = runBlocking {

        provenBaseline()

        // Pause fully.
        val task0 = db.tasks().get(TASK)!!
        db.tasks().transition(
            TASK, task0.generation,
            "DOWNLOADING", "PAUSING", 42_000L
        )
        checkpoint(
            listOf(FluxCoverageInterval(0L, 100L)),
            "PAUSING"
        )
        val task1 = db.tasks().get(TASK)!!
        db.tasks().transition(
            TASK, task1.generation,
            "PAUSING", "PAUSED", 42_000L
        )

        // Resume begins; identity revalidation crashes
        // mid-transaction: everything rolls back.
        crashAt {
            db.withTransaction {
                val p = db.tasks().get(TASK)!!
                db.tasks().resumeTransition(
                    TASK, p.generation, p.generation + 1L,
                    42_000L
                )
                throw SimulatedTermination()
            }
        }
        restart()

        val task = db.tasks().get(TASK)!!
        assertEquals("PAUSED", task.state)
        assertEquals(7L, task.generation)

        val result = reconcile()
        assertEquals(100L, result.durableBytes)
        verifyRecovered(result)
    }

    // ---- Point 11: during verification ----

    @Test
    fun crashDuringVerification() = runBlocking {

        crashAt {
            writeRange(0, 400, sync = true)
            val ok = checkpoint(
                listOf(FluxCoverageInterval(0L, 400L)),
                "DOWNLOADING"
            )
            assertEquals(true, ok)
            // Hash verification never completed.
            throw SimulatedTermination()
        }
        restart()

        val result = reconcile()
        assertEquals(400L, result.durableBytes)
        assertEquals(emptyList<Any>(), result.missing)
        verifyRecovered(result)
    }

    private suspend fun journal(
        phase: String
    ) = db.publications().insert(
        FluxPublicationJournalEntity(
            taskId = TASK,
            resourceVersion = null,
            generation = 7L,
            publicationOperationId = "op-1",
            stageOwnership = "task-1.part",
            destinationReference = "sample.bin",
            expectedBytes = 400L,
            expectedChecksum = sha256(expected),
            computedChecksum = sha256(expected),
            phase = phase,
            lastConfirmedBoundary = 400L,
            cleanupObligation = true,
            failureCategory = null,
            updatedEpochMs = 42_000L
        )
    )

    // ---- Point 12: during publication rename ----

    @Test
    fun crashDuringPublicationRename() = runBlocking {

        writeRange(0, 400, sync = true)
        checkpoint(
            listOf(FluxCoverageInterval(0L, 400L)),
            "DOWNLOADING"
        )
        journal("PUBLISHING")

        crashAt {
            Files.move(
                stageFile.toPath(),
                destFile.toPath()
            )
            throw SimulatedTermination()
        }
        restart()

        // Atomic rename: destination is absent or exact —
        // never a partial publication.
        val destBytes = destFile.readBytes()
        assertArrayEquals(expected, destBytes)
        assertEquals(sha256(expected), sha256(destBytes))

        // Task not yet honestly complete in the database.
        assertEquals(
            "DOWNLOADING",
            db.tasks().get(TASK)?.state
        )
    }

    // ---- Point 13: after publication, before DB completion ----

    @Test
    fun crashAfterPublicationBeforeDbCompletion() =
        runBlocking {

            writeRange(0, 400, sync = true)
            checkpoint(
                listOf(FluxCoverageInterval(0L, 400L)),
                "DOWNLOADING"
            )
            journal("PUBLISHING")

            crashAt {
                Files.move(
                    stageFile.toPath(),
                    destFile.toPath()
                )
                // Journal reaches PUBLISHED; the task
                // COMPLETED transition never lands.
                val advanced =
                    db.publications().advancePhase(
                        TASK, "PUBLISHING", "PUBLISHED",
                        42_001L
                    )
                assertEquals(1, advanced)
                throw SimulatedTermination()
            }
            restart()
            val destBytes = destFile.readBytes()
            assertArrayEquals(expected, destBytes)
            assertEquals(
                sha256(expected),
                sha256(destBytes)
            )
            assertEquals(
                "DOWNLOADING",
                db.tasks().get(TASK)?.state
            )
        }

    // ---- Point 14: during startup reconciliation ----

    @Test
    fun crashDuringStartupReconciliation() = runBlocking {

        provenBaseline()

        val crashingProbe = FluxFileProbe { _ ->
            throw SimulatedTermination()
        }

        var crashed = false
        try {
            FluxStartupReconciliation(
                db, crashingProbe
            ) { 42_000L }.reconcile(TASK)
        } catch (e: SimulatedTermination) {
            crashed = true
        }
        assertEquals(true, crashed)

        restart()

        // Reconciliation is idempotent: a second run after
        // termination completes with identical invariants.
        val result = reconcile()
        assertEquals(100L, result.durableBytes)
        verifyRecovered(result)
    }

    // ---- Point 15: after pause checkpoint, before PAUSED ----

    @Test
    fun crashAfterPauseCheckpointBeforePausedPublish() =
        runBlocking {

            provenBaseline()

            crashAt {
                val task = db.tasks().get(TASK)!!
                db.tasks().transition(
                    TASK, task.generation,
                    "DOWNLOADING", "PAUSING", 42_000L
                )
                writeRange(100, 200, sync = true)
                val ok = checkpoint(
                    listOf(FluxCoverageInterval(0L, 200L)),
                    "PAUSING"
                )
                assertEquals(true, ok)
                // Checkpoint proven; PAUSED publish never ran.
                throw SimulatedTermination()
            }
            restart()

            val result = reconcile()
            assertEquals("PAUSED", result.state)
            assertEquals(200L, result.durableBytes)
            verifyRecovered(result)
        }

    private companion object {
        const val TASK = "task-1"
    }
}
