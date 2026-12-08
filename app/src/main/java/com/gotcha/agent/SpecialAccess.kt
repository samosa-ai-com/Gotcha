package com.gotcha.agent

import android.app.AppOpsManager
import android.app.NotificationManager
import android.content.Context
import android.net.VpnService
import android.os.Build
import android.os.Environment
import android.os.Process
import android.provider.Settings
import com.gotcha.tools.DeviceCapabilities
import com.gotcha.tools.ToolResult
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/** Whether a special-access marker is granted, for the markers that can be told. */
internal object SpecialAccessCheck {

    /**
     * True or false for a marker whose grant can be read right now; null for one
     * that can't be read here, which the caller must not wait on.
     *
     * Health Connect only reports grants through a suspend call, and Termux needs
     * its allow-external-apps property alongside the runtime permission, which no
     * API reports. Waiting on either would always run to the timeout.
     */
    fun isGranted(context: Context, marker: String): Boolean? = runCatching {
        when (marker) {
            ToolResult.ALL_FILES_ACCESS ->
                Build.VERSION.SDK_INT < Build.VERSION_CODES.R || Environment.isExternalStorageManager()
            ToolResult.WRITE_SETTINGS -> Settings.System.canWrite(context)
            ToolResult.OVERLAY_ACCESS -> DeviceCapabilities.overlayAllowed(context)
            ToolResult.DND_ACCESS ->
                context.getSystemService(NotificationManager::class.java)?.isNotificationPolicyAccessGranted == true
            ToolResult.USAGE_ACCESS -> context.getSystemService(AppOpsManager::class.java)?.unsafeCheckOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                context.packageName
            ) == AppOpsManager.MODE_ALLOWED
            ToolResult.ACCESSIBILITY_ACCESS -> DeviceCapabilities.accessibilityEnabled(context)
            ToolResult.NOTIFICATION_LISTENER_ACCESS -> DeviceCapabilities.notificationListenerEnabled(context)
            ToolResult.DEVICE_ADMIN -> DeviceCapabilities.deviceAdminActive(context)
            // prepare() returns no consent Intent once the user has agreed.
            ToolResult.VPN_CONSENT -> VpnService.prepare(context) == null
            else -> null
        }
    }.getOrDefault(false)
}

/**
 * Blocks a run until the user grants a special access on its Settings screen.
 *
 * Polls the grant itself: returning to the app proves nothing, and the app is
 * still in front when the wait starts. Gives up at [timeoutMs] so a run cannot
 * hang forever.
 */
internal class SpecialAccessWait(
    private val isGranted: (String) -> Boolean?,
    private val timeoutMs: Long,
    private val pollMs: Long
) {
    /** Whether [marker] ended up granted. A marker that can't be checked is not waited on. */
    suspend fun await(marker: String): Boolean {
        when (isGranted(marker)) {
            true -> return true
            null -> return false
            false -> Unit
        }
        return withTimeoutOrNull(timeoutMs) {
            while (isGranted(marker) != true) delay(pollMs)
            true
        } ?: false
    }
}
