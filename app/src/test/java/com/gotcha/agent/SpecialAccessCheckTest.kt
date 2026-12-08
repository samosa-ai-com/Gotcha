package com.gotcha.agent

import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.gotcha.tools.ToolResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSettings

/** The per-marker answers the special-access wait polls. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SpecialAccessCheckTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun `do not disturb follows the real grant`() {
        val nm = shadowOf(context.getSystemService(NotificationManager::class.java))
        nm.setNotificationPolicyAccessGranted(false)
        assertEquals(false, SpecialAccessCheck.isGranted(context, ToolResult.DND_ACCESS))
        nm.setNotificationPolicyAccessGranted(true)
        assertEquals(true, SpecialAccessCheck.isGranted(context, ToolResult.DND_ACCESS))
    }

    @Test
    fun `overlay follows the real grant`() {
        ShadowSettings.setCanDrawOverlays(false)
        assertEquals(false, SpecialAccessCheck.isGranted(context, ToolResult.OVERLAY_ACCESS))
        ShadowSettings.setCanDrawOverlays(true)
        assertEquals(true, SpecialAccessCheck.isGranted(context, ToolResult.OVERLAY_ACCESS))
    }

    @Test
    fun `every other checkable marker answers rather than defers`() {
        listOf(
            ToolResult.ALL_FILES_ACCESS,
            ToolResult.WRITE_SETTINGS,
            ToolResult.USAGE_ACCESS,
            ToolResult.ACCESSIBILITY_ACCESS,
            ToolResult.NOTIFICATION_LISTENER_ACCESS,
            ToolResult.DEVICE_ADMIN,
            ToolResult.VPN_CONSENT
        ).forEach { marker ->
            assert(SpecialAccessCheck.isGranted(context, marker) != null) { "$marker should be checkable" }
        }
    }

    @Test
    fun `markers with no synchronous check are not waited on`() {
        assertNull(SpecialAccessCheck.isGranted(context, ToolResult.HEALTH_CONNECT))
        assertNull(SpecialAccessCheck.isGranted(context, ToolResult.TERMUX_ACCESS))
        assertNull(SpecialAccessCheck.isGranted(context, "special:something_new"))
    }
}
