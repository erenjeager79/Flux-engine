package com.flux.engine.persistence

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

/**
 * F4.2 DAOs (P13 SS05). Compare-and-set updates succeed only
 * when exactly one row is affected; zero rows means stale
 * authorization, concurrent modification, or invalid state
 * and must trigger reconciliation, never silent continuation.
 * The DAO alone does not enforce the state machine —
 * controller validation and Room transactions remain
 * mandatory (F4.3 checkpoint protocol).
 */
@Dao
interface FluxTaskDao {

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(task: FluxTaskEntity)

    @Query("SELECT * FROM flux_tasks WHERE id = :id")
    suspend fun get(id: String): FluxTaskEntity?

    @Query("SELECT * FROM flux_tasks WHERE id = :id")
    fun observe(id: String): Flow<FluxTaskEntity?>

    @Query(
        """
        SELECT * FROM flux_tasks
        ORDER BY priority DESC, createdEpochMs ASC, id ASC
        """
    )
    fun observeAll(): Flow<List<FluxTaskEntity>>

    @Query(
        """
        UPDATE flux_tasks
        SET state = :newState,
            updatedEpochMs = :now
        WHERE id = :id
          AND generation = :generation
          AND state = :expectedState
        """
    )
    suspend fun transition(
        id: String,
        generation: Long,
        expectedState: String,
        newState: String,
        now: Long
    ): Int

    @Query(
        """
        UPDATE flux_tasks
        SET durableBytes = :bytes,
            checkpointRevision = :newRevision,
            updatedEpochMs = :now
        WHERE id = :id
          AND generation = :generation
          AND checkpointRevision = :expectedRevision
          AND state = :expectedState
        """
    )
    suspend fun updateCheckpoint(
        id: String,
        generation: Long,
        expectedRevision: Long,
        newRevision: Long,
        expectedState: String,
        bytes: Long,
        now: Long
    ): Int

    @Query("DELETE FROM flux_tasks WHERE id = :id")
    suspend fun deleteById(id: String): Int

    /** F4.4: invalidate a generation (cancel protocol step 3):
     *  stale workers' checkpoint CAS must fail afterwards. */
    @Query(
        """
        UPDATE flux_tasks
        SET generation = :newGeneration,
            updatedEpochMs = :now
        WHERE id = :id
          AND generation = :generation
          AND state = :expectedState
        """
    )
    suspend fun invalidateGeneration(
        id: String,
        generation: Long,
        newGeneration: Long,
        expectedState: String,
        now: Long
    ): Int

    /** F4.4: resume atomically bumps generation and re-enters
     *  DOWNLOADING from PAUSED (resume protocol steps 2/8). */
    @Query(
        """
        UPDATE flux_tasks
        SET generation = :newGeneration,
            state = 'DOWNLOADING',
            updatedEpochMs = :now
        WHERE id = :id
          AND generation = :generation
          AND state = 'PAUSED'
        """
    )
    suspend fun resumeTransition(
        id: String,
        generation: Long,
        newGeneration: Long,
        now: Long
    ): Int
}

@Dao
interface FluxRangeDao {

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(range: FluxDurableRangeEntity)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertAll(ranges: List<FluxDurableRangeEntity>)

    @Query(
        """
        SELECT * FROM flux_durable_ranges
        WHERE taskId = :taskId AND generation = :generation
        ORDER BY startInclusive ASC
        """
    )
    suspend fun forGeneration(
        taskId: String,
        generation: Long
    ): List<FluxDurableRangeEntity>

    @Query(
        """
        DELETE FROM flux_durable_ranges
        WHERE taskId = :taskId AND generation = :generation
        """
    )
    suspend fun deleteGeneration(
        taskId: String,
        generation: Long
    ): Int
}

@Dao
interface FluxPublicationDao {

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(entry: FluxPublicationJournalEntity)

    @Query(
        "SELECT * FROM flux_publication_journal " +
            "WHERE taskId = :taskId"
    )
    suspend fun get(taskId: String): FluxPublicationJournalEntity?

    @Query(
        "SELECT * FROM flux_publication_journal " +
            "WHERE taskId = :taskId"
    )
    fun observe(
        taskId: String
    ): Flow<FluxPublicationJournalEntity?>

    @Query(
        """
        UPDATE flux_publication_journal
        SET phase = :newPhase,
            updatedEpochMs = :now
        WHERE taskId = :taskId AND phase = :expectedPhase
        """
    )
    suspend fun advancePhase(
        taskId: String,
        expectedPhase: String,
        newPhase: String,
        now: Long
    ): Int
}
