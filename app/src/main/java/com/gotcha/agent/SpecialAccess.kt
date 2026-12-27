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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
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
            ToolResult.ACCESSIBILITY_ACCESS ->
                DeviceCapabilities.accessibilityState(context) == com.gotcha.tools.AccessibilityState.AVAILABLE
            ToolResult.NOTIFICATION_LISTENER_ACCESS -> DeviceCapabilities.notificationListenerEnabled(context)
            ToolResult.DEVICE_ADMIN -> DeviceCapabilities.deviceAdminActive(context)
            // prepare() returns no consent Intent once the user has agreed.
            ToolResult.VPN_CONSENT -> VpnService.prepare(context) == null
            else -> null
        }
    }.getOrDefault(false)
}

/**
 * Blocks a run until the user grants a special access on its Settings screen,
 * or comes back from it without granting.
 *
 * Polls the grant itself: the app is still in front when the wait starts, so
 * "in front" alone says nothing. What ends a refusal is the round trip seen on
 * [visible]: Gotcha in front, then gone (Settings is showing), then back. A
 * request held while Gotcha was out of sight is delivered as it returns, and
 * that first return is the start of the trip, not its end. Back with no grant,
 * the grant gets [settleMs] to show up before the wait answers no. [timeoutMs]
 * still bounds the whole wait, for a user who never comes back.
 */
internal class SpecialAccessWait(
    private val isGranted: (String) -> Boolean?,
    private val visible: StateFlow<Boolean>,
    private val timeoutMs: Long,
    private val pollMs: Long,
    private val settleMs: Long
) {
    /** Whether [marker] ended up granted. A marker that can't be checked is not waited on. */
    suspend fun await(marker: String, request: () -> Unit = {}): Boolean {
        when (isGranted(marker)) {
            true -> return true
            null -> {
                request()
                return false
            }
            false -> Unit
        }
        return withTimeoutOrNull(timeoutMs) {
            coroutineScope {
                val cameBack = CompletableDeferred<Unit>()
                val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
                    var seenInFront = false
                    var leftAfter = false
                    visible.collect { shown ->
                        when {
                            shown && leftAfter -> cameBack.complete(Unit)
                            shown -> seenInFront = true
                            seenInFront -> leftAfter = true
                        }
                    }
                }
                try {
                    request()
                    while (!cameBack.isCompleted) {
                        if (isGranted(marker) == true) return@coroutineScope true
                        delay(pollMs)
                    }
                    var settled = 0L
                    while (settled < settleMs) {
                        if (isGranted(marker) == true) return@coroutineScope true
                        delay(pollMs)
                        settled += pollMs
                    }
                    isGranted(marker) == true
                } finally {
                    watcher.cancel()
                }
            }
        } ?: false
    }
}
