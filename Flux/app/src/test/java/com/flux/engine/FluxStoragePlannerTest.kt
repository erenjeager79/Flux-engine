package com.flux.engine

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F6.3 storage strategy (P15 SS03/SS04/SS08/SS09):
 * all-capabilities conjunction for direct pending writes,
 * overflow-safe space decisions, saturating space model,
 * fixture-verified local capabilities, and MEASURED peak
 * storage (stage+export coexistence vs direct single file).
 */
class FluxStoragePlannerTest {

    private fun capabilities(
        applicationOwned: Boolean = true,
        pendingVisibilitySupported: Boolean = true,
        randomAccessVerified: Boolean = true,
        truncationVerified: Boolean = true,
        reopeningVerified: Boolean = true,
        durabilitySupported: Boolean = true,
        recoveryReferencePersistable: Boolean = true,
        destinationReadbackSupported: Boolean = true
    ) = FluxStorageCapabilities(

        applicationOwned = applicationOwned,
        pendingVisibilitySupported =
            pendingVisibilitySupported,
        randomAccessVerified = randomAccessVerified,
        truncationVerified = truncationVerified,
        reopeningVerified = reopeningVerified,
        durabilitySupported = durabilitySupported,
        recoveryReferencePersistable =
            recoveryReferencePersistable,
        destinationReadbackSupported =
            destinationReadbackSupported
    )

    @Test
    fun directOnlyWhenEveryCapabilityProven() {

        assertEquals(
            FluxStorageStrategy
                .DIRECT_PENDING_DESTINATION,
            FluxStoragePlanner.choose(capabilities())
        )
    }

    @Test
    fun eachMissingCapabilityFallsBackToStage() {

        val variants = listOf(

            capabilities(applicationOwned = false),
            capabilities(
                pendingVisibilitySupported = false
            ),
            capabilities(randomAccessVerified = false),
            capabilities(truncationVerified = false),
            capabilities(reopeningVerified = false),
            capabilities(durabilitySupported = false),
            capabilities(
                recoveryReferencePersistable = false
            ),
            capabilities(
                destinationReadbackSupported = false
            )
        )

        for (variant in variants) {
            assertEquals(
                FluxStorageStrategy.PRIVATE_STAGE,
                FluxStoragePlanner.choose(variant)
            )
        }
    }

    @Test
    fun spacePolicyUnknownWhenAnyInputNull() {

        assertEquals(
            FluxSpaceDecision.UNKNOWN,
            FluxSpacePolicy.assess(
                null, 10L, 10L, 0L
            )
        )
        assertEquals(
            FluxSpaceDecision.UNKNOWN,
            FluxSpacePolicy.assess(
                100L, null, 10L, 0L
            )
        )
        assertEquals(
            FluxSpaceDecision.UNKNOWN,
            FluxSpacePolicy.assess(
                100L, 10L, null, 0L
            )
        )
    }

    @Test
    fun spacePolicyInsufficientBelowMargin() {

        assertEquals(
            FluxSpaceDecision.INSUFFICIENT,
            FluxSpacePolicy.assess(
                availableBytes = 50L,
                remainingStageBytes = 0L,
                additionalExportBytes = 0L,
                safetyMarginBytes = 100L
            )
        )
    }

    @Test
    fun spacePolicyStageOverflowInsufficient() {

        assertEquals(
            FluxSpaceDecision.INSUFFICIENT,
            FluxSpacePolicy.assess(
                availableBytes = 1_000L,
                remainingStageBytes = 900L,
                additionalExportBytes = 200L,
                safetyMarginBytes = 200L
            )
        )
    }

    @Test
    fun spacePolicySufficientOnlyWhenExportFits() {

        assertEquals(
            FluxSpaceDecision.SUFFICIENT,
            FluxSpacePolicy.assess(
                availableBytes = 1_000L,
                remainingStageBytes = 400L,
                additionalExportBytes = 400L,
                safetyMarginBytes = 200L
            )
        )
        assertEquals(
            FluxSpaceDecision.INSUFFICIENT,
            FluxSpacePolicy.assess(
                availableBytes = 1_000L,
                remainingStageBytes = 400L,
                additionalExportBytes = 401L,
                safetyMarginBytes = 200L
            )
        )
    }

