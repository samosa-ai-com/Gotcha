package com.gotcha.tools

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.gotcha.data.SettingsRepository
import com.gotcha.testsupport.FakeAndroidKeyStore
import com.gotcha.tools.ShellEntitlement.Access
import com.gotcha.tools.ShellEntitlement.TierAnswer
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Unit tests run the debug build, where [ShellEntitlement.access] always allows, so these read
 * the remembered answer through [ShellEntitlement.remembered].
 */
@RunWith(RobolectricTestRunner::class)
// A plain Application: GotchaApp.onCreate starts its own plan check on a background thread,
// which raced these tests for the same stored answer and the same refresh lock.
@Config(sdk = [34], application = android.app.Application::class)
class ShellEntitlementTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private var now = 1_000_000_000_000L
    private val hour = 60L * 60 * 1000

    private class Source(var answer: TierAnswer) : ShellEntitlement.TierSource {
        var calls = 0
        override suspend fun fetch(): TierAnswer {
            calls++
            return answer
        }
    }

    private suspend fun refresh(source: Source, force: Boolean = false) {
        ShellEntitlement.refresh(context, force, source) { now }
    }

    private fun remembered() = ShellEntitlement.remembered(context, now)

    @Before
    fun setUp() {
        ShellEntitlement.onSignedIn(context)
        ShellEntitlement.resetRefreshLockForTest()
    }

    @Test
    fun `nothing remembered means the backend has to be asked`() {
        assertEquals(Access.NEEDS_CHECK, remembered())
        assertNull(ShellEntitlement.allowedUntil(context, now))
    }

    @Test
    fun `Pro and Influencer accounts are allowed and other tiers are not`() = runTest {
        for (tier in listOf("pro", "influencer")) {
            refresh(Source(TierAnswer.Tier(tier)), force = true)
            assertEquals(tier, Access.ALLOWED, remembered())
        }

        for (tier in listOf("free", "premium")) {
            refresh(Source(TierAnswer.Tier(tier)), force = true)
            assertEquals(tier, Access.NOT_PRO, remembered())
        }
    }

    @Test
    fun `the backend is asked once a day, not on every call`() = runTest {
        val source = Source(TierAnswer.Tier("pro"))
        refresh(source)
        now += 23 * hour
        refresh(source)
        assertEquals(1, source.calls)

        now += 2 * hour
        refresh(source)
        assertEquals(2, source.calls)
    }

    @Test
    fun `offline the shell keeps working for 72 hours after the last Pro answer`() = runTest {
        // force = true, so this does not depend on what a previous test left in the shared
        // preferences: without it the assertion below can see a stale state and fail
        // intermittently depending on test order.
        refresh(Source(TierAnswer.Tier("pro")), force = true)
        val offline = Source(TierAnswer.Unavailable)

        now += 71 * hour
        refresh(offline)
        assertEquals(Access.ALLOWED, remembered())

        now += 2 * hour
        refresh(offline)
        assertEquals(Access.NEEDS_CHECK, remembered())
    }

    @Test
    fun `an unanswered ask is not repeated on every call`() = runTest {
        val offline = Source(TierAnswer.Unavailable)
        refresh(offline)
        refresh(offline)
        now += 10 * 60 * 1000
        refresh(offline)
        assertEquals(1, offline.calls)

        now += 6 * 60 * 1000
        refresh(offline)
        assertEquals(2, offline.calls)
    }

    @Test
    fun `a tier id spelled with capitals still counts as Pro`() = runTest {
        refresh(Source(TierAnswer.Tier("Pro")), force = true)
        assertEquals(Access.ALLOWED, remembered())
        refresh(Source(TierAnswer.Tier("INFLUENCER")), force = true)
        assertEquals(Access.ALLOWED, remembered())
    }

    @Test
    fun `asking by hand ignores the rest after an unanswered ask`() = runTest {
        val source = Source(TierAnswer.Unavailable)
        refresh(source)
        source.answer = TierAnswer.Tier("pro")
        refresh(source, force = true)
        assertEquals(2, source.calls)
        assertEquals(Access.ALLOWED, remembered())
    }

    @Test
    fun `a daily check that succeeds restarts the offline window`() = runTest {
        val source = Source(TierAnswer.Tier("pro"))
        refresh(source)
        now += 48 * hour
        refresh(source)
        assertEquals(now + ShellEntitlement.OFFLINE_WINDOW_MILLIS, ShellEntitlement.allowedUntil(context, now))
    }

    @Test
    fun `a plan that ended turns the shell off at the next check, not after the offline window`() = runTest {
        val source = Source(TierAnswer.Tier("pro"))
        refresh(source)
        now += 25 * hour
        source.answer = TierAnswer.Tier("free")
        refresh(source)
        assertEquals(Access.NOT_PRO, remembered())
    }

    @Test
    fun `setting the clock back does not extend the offline window`() = runTest {
        refresh(Source(TierAnswer.Tier("pro")))
        now -= 2 * hour
        assertEquals(Access.NEEDS_CHECK, remembered())
    }

    @Test
    fun `a dead session counts as signed out`() = runTest {
        refresh(Source(TierAnswer.Tier("pro")))
        refresh(Source(TierAnswer.SignedOut), force = true)
        assertEquals(Access.SIGNED_OUT, remembered())
    }

    @Test
    fun `a missing token during a backend refresh keeps the remembered Pro answer`() = runTest {
        refresh(Source(TierAnswer.Tier("pro")), force = true)
        // The real source with no stored session. Its token is given here rather than read from
        // encrypted storage, which on a background thread could hang and hold the refresh lock.
        ShellEntitlement.refresh(context, force = true, ShellEntitlement.BackendTierSource(context) { "" }) { now }
        assertEquals(Access.ALLOWED, remembered())
    }

    @Test
    fun `signing out turns the shell off at once and signing in asks again`() = runTest {
        FakeAndroidKeyStore.setUp()
        val settings = SettingsRepository(context)
        refresh(Source(TierAnswer.Tier("pro")))
        assertEquals(Access.ALLOWED, remembered())

        settings.clearSamosaSession()
        assertEquals(Access.SIGNED_OUT, remembered())

        settings.saveSamosaSession("token", "user@example.com")
        assertEquals(Access.NEEDS_CHECK, remembered())
    }

    @Test
    fun `the tier is remembered and forgotten with the session`() = runTest {
        FakeAndroidKeyStore.setUp()
        val settings = SettingsRepository(context)
        assertNull(ShellEntitlement.knownTier(context))
        refresh(Source(TierAnswer.Tier("free")))
        assertEquals("free", ShellEntitlement.knownTier(context))

        // An unanswered check keeps what was learnt.
        refresh(Source(TierAnswer.Unavailable), force = true)
        assertEquals("free", ShellEntitlement.knownTier(context))

        settings.clearSamosaSession()
        assertNull(ShellEntitlement.knownTier(context))

        settings.saveSamosaSession("token", "user@example.com")
        assertNull(ShellEntitlement.knownTier(context))
    }
}
