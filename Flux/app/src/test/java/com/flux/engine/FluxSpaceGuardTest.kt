package com.flux.engine

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Owner large-file requirement (main files 20–50 GB):
 * the MainActivity space gate now delegates to the P15
 * SS08 space model + SS09 policy. These tests pin the
 * exact arithmetic the guard uses — fresh private-stage
 * downloads need 2x + margin; a resume only needs the
 * remaining bytes + export + margin; direct (when ever
 * device-proven) needs 1x + margin. Overflow saturates
 * instead of wrapping into a false SUFFICIENT.
 */
class FluxSpaceGuardTest {

    private val margin = 16L * 1024L * 1024L

    private fun assessLikeGuard(

        available: Long,
        remaining: Long,
        export: Long,
        strategy: FluxStorageStrategy

    ): FluxSpaceDecision {

        // SS08/SS09 consistency (guard call shape):
        // SUFFICIENT iff available >= SS08 required.
        // The strategy parameter pins the PRIVATE_STAGE
        // call shape the guard makes today; DIRECT is
        // covered via additionalRequired directly.
        check(
            strategy ==
                FluxStorageStrategy.PRIVATE_STAGE
        ) {
            "guard shape helper is PRIVATE_STAGE only"
        }

        return FluxSpacePolicy.assess(
            available, remaining, export, margin
        )
    }

    @Test
    fun freshFiftyGbPrivateStageNeedsDoublePlusMargin() {

        val total = 50_000_000_000L

        val required = FluxStorageSpaceModel
            .additionalRequired(

                FluxStorageStrategy.PRIVATE_STAGE,
                total,
                total,
                margin
            )

        assertEquals(
            2L * total + margin,
            required
        )

        // Exactly enough free -> SUFFICIENT; 1 byte less
        // -> INSUFFICIENT (the refusal the owner sees).
        assertEquals(

            FluxSpaceDecision.SUFFICIENT,

            assessLikeGuard(
                required, total, total,
                FluxStorageStrategy.PRIVATE_STAGE
            )
        )

        assertEquals(

            FluxSpaceDecision.INSUFFICIENT,

            assessLikeGuard(
                required - 1L, total, total,
                FluxStorageStrategy.PRIVATE_STAGE
            )
        )
    }

    @Test
    fun resumeOnlyChargesRemainingPlusExport() {

        val total = 50_000_000_000L
        val staged = 49_000_000_000L
        val remaining = total - staged

        // Private stage: remaining (1 GB) + export (50 GB)
        // + margin — NOT 2x total. A resume must not be
        // refused for space the stage already occupies.
        val required = FluxStorageSpaceModel
            .additionalRequired(

                FluxStorageStrategy.PRIVATE_STAGE,
                remaining,
                total,
                margin
            )

        assertEquals(
            remaining + total + margin,
            required
        )

        assertEquals(

            FluxSpaceDecision.SUFFICIENT,

            assessLikeGuard(
                required, remaining, total,
                FluxStorageStrategy.PRIVATE_STAGE
            )
        )
    }

    @Test
    fun directStrategyNeedsSingleCopyAndModelSaturates() {

        val total = 50_000_000_000L

        // DIRECT_PENDING_DESTINATION (F6.3, device proof
        // owed): remaining + margin only — the future
        // 50 GB = ~50 GB free promise.
        assertEquals(

            total + margin,

            FluxStorageSpaceModel.additionalRequired(

                FluxStorageStrategy
                    .DIRECT_PENDING_DESTINATION,

                total,
                total,
                margin
            )
        )

        // Saturating arithmetic: absurd inputs saturate
        // at Long.MAX_VALUE instead of overflowing into
        // a small (wrongly SUFFICIENT) requirement.
        assertEquals(

            Long.MAX_VALUE,

            FluxStorageSpaceModel.additionalRequired(

                FluxStorageStrategy.PRIVATE_STAGE,
                Long.MAX_VALUE,
                Long.MAX_VALUE,
                margin
            )
        )
    }
}
