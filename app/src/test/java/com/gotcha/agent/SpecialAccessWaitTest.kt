package com.gotcha.agent

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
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

    private val visible = MutableStateFlow(true)

    private fun waitFor(isGranted: (String) -> Boolean?) =
        SpecialAccessWait(isGranted, visible, timeoutMs = TIMEOUT, pollMs = POLL, settleMs = SETTLE)

    /** Run [wait] with [script] alongside it, as the user acting while the run is blocked. */
    private suspend fun TestScope.during(wait: suspend () -> Boolean, script: suspend () -> Unit): Boolean =
        coroutineScope {
            val user = launch { script() }
            wait().also { user.cancel() }
        }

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
        // Gotcha stays in front throughout, as before Settings opens: that alone is no answer.
        assertFalse(waitFor { false }.await("special:overlay_access"))
        assertEquals(TIMEOUT, currentTime)
    }

    @Test
    fun `coming back from Settings without the grant ends the wait`() = runTest {
        val wait = waitFor { false }
        val granted = during({ wait.await("special:all_files_access") }) {
            delay(1_000) // Settings opens
            visible.value = false
            delay(20_000) // the user looks, and decides not to
            visible.value = true
        }
        assertFalse(granted)
        assertTrue("ends soon after the return, not at the timeout", currentTime <= 21_000 + SETTLE + POLL)
    }

    @Test
    fun `a grant that shows up just after the return still counts`() = runTest {
        var on = false
        val wait = waitFor { on }
        val granted = during({ wait.await("special:all_files_access") }) {
            delay(1_000)
            visible.value = false
            delay(5_000)
            visible.value = true
            delay(600) // the toggle lands a moment late
            on = true
        }
        assertTrue(granted)
    }

    @Test
    fun `the return that delivers a held request does not end the wait`() = runTest {
        // Asked while Gotcha was out of sight (app navigation): Settings only opens
        // once Gotcha is back, so that first return is not a refusal.
        visible.value = false
        var on = false
        val wait = waitFor { on }
        val granted = during({ wait.await("special:write_settings") }) {
            delay(3_000)
            visible.value = true // held request delivered here
            delay(1_000)
            visible.value = false // Settings showing
            delay(10_000)
            on = true
        }
        assertTrue(granted)
        assertTrue(currentTime < 15_000)
    }

    private companion object {
        const val TIMEOUT = 300_000L
        const val POLL = 500L
        const val SETTLE = 1_500L
    }
}
