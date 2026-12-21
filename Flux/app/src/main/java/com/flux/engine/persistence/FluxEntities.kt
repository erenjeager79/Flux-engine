package com.flux.engine.persistence

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * F4.2 Room persistence entities (P13 SS03/SS04, P15 SS05).
 *
 * Stable string identifiers and state names are stored —
 * never enum ordinals (vulnerable to reordering) or raw
 * exception messages (may expose signed URLs/credentials).
 * resourceReference is a secure retrieval reference, not a
 * licence to persist plaintext secrets (P13 SS03).
 */
@Entity(tableName = "flux_tasks")
data class FluxTaskEntity(

    @PrimaryKey
    val id: String,

    val generation: Long,

    val state: String,

    val executionPhase: String,

    val resourceReference: String?,

    val resourceHost: String?,

    val strongETag: String?,

    val lastModified: String?,

    val expectedBytes: Long?,

    val stageRelativePath: String?,

    val destinationReference: String?,

    val displayName: String?,

    val mimeType: String?,

    val durableBytes: Long,

    val retryCount: Int,

    val retryNotBeforeEpochMs: Long?,

    val priority: Int,

    val requestedWorkers: Int,

    val createdEpochMs: Long,

    val updatedEpochMs: Long,

    val checkpointRevision: Long,

    val failureCategory: String?
)

/**
 * Validated durable coverage only (P13 SS04): never
 * optimistic allocation, reserved-unwritten bytes, or
 * unverified network payload counts.
 */
@Entity(
    tableName = "flux_durable_ranges",
    primaryKeys = ["taskId", "generation", "startInclusive"],
    foreignKeys = [
        ForeignKey(
            entity = FluxTaskEntity::class,
            parentColumns = ["id"],
            childColumns = ["taskId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index(value = ["taskId", "generation"])]
)
data class FluxDurableRangeEntity(
    val taskId: String,
    val generation: Long,
    val startInclusive: Long,
    val endExclusive: Long
)

/**
 * Publication journal (P15 SS05; SPEC-DIGEST §8.2 columns
 * publicationOperationId, expected/computed checksum
 * included). Publication state is never inferred from
 * temporary-file existence.
 */
@Entity(
    tableName = "flux_publication_journal",
    foreignKeys = [
        ForeignKey(
            entity = FluxTaskEntity::class,
            parentColumns = ["id"],
            childColumns = ["taskId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index(value = ["taskId"])]
)
data class FluxPublicationJournalEntity(

    @PrimaryKey
    val taskId: String,

    val resourceVersion: String?,

    val generation: Long,

    val publicationOperationId: String,

    val stageOwnership: String?,

    val destinationReference: String?,

    val expectedBytes: Long?,

    val expectedChecksum: String?,

    val computedChecksum: String?,

    /** FluxPublicationPhase.name (P15 SS05), stored stably. */
    val phase: String,

    val lastConfirmedBoundary: Long?,

    val cleanupObligation: Boolean,

    val failureCategory: String?,

    val updatedEpochMs: Long
)