    @Test
    fun spaceModelFormulasAndSaturation() {

        // Stage: remaining + export + margin.
        assertEquals(
            400L + 400L + 100L,
            FluxStorageSpaceModel.additionalRequired(
                FluxStorageStrategy.PRIVATE_STAGE,
                remainingBytes = 400L,
                exportBytes = 400L,
                safetyMarginBytes = 100L
            )
        )

        // Direct: remaining + margin only.
        assertEquals(
            400L + 100L,
            FluxStorageSpaceModel.additionalRequired(
                FluxStorageStrategy
                    .DIRECT_PENDING_DESTINATION,
                remainingBytes = 400L,
                exportBytes = 400L,
                safetyMarginBytes = 100L
            )
        )

        // Saturating, never overflowing negative.
        assertEquals(
            Long.MAX_VALUE,
            FluxStorageSpaceModel.additionalRequired(
                FluxStorageStrategy.PRIVATE_STAGE,
                remainingBytes = Long.MAX_VALUE - 1L,
                exportBytes = 100L,
                safetyMarginBytes = 100L
            )
        )

        assertThrows(IllegalArgumentException::class.java) {
            FluxStorageSpaceModel.additionalRequired(
                FluxStorageStrategy.PRIVATE_STAGE,
                remainingBytes = -1L,
                exportBytes = 0L,
                safetyMarginBytes = 0L
            )
        }
    }

    @Test
    fun fixtureProbeVerifiesLocalMechanisms() {

        val dir = Files.createTempDirectory(
            "flux-capability-"
        ).toFile()
        try {

            val fixture = File(dir, "probe-fixture.bin")
            fixture.createNewFile()

            val caps = FluxFixtureCapabilityProbe.probe(
                fixture
            )

            assertTrue(caps.applicationOwned)
            assertTrue(caps.randomAccessVerified)
            assertTrue(caps.truncationVerified)
            assertTrue(caps.reopeningVerified)
            assertTrue(caps.durabilitySupported)
            assertTrue(caps.destinationReadbackSupported)
            // Pending visibility is provider evidence a
            // local fixture cannot prove: stays false.
            assertFalse(
                caps.pendingVisibilitySupported
            )

            // Conservative hybrid outcome (Strategy C):
            // local mechanisms proven, pending unproven.
            assertEquals(
                FluxStorageStrategy.PRIVATE_STAGE,
                FluxStoragePlanner.choose(caps)
            )

        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun peakStorageMeasuredStageVersusDirect() {

        val dir = Files.createTempDirectory(
            "flux-peak-"
        ).toFile()
        try {

            val size = 4_096
            val payload = ByteArray(size) { 0x5A }

            // Strategy A peak: stage + exported destination
            // coexist until stage cleanup.
            val stage = File(dir, "stage.part")
            stage.writeBytes(payload)
            val destA = File(dir, "dest-a.bin")
            destA.writeBytes(stage.readBytes())

            val peakA = stage.length() + destA.length()
            assertEquals(2L * size, peakA)

            // Model agrees with measurement (no margin,
            // nothing remaining).
            assertEquals(
                peakA,
                FluxStorageSpaceModel
                    .additionalRequired(
                        FluxStorageStrategy.PRIVATE_STAGE,
                        remainingBytes = 0L,
                        exportBytes = size.toLong(),
                        safetyMarginBytes = 0L
                    ) +
                    // stage bytes already present before
                    // export are the remaining term at
                    // export time:
                    size.toLong()
            )

            // Direct pending peak: single destination file.
            val destB = File(dir, "dest-b.bin")
            destB.writeBytes(payload)
            val peakB = destB.length()
            assertEquals(size.toLong(), peakB)

            assertEquals(
                peakB,
                FluxStorageSpaceModel
                    .additionalRequired(
                        FluxStorageStrategy
                            .DIRECT_PENDING_DESTINATION,
                        remainingBytes = size.toLong(),
                        exportBytes = size.toLong(),
                        safetyMarginBytes = 0L
                    )
            )

            // Measured saving of the direct strategy at
            // export peak: exactly one full copy.
            assertEquals(size.toLong(), peakA - peakB)

        } finally {
            dir.deleteRecursively()
        }
    }
}
