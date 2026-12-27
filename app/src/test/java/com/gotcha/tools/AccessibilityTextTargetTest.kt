package com.gotcha.tools

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.gotcha.service.GotchaAccessibilityService
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class AccessibilityTextTargetTest {
    @Test
    fun `main agent keeps fuzzy text actions and navigator rejects partial or stale targets`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val service = mockk<GotchaAccessibilityService>()
        val oldService = GotchaAccessibilityService.instance
        val screen = navigatorObservation(1, label = "Wi-Fi preferences")
        val tool = AccessibilityTool(context)
        mockkObject(ScreenPerception)
        try {
            ReflectionHelpers.setStaticField(GotchaAccessibilityService::class.java, "instance", service)
            every { ScreenPerception.observe(1) } returns screen
            every { service.tapByText("Wi-Fi") } returns true
            every { service.longPressByText("Wi-Fi") } returns true

            assertTrue(tool.tap("Wi-Fi", null, null, screen).success)
            assertTrue(tool.longPress("Wi-Fi", null, null, screen).success)
            assertFalse(tool.tap("Wi-Fi", null, null, screen, navigator = true).success)
            assertFalse(tool.longPress("Wi-Fi", null, null, screen, navigator = true).success)

            every { ScreenPerception.observe(1) } returns navigatorObservation(1, windowId = 2)
            assertFalse(tool.tap("Wi-Fi", null, null, screen).success)
            verify(exactly = 1) { service.tapByText("Wi-Fi") }
            verify(exactly = 1) { service.longPressByText("Wi-Fi") }
        } finally {
            ReflectionHelpers.setStaticField(GotchaAccessibilityService::class.java, "instance", oldService)
            unmockkObject(ScreenPerception)
        }
    }
}
