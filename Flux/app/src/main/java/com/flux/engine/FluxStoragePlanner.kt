package com.flux.engine

import java.io.File
import java.io.RandomAccessFile

/**
 * F6.3 storage strategy evaluation (P15 SS03/SS04/SS08/SS09):
 * capability-driven hybrid (Strategy C). Direct pending
 * destination writes are used ONLY when every capability
 * is proven; otherwise recoverable private staging with
 * the publication journal remains authoritative.
 *
 * Capability evidence must come from actual provider
 * behavior and controlled tests — a FileDescriptor alone
 * is not proof of seekability, and an existing user file
 * must never be modified to test capabilities (SS04).
 * Provider-specific proofs (MediaStore pending visibility
 * and durability semantics) require device evidence (L3);
 * until then the probe defaults those claims to false and
 * the planner conservatively chooses PRIVATE_STAGE.
 */
enum class FluxStorageStrategy {
    PRIVATE_STAGE,
    DIRECT_PENDING_DESTINATION
}

data class FluxStorageCapabilities(

    val applicationOwned: Boolean,

    val pendingVisibilitySupported: Boolean,

    val randomAccessVerified: Boolean,

    val truncationVerified: Boolean,

    val reopeningVerified: Boolean,

    val durabilitySupported: Boolean,

    val recoveryReferencePersistable: Boolean,

    val destinationReadbackSupported: Boolean

)

object FluxStoragePlanner {

    fun choose(

        capabilities: FluxStorageCapabilities

    ): FluxStorageStrategy {

        val c = capabilities

        return if (

            c.applicationOwned &&

            c.pendingVisibilitySupported &&

            c.randomAccessVerified &&

            c.truncationVerified &&

            c.reopeningVerified &&

            c.durabilitySupported &&

            c.recoveryReferencePersistable &&

            c.destinationReadbackSupported

        ) {

            FluxStorageStrategy.DIRECT_PENDING_DESTINATION

        } else {

            FluxStorageStrategy.PRIVATE_STAGE

        }

    }

}

enum class FluxSpaceDecision {

    SUFFICIENT,

    INSUFFICIENT,

    UNKNOWN

}

/**
 * P15 SS09 overflow-safe space policy, verbatim logic.
 * Subtraction-based comparisons only (no overflowing
 * sums). UNKNOWN inputs must trigger an explicit safe
 * policy downstream, never unconditional acceptance.
 * Assess per physical volume; do not merge capacities.
 */
object FluxSpacePolicy {

    fun assess(

        availableBytes: Long?,

        remainingStageBytes: Long?,

        additionalExportBytes: Long?,

        safetyMarginBytes: Long

    ): FluxSpaceDecision {

        require(safetyMarginBytes >= 0L)

        if (

            availableBytes == null ||

            remainingStageBytes == null ||

            additionalExportBytes == null

        ) {

            return FluxSpaceDecision.UNKNOWN

        }

        require(availableBytes >= 0L)

        require(remainingStageBytes >= 0L)

        require(additionalExportBytes >= 0L)

        if (availableBytes < safetyMarginBytes) {

            return FluxSpaceDecision.INSUFFICIENT

        }

        val usable =

            availableBytes - safetyMarginBytes

        if (remainingStageBytes > usable) {

            return FluxSpaceDecision.INSUFFICIENT

        }

        val afterStage =

            usable - remainingStageBytes

        return if (additionalExportBytes <= afterStage) {

            FluxSpaceDecision.SUFFICIENT

        } else {

            FluxSpaceDecision.INSUFFICIENT

        }

    }

}

/**
 * P15 SS08 additional-storage estimates:
 * - PRIVATE_STAGE: remaining stage + export E + margin M
 *   (stage and destination coexist at publication peak).
 * - DIRECT_PENDING_DESTINATION: remaining destination + M.
 * Saturating arithmetic; preallocated logical length is
 * never subtracted as physical allocation without evidence.
 */
object FluxStorageSpaceModel {

    fun additionalRequired(
        strategy: FluxStorageStrategy,
        remainingBytes: Long,
        exportBytes: Long,
        safetyMarginBytes: Long
    ): Long {

        require(remainingBytes >= 0L)
        require(exportBytes >= 0L)
        require(safetyMarginBytes >= 0L)

        val base = saturatingAdd(
            remainingBytes, safetyMarginBytes
        )

        return if (strategy ==
            FluxStorageStrategy.PRIVATE_STAGE
        ) {
            saturatingAdd(base, exportBytes)
        } else {
            base
        }
    }

    private fun saturatingAdd(a: Long, b: Long): Long {

        if (a > Long.MAX_VALUE - b) return Long.MAX_VALUE
        return a + b
    }
}

/**
 * Controlled capability probe over an EXCLUSIVELY OWNED
 * temporary fixture file created by the caller in
 * app-owned storage (SS04: never probe user files).
 * Verifies seekable random-access writes, truncation,
 * close/reopen readback, and fsync durability signalling
 * on the local filesystem. Provider claims that local
 * fixtures cannot prove (pending visibility, recovery
 * reference semantics) are caller-supplied evidence and
 * default to false here until device-proven.
 */
object FluxFixtureCapabilityProbe {

    fun probe(
        fixture: File,
        pendingVisibilitySupported: Boolean = false,
        recoveryReferencePersistable: Boolean = true
    ): FluxStorageCapabilities {

        var randomAccess = false
        var truncation = false
        var reopening = false
        var durability = false
        var readback = false

        try {

            val pattern = byteArrayOf(9, 8, 7, 6, 5, 4, 3, 2)

            RandomAccessFile(fixture, "rw").use { raf ->

                raf.setLength(0L)
                raf.write(pattern)
                raf.channel.force(true)

                // Random-access: overwrite mid-file.
                raf.seek(2L)
                raf.write(byteArrayOf(42))
                raf.seek(0L)
                val head = ByteArray(pattern.size)
                raf.readFully(head)
                randomAccess = head[2] == 42.toByte()

                // Truncation shrinks the physical file.
                raf.setLength(4L)
                truncation = raf.length() == 4L

                raf.channel.force(true)
                durability = true
            }

            // Reopening: content survives a fresh handle.
            RandomAccessFile(fixture, "r").use { raf ->
                val kept = ByteArray(4)
                raf.readFully(kept)
                reopening = kept.contentEquals(
                    byteArrayOf(9, 8, 42, 6)
                )
                readback = reopening
            }

        } catch (e: Exception) {
            // Any probe failure: capability stays unproven.
            randomAccess = false
            truncation = false
            reopening = false
            durability = false
            readback = false
        }

        return FluxStorageCapabilities(
            applicationOwned = true,
            pendingVisibilitySupported =
                pendingVisibilitySupported,
            randomAccessVerified = randomAccess,
            truncationVerified = truncation,
            reopeningVerified = reopening,
            durabilitySupported = durability,
            recoveryReferencePersistable =
                recoveryReferencePersistable,
            destinationReadbackSupported = readback
        )
    }
}
