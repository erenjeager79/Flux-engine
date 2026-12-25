package com.flux.engine.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F5.2 card model + display math (P16 SS06–SS08): SS07
 * boundaries verbatim, honest verifying/saving labels
 * independent of ETA arithmetic, sanitized display names,
 * and eligibility passthrough from controller snapshots.
 */
class FluxDownloadCardTest {

    private fun snapshot(
        state: String = "DOWNLOADING",
        displayName: String? = "sample.bin",
        downloadedBytes: Long = 50L,
        totalBytes: Long? = 200L,
        currentBytesPerSecond: Double? = null,
        averageBytesPerSecond: Double? = null,
        stableBytesPerSecond: Double? = null,
        activeWorkers: Int = 4,
        canPause: Boolean = false,
        canResume: Boolean = false,
        canCancel: Boolean = true,
        canRetry: Boolean = false,
        canOpen: Boolean = false
    ) = FluxCardSnapshot(

        id = "primary",
        state = state,
        displayName = displayName,
        downloadedBytes = downloadedBytes,
        totalBytes = totalBytes,
        currentBytesPerSecond = currentBytesPerSecond,
        averageBytesPerSecond = averageBytesPerSecond,
        stableBytesPerSecond = stableBytesPerSecond,
        activeWorkers = activeWorkers,
        canPause = canPause,
        canResume = canResume,
        canCancel = canCancel,
        canRetry = canRetry,
        canOpen = canOpen
    )

    @Test
    fun progressNullWithoutTotal() {

        assertNull(
            FluxDisplayMath.progress(50L, null)
        )
    }

    @Test
    fun progressNullForZeroTotal() {

        // Legitimate zero-byte transfers use task state,
        // never division-based progress (SS07).
        assertNull(
            FluxDisplayMath.progress(0L, 0L)
        )
    }

    @Test
    fun progressNullForInvalidInputs() {

        assertNull(
            FluxDisplayMath.progress(-1L, 100L)
        )
        assertNull(
            FluxDisplayMath.progress(101L, 100L)
        )
        assertNull(
            FluxDisplayMath.progress(0L, -5L)
        )
    }

    @Test
    fun progressExactValues() {

        assertEquals(
            0f,
            FluxDisplayMath.progress(0L, 100L)!!,
            0.0f
        )
        assertEquals(
            0.25f,
            FluxDisplayMath.progress(25L, 100L)!!,
            0.0001f
        )
        assertEquals(
            1f,
            FluxDisplayMath.progress(100L, 100L)!!,
            0.0f
        )
    }

    @Test
    fun etaZeroWhenCompleteRegardlessOfRate() {

        assertEquals(
            0L,
            FluxDisplayMath.etaSeconds(
                200L, 200L, null
            )
        )
    }

    @Test
    fun etaNullWithoutUsableRate() {

        assertNull(
            FluxDisplayMath.etaSeconds(50L, 200L, null)
        )
        assertNull(
            FluxDisplayMath.etaSeconds(50L, 200L, 0.0)
        )
        assertNull(
            FluxDisplayMath.etaSeconds(50L, 200L, -3.0)
        )
        assertNull(
            FluxDisplayMath.etaSeconds(
                50L, 200L, Double.NaN
            )
        )
        assertNull(
            FluxDisplayMath.etaSeconds(
                50L, 200L, Double.POSITIVE_INFINITY
            )
        )
    }

    @Test
    fun etaCeilsToNextSecond() {

        // 150 bytes remaining at 10 B/s = exactly 15 s;
        // 151 remaining ceil to 16 s.
        assertEquals(
            15L,
            FluxDisplayMath.etaSeconds(
                50L, 200L, 10.0
            )
        )
        assertEquals(
            16L,
            FluxDisplayMath.etaSeconds(
                49L, 200L, 10.0
            )
        )
    }

    @Test
    fun labelsAreHonestForEveryPhase() {

        assertEquals(
            "Resolving",
            FluxCardLabels.stateLabel("RESOLVING")
        )
        assertEquals(
            "Verifying",
            FluxCardLabels.stateLabel("VERIFYING")
        )
        assertEquals(
            "Saving",
            FluxCardLabels.stateLabel("PUBLISHING")
        )
        assertEquals(
            "Waiting for network",
            FluxCardLabels.stateLabel(
                "WAITING_FOR_NETWORK"
            )
        )
        assertEquals(
            "Paused",
            FluxCardLabels.stateLabel("PAUSED")
        )
    }

    @Test
    fun mapperSanitizesNameAndUsesFallback() {

        val messy = FluxDownloadCardMapper.model(
            snapshot(displayName = "my\nfile\u0001.bin")
        )
        assertEquals("my file .bin", messy.displayName)

        val unnamed = FluxDownloadCardMapper.model(
            snapshot(displayName = null)
        )
        assertEquals("Download", unnamed.displayName)
    }

    @Test
    fun mapperComputesEtaAndPassesEligibilityThrough() {

        val model = FluxDownloadCardMapper.model(
            snapshot(
                downloadedBytes = 100L,
                totalBytes = 400L,
                stableBytesPerSecond = 30.0,
                canPause = true,
                canCancel = true
            )
        )

        assertEquals(10L, model.etaSeconds)
        assertTrue(model.canPause)
        assertTrue(model.canCancel)
        assertEquals("Downloading", model.stateLabel)
        assertEquals(4, model.activeWorkers)
    }

    @Test
    fun sizeAndSpeedLabels() {

        val known = FluxDownloadCardMapper.model(
            snapshot(
                downloadedBytes = 512L,
                totalBytes = 2048L,
                currentBytesPerSecond = 1024.0
            )
        )
        assertEquals(
            "512 B / 2 KiB",
            FluxCardLabels.sizeLabel(known)
        )
        assertEquals(
            "1 KiB/s",
            FluxCardLabels.speedLabel(known)
        )

        val unknown = FluxDownloadCardMapper.model(
            snapshot(totalBytes = null)
        )
        assertEquals(
            "50 B",
            FluxCardLabels.sizeLabel(unknown)
        )
        assertEquals(
            "Calculating speed",
            FluxCardLabels.speedLabel(unknown)
        )
    }

    @Test
    fun etaLabelFormatsUnits() {

        fun modelWithEta(eta: Long) =
            FluxDownloadCardMapper.model(
                snapshot(
                    downloadedBytes = 0L,
                    totalBytes = eta * 10L,
                    stableBytesPerSecond = 10.0
                )
            )

        assertEquals(
            "45s left",
            FluxCardLabels.etaLabel(modelWithEta(45L))
        )
        assertEquals(
            "10m left",
            FluxCardLabels.etaLabel(modelWithEta(600L))
        )
        assertEquals(
            "2h left",
            FluxCardLabels.etaLabel(modelWithEta(7200L))
        )
        assertNull(
            FluxCardLabels.etaLabel(
                FluxDownloadCardMapper.model(
                    snapshot(stableBytesPerSecond = null)
                )
            )
        )
    }
}
