package com.flux.engine

/**
 * Round 12 device-evidence fix (owner screenshot 03:59):
 * a 26.5 GB direct-mode download was refused with
 * 51.9 GB free. Root cause: the MainActivity gate passed
 * the full file size as additionalExportBytes to
 * FluxSpacePolicy.assess even for
 * DIRECT_PENDING_DESTINATION, double-charging space the
 * SS08 model says direct mode never needs
 * (FluxStorageSpaceModel.additionalRequired ignores
 * export for direct — but the SS09 assess() call did
 * not). Displayed requirement (26.5 GB) and decision
 * disagreed; the decision won.
 *
 * The gate now derives BOTH numbers from this single
 * strategy-aware helper, so they cannot disagree again:
 * DIRECT export = 0 (bytes land in the final file),
 * PRIVATE_STAGE export = full expected size (stage and
 * final copy coexist at publication peak, SS08).
 */
object FluxSpaceGate {

    fun exportBytes(
        strategy: FluxStorageStrategy,
        expectedBytes: Long
    ): Long =
        if (strategy ==
            FluxStorageStrategy.DIRECT_PENDING_DESTINATION
        ) {
            0L
        } else {
            expectedBytes
        }

    fun requiredBytes(
        strategy: FluxStorageStrategy,
        remainingBytes: Long,
        expectedBytes: Long,
        marginBytes: Long
    ): Long =
        FluxStorageSpaceModel.additionalRequired(
            strategy,
            remainingBytes,
            exportBytes(strategy, expectedBytes),
            marginBytes
        )

    fun decide(
        strategy: FluxStorageStrategy,
        availableBytes: Long?,
        remainingBytes: Long,
        expectedBytes: Long,
        marginBytes: Long
    ): FluxSpaceDecision =
        FluxSpacePolicy.assess(
            availableBytes,
            remainingBytes,
            exportBytes(strategy, expectedBytes),
            marginBytes
        )
}
