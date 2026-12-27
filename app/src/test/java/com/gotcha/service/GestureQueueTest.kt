package com.gotcha.service

import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class GestureQueueTest {
    @Test fun `follow-up waits for long press completion and reports platform cancellation`() = runTest {
        val queue = GestureQueue()
        val callbacks = mutableListOf<(Boolean) -> Unit>()
        val longPress = async { queue.await(1000) { callbacks.add(it) } }
        val tap = async { queue.await(50) { callbacks.add(it) } }
        runCurrent()
        assertEquals(1, callbacks.size)
        assertFalse(longPress.isCompleted)
        callbacks[0](true)
        runCurrent()
        assertTrue(longPress.await())
        assertEquals(2, callbacks.size)
        callbacks[1](false)
        assertFalse(tap.await())
    }

    @Test fun `cancelling caller does not release an accepted platform gesture`() = runTest {
        val queue = GestureQueue()
        lateinit var first: (Boolean) -> Unit
        val cancelled = async {
            queue.await(1000) {
                first = it
                true
            }
        }
        runCurrent()
        cancelled.cancelAndJoin()
        var dispatched = false
        val next = async {
            queue.await(50) {
                dispatched = true
                it(true)
                true
            }
        }
        runCurrent()
        assertFalse(dispatched)
        first(true)
        assertTrue(next.await())
    }

    @Test fun `no callback times out and does not dispatch over an unknown gesture`() = runTest {
        val queue = GestureQueue()
        assertFalse(queue.await(50) { true })
        assertFalse(queue.await(50) { error("Dispatched over an unknown gesture") })
    }
}
