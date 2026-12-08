package com.gotcha.agent

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The special-access wait, in virtual time: it must resume on a grant of any
 * checkable marker, and must not wait at all on one it cannot check (the
 * review of PR #206 found every marker but All files access stalling 5 minutes).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SpecialAccessWaitTest {

    private fun waitFor(isGranted: (String) -> Boolean?) =
        SpecialAccessWait(isGranted, timeoutMs = TIMEOUT, pollMs = POLL)

    @Test
    fun `an already granted marker returns at once`() = runTest {
        assertTrue(waitFor { true }.await("special:write_settings"))
        assertEquals(0L, currentTime)
    }

    @Test
    fun `a marker that cannot be checked is not waited on`() = runTest {
        assertFalse(waitFor { null }.await("special:health_connect"))
        assertEquals(0L, currentTime)
    }

    @Test
    fun `a grant that lands during the wait ends it there`() = runTest {
        var granted = false
        val wait = waitFor { granted }
        // Not All files access: the bug this guards answered false for every other marker.
        val grantAt = 12_000L
        var answered = false
        val result = coroutineScope {
            launch {
                delay(grantAt)
                granted = true
            }
            wait.await("special:write_settings").also { answered = true }
        }
        assertTrue(answered)
        assertTrue(result)
        assertTrue("resumed within one poll of the grant", currentTime in grantAt..grantAt + POLL)
    }

    @Test
    fun `no grant gives up at the timeout`() = runTest {
        assertFalse(waitFor { false }.await("special:overlay_access"))
        assertEquals(TIMEOUT, currentTime)
    }

    private companion object {
        const val TIMEOUT = 300_000L
        const val POLL = 500L
    }
}
