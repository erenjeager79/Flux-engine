package com.flux.engine

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * F4.6 generation tokens + execution registry (P12 SS05–SS07).
 *
 * Every running execution carries a [FluxExecutionToken];
 * every async callback touching mutable task state must
 * verify it before acting. The in-memory [FluxExecutionRegistry]
 * complements Room transactional ownership: within one
 * process it prevents duplicate registration and makes
 * stale cleanup harmless (releasing an old generation can
 * never remove a newer execution). It is NOT a complete
 * controller and does not survive process death — Room CAS
 * remains the durable authority (F4.4 protocols).
 */
@JvmInline
value class FluxTaskId(val value: String) {
    init {
        require(value.isNotBlank())
    }
}

data class FluxExecutionToken(
    val taskId: FluxTaskId,
    val generation: Long
) {
    init {
        require(generation > 0L)
    }
}

class FluxExecutionRegistry {

    private val active = ConcurrentHashMap<FluxTaskId, FluxExecutionToken>()

    fun register(token: FluxExecutionToken): Boolean {
        return active.putIfAbsent(token.taskId, token) == null
    }

    fun owns(token: FluxExecutionToken): Boolean {
        return active[token.taskId] == token
    }

    fun release(token: FluxExecutionToken): Boolean {
        return active.remove(token.taskId, token)
    }

    fun activeCount(): Int = active.size

    fun tokenFor(taskId: FluxTaskId): FluxExecutionToken? =
        active[taskId]
}

/**
 * Per-task command serialization (P12 SS07): commands for a
 * single task are ordered through that task's Mutex; distinct
 * tasks never block each other. Duplicate resume/pause
 * idempotence is still enforced by Room CAS in the protocol
 * layer — the serializer only guarantees ordering, never
 * holds a lock across worker joins, and never runs a
 * download inside the lock.
 */
class FluxTaskCommandSerializer {

    private val locks = ConcurrentHashMap<FluxTaskId, Mutex>()

    suspend fun <T> withTask(
        taskId: FluxTaskId,
        block: suspend () -> T
    ): T {

        val mutex = locks.computeIfAbsent(taskId) { Mutex() }
        return mutex.withLock { block() }
    }
}
