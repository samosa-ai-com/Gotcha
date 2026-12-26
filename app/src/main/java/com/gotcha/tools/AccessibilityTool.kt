package com.gotcha.tools

import android.content.Context
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import com.gotcha.service.GotchaAccessibilityService

/**
 * Tier 3 — drives arbitrary app UIs through the [GotchaAccessibilityService].
 *
 * Every method first checks that the service is actually enabled and bound; if not
 * it returns [ToolResult.permissionNeeded] with the [ToolResult.ACCESSIBILITY_ACCESS]
 * marker so the UI can deep-link the user to Settings → Accessibility.
 */
class AccessibilityTool(private val context: Context) {

    /** Read the visible on-screen text of whatever app is in the foreground. */
    fun readScreen(): ToolResult {
        val service = GotchaAccessibilityService.instance
        if (service == null) return unavailable()
        val lines = service.dumpScreenText()
        return if (lines.isEmpty()) {
            ToolResult.ok("No readable text is on screen right now.")
        } else {
            ToolResult.ok("On-screen text (${lines.size} items):\n" + lines.joinToString("\n") { "- $it" })
        }
    }

    /** Read screen text AND flag for full-resolution screenshot capture. */
    fun readScreenRaw(): ToolResult {
        val service = GotchaAccessibilityService.instance
        if (service == null) return unavailable()
        val lines = service.dumpScreenText()
        val text = if (lines.isEmpty()) {
            "No readable text is on screen right now."
        } else {
            lines.joinToString("\n") { "- $it" }
        }
        return ToolResult.ok("read_screen_raw:$text")
    }

    /** Tap either an on-screen element matching [text], or absolute coordinates. */
    suspend fun tap(text: String?, x: Int?, y: Int?, observation: ScreenPerception.Observation? = null): ToolResult {
        val service = GotchaAccessibilityService.instance ?: return unavailable()
        return when {
            !text.isNullOrBlank() && observation != null -> {
                val index = matchingIndex(text, observation) ?: return ambiguousText()
                tapByIndex(index, observation)
            }
            !text.isNullOrBlank() ->
                if (service.tapByText(text)) {
                    ToolResult.ok("Tapped an element matching \"$text\".")
                } else {
                    ToolResult.error(
                        "Found no clickable element matching \"$text\" on screen. " +
                            "Use read_screen to see available elements and try tap_index with the correct index."
                    )
                }
            x != null && y != null ->
                if (service.tapAt(x.toFloat(), y.toFloat()) { stillValid(observation) }) {
                    ToolResult.ok("Tapped at ($x, $y).")
                } else {
                    ToolResult.error(
                        "The tap did not complete. It may have partially run — use " +
                            "read_screen first to refresh state."
                    )
                }
            else -> ToolResult.error(
                "Provide either 'text' to match, or both 'x' and 'y' coordinates. You may also use tap_index with " +
                    "an index from read_screen."
            )
        }
    }

    /** Long-press either an on-screen element matching [text], or absolute coordinates. */
    suspend fun longPress(text: String?, x: Int?, y: Int?, observation: ScreenPerception.Observation? = null): ToolResult {
        val service = GotchaAccessibilityService.instance ?: return unavailable()
        return when {
            !text.isNullOrBlank() && observation != null -> {
                val index = matchingIndex(text, observation) ?: return ambiguousText()
                longPressByIndex(index, observation)
            }
            !text.isNullOrBlank() ->
                if (service.longPressByText(text)) {
                    ToolResult.ok("Long-pressed an element matching \"$text\".")
                } else {
                    ToolResult.error(
                        "Found no element matching \"$text\" on screen. You may use read_screen to see available elements, " +
                            "then try long_press_index with the correct index."
                    )
                }
            x != null && y != null ->
                if (service.longPressAt(x.toFloat(), y.toFloat()) { stillValid(observation) }) {
                    ToolResult.ok("Long-pressed at ($x, $y).")
                } else {
                    ToolResult.error(
                        "The long press did not complete. It may have partially run — use " +
                            "read_screen to verify the state before proceeding."
                    )
                }
            else -> ToolResult.error(
                "Provide either 'text' to match, or both 'x' and 'y' coordinates. You may also use long_press_index with " +
                    "an index from read_screen."
            )
        }
    }

