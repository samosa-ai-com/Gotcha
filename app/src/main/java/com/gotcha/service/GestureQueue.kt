package com.gotcha.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/** Keep an accepted gesture in flight even when its caller is cancelled. */
internal class GestureQueue {
    private val lock = Mutex()
    private var pending: CompletableDeferred<Boolean>? = null

    suspend fun await(durationMs: Long, dispatch: ((Boolean) -> Unit) -> Boolean): Boolean = lock.withLock {
        pending?.let { previous ->
            // With no callback, fail closed rather than cancel a gesture of unknown status.
            if (withTimeoutOrNull(1500) { previous.await() } == null) return@withLock false
        }
        val result = CompletableDeferred<Boolean>()
        pending = result
        if (!dispatch { result.complete(it) }) result.complete(false)
        withTimeoutOrNull(durationMs + 1500) { result.await() } ?: false
    }
}
