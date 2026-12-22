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

    // Round 12 device evidence (owner screenshot 03:59):
    // 26_500_110_163-byte file, 51.9 GB free, DIRECT mode
    // refused because the gate charged export bytes the
    // direct strategy never needs. FluxSpaceGate is the
    // single strategy-aware derivation both numbers use.

    @Test
    fun directSufficientWithOneTimesSpace() {

        val expected = 26_500_110_163L
        val available = 51_900_000_000L

        assertEquals(
            FluxSpaceDecision.SUFFICIENT,
            FluxSpaceGate.decide(
                FluxStorageStrategy
                    .DIRECT_PENDING_DESTINATION,
                available,
                expected,
                expected,
                margin
            )
        )

        assertEquals(
            expected + margin,
            FluxSpaceGate.requiredBytes(
                FluxStorageStrategy
                    .DIRECT_PENDING_DESTINATION,
                expected,
                expected,
                margin
            )
        )
    }

    @Test
    fun directInsufficientBelowOneTimes() {

        val expected = 26_500_110_163L

        assertEquals(
            FluxSpaceDecision.INSUFFICIENT,
            FluxSpaceGate.decide(
                FluxStorageStrategy
                    .DIRECT_PENDING_DESTINATION,
                20_000_000_000L,
                expected,
                expected,
                margin
            )
        )
    }

    @Test
    fun ssDScreenshot72GbDirectStillInsufficient() {

        // Round-13 SS-D (12:54): "needs about 72.1 GB
        // (direct to Downloads/Flux), only 33.7 GB free".
        // Given a true 72.1e9-byte total the refusal is
        // CORRECT for direct mode (1x + margin > 33.7 GB).
        // This pins decision/display parity on the exact
        // screenshot numbers: both derivations must say
        // 72.1e9 + margin, so a future regression where
        // the gate quietly charges 2x again fails here.
        val expected = 72_100_000_000L
        val available = 33_700_000_000L

        assertEquals(
            FluxSpaceDecision.INSUFFICIENT,
            FluxSpaceGate.decide(
                FluxStorageStrategy
                    .DIRECT_PENDING_DESTINATION,
                available,
                expected,
                expected,
                margin
            )
        )

        assertEquals(
            expected + margin,
            FluxSpaceGate.requiredBytes(
                FluxStorageStrategy
                    .DIRECT_PENDING_DESTINATION,
                expected,
                expected,
                margin
            )
        )
    }

    @Test
    fun privateStageStillNeedsDoubleSpace() {

        // Same numbers as the screenshot, stage strategy:
        // 26.5 GB file + 26.5 GB export + margin > 51.9 GB.
        val expected = 26_500_110_163L

        assertEquals(
            FluxSpaceDecision.INSUFFICIENT,
            FluxSpaceGate.decide(
                FluxStorageStrategy.PRIVATE_STAGE,
                51_900_000_000L,
                expected,
                expected,
                margin
            )
        )

        assertEquals(
            2L * expected + margin,
            FluxSpaceGate.requiredBytes(
                FluxStorageStrategy.PRIVATE_STAGE,
                expected,
                expected,
                margin
            )
        )
    }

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