    /** Swipe in a named direction, or between explicit coordinates. */
    suspend fun swipe(
        direction: String?,
        x1: Int?,
        y1: Int?,
        x2: Int?,
        y2: Int?,
        normalized: Boolean = false,
        distance: Int? = null,
        index: Int? = null,
        observation: ScreenPerception.Observation? = null
    ): ToolResult {
        val service = GotchaAccessibilityService.instance ?: return unavailable()
        if (index != null) {
            return swipeOnElement(service, direction, index, distance, observation)
        }
        if (x1 != null && y1 != null && x2 != null && y2 != null) {
            val (w, h) = observation?.let { it.width to it.height } ?: service.displaySize()
            val (sx, sy, ex, ey) = if (normalized) {
                val s = ScreenPerception.normalizeToPixel(x1, y1, w, h)
                val e = ScreenPerception.normalizeToPixel(x2, y2, w, h)
                listOf(s.first.toFloat(), s.second.toFloat(), e.first.toFloat(), e.second.toFloat())
            } else {
                listOf(
                    x1.coerceIn(0, w - 1).toFloat(), y1.coerceIn(0, h - 1).toFloat(),
                    x2.coerceIn(0, w - 1).toFloat(), y2.coerceIn(0, h - 1).toFloat()
                )
            }
            return if (service.swipe(sx, sy, ex, ey) { stillValid(observation) }) {
                ToolResult.ok("Swiped from (${sx.toInt()}, ${sy.toInt()}) to (${ex.toInt()}, ${ey.toInt()}).")
            } else {
                ToolResult.error(
                    "The swipe did not complete. Re-observe the screen before proceeding."
                )
            }
        }
        val (width, height) = service.displaySize()
        val (sx, sy, ex, ey) = swipeGeometry(direction, android.graphics.Rect(0, 0, width, height), distance)
            ?: return ToolResult.error("Provide a direction (up/down/left/right) or explicit coordinates.")
        return if (service.swipe(sx, sy, ex, ey, 500) { stillValid(observation) }) {
            ToolResult.ok("Swiped $direction.")
        } else {
            ToolResult.error(
                "The swipe did not complete. Re-observe the screen before proceeding."
            )
        }
    }

    private suspend fun swipeOnElement(
        service: GotchaAccessibilityService,
        direction: String?,
        index: Int,
        distance: Int?,
        observation: ScreenPerception.Observation?
    ): ToolResult {
        val element = ScreenPerception.resolveElementByIndex(index, observation) ?: return staleIndex(index)
        val bounds = visibleBounds(element, service) ?: return staleIndex(index)
        val (sx, sy, ex, ey) = swipeGeometry(direction, bounds, distance)
            ?: return ToolResult.error("Cannot scroll element $index in direction '$direction'.")
        return if (service.swipe(sx, sy, ex, ey, 500) { stillValid(observation) }) {
            ToolResult.ok("Swiped $direction on element $index.")
        } else {
            ToolResult.error("Swipe on element $index did not complete. Re-observe before proceeding.")
        }
    }

    private fun visibleBounds(
        element: ScreenPerception.UiElement,
        service: GotchaAccessibilityService
    ): android.graphics.Rect? {
        val parts = element.bounds.split(",").map { it.trim().toIntOrNull() }
        if (parts.size != 4 || parts.any { it == null }) return null
        val bounds = android.graphics.Rect(parts[0]!!, parts[1]!!, parts[2]!!, parts[3]!!)
        val (width, height) = service.displaySize()
        return bounds.takeIf { it.intersect(0, 0, width, height) }
    }

    private fun matchingIndex(text: String, observation: ScreenPerception.Observation): Int? =
        observation.elements.singleOrNull { it.enabled && it.text.equals(text.trim(), ignoreCase = true) }?.index

    private fun ambiguousText(): ToolResult =
        ToolResult.error("No unique element matches that label. Re-observe and choose an element index.")

    private fun stillValid(observation: ScreenPerception.Observation?): Boolean =
        observation == null || observation.matches(ScreenPerception.observe(observation.id))

    private fun staleIndex(index: Int): ToolResult =
        ToolResult.error("Element $index is missing or stale. Re-observe the screen before taking another action.")

    /** Type text into the currently focused input field or target an element directly by index. */
    fun inputText(
        text: String,
        index: Int? = null,
        observation: ScreenPerception.Observation? = null
    ): ToolResult {
        val service = GotchaAccessibilityService.instance ?: return unavailable()
        if (index != null) {
            val element = ScreenPerception.resolveElementByIndex(index, observation) ?: return staleIndex(index)
            if (element.editable && service.typeTextIntoNodeByBounds(element.bounds, element.resourceId, text)) {
                return ToolResult.ok("Entered text in element $index.")
            }
            return ToolResult.error("Element $index did not accept text. Re-observe and select an editable field.")
        }
        return if (service.typeText(text)) {
            ToolResult.ok("Entered text in the focused field.")
        } else {
            ToolResult.error("No editable field is focused. Try passing the index of the text field.")
        }
    }

    /** Perform a device-wide navigation gesture via the accessibility service (back/home/recents/...). */
    fun globalAction(action: String): ToolResult {
        val service = GotchaAccessibilityService.instance ?: return unavailable()
        return if (service.performGlobal(action)) {
            ToolResult.ok("Performed global action: $action.")
        } else {
            ToolResult.error(
                "Unknown or unsupported global action '$action'. " +
                    "Use back, home, recents, notifications, quick_settings, or lock_screen."
            )
        }
    }

