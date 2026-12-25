package com.flux.engine

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.coroutineContext

/**
 * F5.6 coordinated speed limiting (P16 SS12, P08).
 *
 * ONE global token-bucket authority for every worker and
 * task — never an independent bucket per worker (which
 * would hand each worker the complete global limit).
 *
 * Definitions (SS12): R = configured bytes/second,
 * C = maximum burst capacity, D = elapsed seconds,
 * T = available tokens. Refill: T_new = min(C, T + R*D).
 * Approved bytes B consume B tokens; failed/unapproved
 * bytes are never charged. When tokens are insufficient
 * the caller receives a bounded, CANCELLABLE eligibility
 * delay — cooperatively suspended via [delay], never
 * Thread.sleep inside scheduler ownership locks, and the
 * authority lock is never held across a wait.
 *
 * Learning isolation: while a limit is configured,
 * measured payload rates reflect the limiter, not the
 * network. [contaminatesLearning] advertises exactly that
 * so adaptive learning can exclude limited samples
 * instead of learning the ceiling as if it were capacity.
 *
 * Application payload limiting cannot guarantee exact
 * instantaneous wire-level traffic (SS12); this authority
 * bounds approved application bytes only.
 */
class FluxSpeedLimitAuthority(

    /** Configured ceiling R in bytes/second; null = unlimited. */
    val rateBytesPerSecond: Long?,

    /**
     * Burst capacity C in bytes. Defaults to one second
     * of rate. Must be >= 1 when limiting.
     */
    burstCapacityBytes: Long? = null,

    private val nanoTime: () -> Long = {
        System.nanoTime()
    }

) {

    init {
        require(
            rateBytesPerSecond == null ||
                rateBytesPerSecond > 0L
        ) { "rate must be positive or null (unlimited)" }

        require(
            burstCapacityBytes == null ||
                burstCapacityBytes >= 1L
        ) { "burst capacity must be >= 1" }
    }

    /** Effective burst capacity C (0 when unlimited). */
    val burstCapacityBytes: Long =
        if (rateBytesPerSecond == null) {
            0L
        } else {
            burstCapacityBytes ?: rateBytesPerSecond
        }

    /** True when a ceiling is configured (learning must
     *  exclude samples taken under it). */
    val isLimiting: Boolean
        get() = rateBytesPerSecond != null

    /** Alias documenting the SS12 learning rule. */
    val contaminatesLearning: Boolean
        get() = isLimiting

    private var tokens: Double =
        if (rateBytesPerSecond == null) {
            0.0
        } else {
            this.burstCapacityBytes.toDouble()
        }

    private var lastRefillNs: Long = nanoTime()

    /**
     * Attempts to approve [bytes] now. Returns 0 delay ms
     * when approved (tokens deducted), or the bounded
     * eligibility delay after which approval would succeed
     * (tokens untouched).
     */
    @Synchronized
    fun tryAcquire(bytes: Long): Long {

        require(bytes >= 0L) { "bytes must be >= 0" }

        val rate = rateBytesPerSecond ?: return 0L
        if (bytes == 0L) return 0L

        refill()

        if (tokens >= bytes.toDouble()) {
            tokens -= bytes.toDouble()
            return 0L
        }

        val deficit = bytes.toDouble() - tokens
        val waitSeconds = deficit / rate.toDouble()
        return waitMsCeil(waitSeconds)
    }

    /** Currently available tokens after refill. */
    @Synchronized
    fun availableTokens(): Long {

        if (rateBytesPerSecond == null) return Long.MAX_VALUE
        refill()
        return tokens.toLong()
    }

    /**
     * Cancellable admission: suspends (without holding any
     * lock) until [bytes] are approved, in chunks no
     * larger than the burst capacity. Cancellation aborts
     * promptly and charges nothing for unapproved bytes.
     */
    suspend fun acquire(bytes: Long) {

        require(bytes >= 0L) { "bytes must be >= 0" }

        if (rateBytesPerSecond == null || bytes == 0L) {
            return
        }

        coroutineContext.ensureActive()

        var remaining = bytes
        while (remaining > 0L) {

            coroutineContext.ensureActive()

            val chunk = minOf(
                remaining, burstCapacityBytes
            )

            val waitMs = tryAcquire(chunk)
            if (waitMs <= 0L) {
                remaining -= chunk
            } else {
                // Lock-free cooperative wait (SS12): the
                // synchronized authority is never held
                // across this suspension, and cancellation
                // surfaces immediately from delay().
                try {
                    delay(waitMs)
                } catch (e: CancellationException) {
                    throw e
                }
            }
        }
    }

    @Synchronized
    private fun refill() {

        val rate = rateBytesPerSecond ?: return

        val now = nanoTime()
        val elapsedNs = now - lastRefillNs
        if (elapsedNs <= 0L) return

        lastRefillNs = now

        val added = rate.toDouble() *
            (elapsedNs / 1_000_000_000.0)

        tokens = minOf(
            burstCapacityBytes.toDouble(),
            tokens + added
        )
    }

    private fun waitMsCeil(seconds: Double): Long {

        val ms = kotlin.math.ceil(seconds * 1000.0)
        if (!ms.isFinite()) return Long.MAX_VALUE
        if (ms >= Long.MAX_VALUE.toDouble()) {
            return Long.MAX_VALUE
        }
        return ms.toLong().coerceAtLeast(1L)
    }
}