    /** Tap a UI element by its index from the numbered elements list. */
    suspend fun tapByIndex(index: Int, observation: ScreenPerception.Observation? = null): ToolResult {
        val service = GotchaAccessibilityService.instance ?: return unavailable()
        val element = ScreenPerception.resolveElementByIndex(index, observation) ?: return staleIndex(index)
        val bounds = visibleBounds(element, service) ?: return staleIndex(index)
        val cx = bounds.exactCenterX()
        val cy = bounds.exactCenterY()
        return if (service.tapAt(cx, cy) { stillValid(observation) }) {
            ToolResult.ok("Tapped element $index: \"${element.text.take(50)}\" at (${cx.toInt()}, ${cy.toInt()}).")
        } else {
            ToolResult.error(
                "Tap on element $index did not complete. It may have partially run — use " +
                    "read_screen to verify the state before proceeding."
            )
        }
    }

    /** Long-press a UI element by its index from the numbered elements list. */
    suspend fun longPressByIndex(index: Int, observation: ScreenPerception.Observation? = null): ToolResult {
        val service = GotchaAccessibilityService.instance ?: return unavailable()
        val element = ScreenPerception.resolveElementByIndex(index, observation) ?: return staleIndex(index)
        val bounds = visibleBounds(element, service) ?: return staleIndex(index)
        val cx = bounds.exactCenterX()
        val cy = bounds.exactCenterY()
        return if (service.longPressAt(cx, cy) { stillValid(observation) }) {
            ToolResult.ok(
                "Long-pressed element $index: \"${element.text.take(50)}\" at (${cx.toInt()}, ${cy.toInt()})."
            )
        } else {
            ToolResult.error(
                "Long press on element $index did not complete. It may have partially run — use " +
                    "read_screen to verify the state before proceeding."
            )
        }
    }

    fun pressKey(key: String): ToolResult {
        val k = key.lowercase().trim()
        val globalKeys = setOf("back", "home", "recents", "notifications", "quick_settings", "lock_screen")
        if (k in globalKeys) return globalAction(k)
        if (k == "enter") {
            val service = GotchaAccessibilityService.instance ?: return unavailable()
            try {
                val root = service.rootInActiveWindow
                val result = try {
                    val focused = root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                    if (focused != null) {
                        try {
                            Build.VERSION.SDK_INT >= 33 &&
                                focused.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
                        } finally {
                            focused.recycle()
                        }
                    } else {
                        false
                    }
                } finally { try { root?.recycle() } catch (_: Exception) { } }
                if (result) return ToolResult.ok("Pressed Enter.")
            } catch (_: Exception) { }
            return ToolResult.error("The focused field did not accept Enter. Re-observe and use a visible submit control.")
        }
        return ToolResult.error(
            "Unknown key '$key'. Valid: ${(globalKeys + "enter").joinToString(", ")}."
        )
    }

    /**
     * Why the service could not be reached, as something the user can act on.
     *
     * Both branches carry [ToolResult.ACCESSIBILITY_ACCESS] so the host opens
     * Settings ▸ Accessibility either way — the screen is the same, only the
     * instruction on it differs.
     */
    private fun unavailable(): ToolResult = when (DeviceCapabilities.accessibilityState(context)) {
        AccessibilityState.ENABLED_BUT_NOT_BOUND -> ToolResult.permissionNeeded(
            ToolResult.ACCESSIBILITY_ACCESS,
            "The Gotcha accessibility service is switched on but is not running — Android " +
                "stops it after an app update or under memory pressure. I have opened " +
                "Accessibility settings; please toggle Gotcha off and on there, then ask again."
        )
        // OFF, and the AVAILABLE branch: reaching here with a bound service means
        // it was unbound between the state read and the call, which is the same
        // problem from the user's side.
        else -> ToolResult.permissionNeeded(
            ToolResult.ACCESSIBILITY_ACCESS,
            "This action needs the Gotcha accessibility service, which is switched off. " +
                "I have opened Accessibility settings — please enable Gotcha there and ask again."
        )
    }
}

internal fun swipeGeometry(
    direction: String?,
    bounds: android.graphics.Rect,
    distance: Int?
): List<Float>? {
    val key = direction?.lowercase()?.trim()
    val horizontal = key == "left" || key == "right"
    if (!horizontal && key != "up" && key != "down") return null
    val start = if (horizontal) bounds.left else bounds.top
    val length = if (horizontal) bounds.width() else bounds.height()
    if (length < 2) return null
    val forward = key == "right" || key == "down"
    val from = start + (length - 1) * if (forward) 0.8f else 0.2f
    val amount = distance?.takeIf { it > 0 }?.toFloat() ?: length * 0.6f
    val to = (from + if (forward) -amount else amount).coerceIn(start.toFloat(), (start + length - 1).toFloat())
    return if (horizontal) {
        val y = bounds.exactCenterY()
        listOf(from, y, to, y)
    } else {
        val x = bounds.exactCenterX()
        listOf(x, from, x, to)
    }
}
