package com.gotcha.tools

import android.content.Context
import android.graphics.Rect
import androidx.test.core.app.ApplicationProvider
import com.gotcha.data.LlmProvider
import com.gotcha.data.Settings
import com.gotcha.testsupport.FakeAndroidKeyStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class NavigationExecutionTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var server: MockWebServer

    @get:Rule val temporary = TemporaryFolder()

    @Before fun setUp() {
        FakeAndroidKeyStore.setUp()
        server = MockWebServer()
        server.start()
    }

    @After fun tearDown() {
        server.shutdown()
    }

    @Test fun `horizontal swipe uses width and element distances are clamped`() {
        val full = Rect(0, 0, 1080, 2340)
        val left = swipeGeometry("left", full, null)!!
        assertEquals(648f, left[2] - left[0], 0.01f)
        assertTrue(left[2] < 1080f)
        val right = swipeGeometry("right", Rect(100, 200, 300, 500), 999)!!
        assertEquals(100f, right[2], 0.01f)
        val down = swipeGeometry("down", Rect(100, 200, 300, 500), 30)!!
        assertEquals(30f, down[1] - down[3], 0.01f)
    }

    @Test fun `disabled and unbound services stop before the model request`() = runTest {
        val stateNames = listOf(
            AccessibilityState.OFF to "disabled",
            AccessibilityState.ENABLED_BUT_NOT_BOUND to "not connected"
        )
        for ((state, text) in stateNames) {
            val output = session(state = { state }).run()
            assertEquals(NavigationOutcome.BLOCKED, output.outcome)
            assertEquals(ToolResult.ACCESSIBILITY_ACCESS, output.needsPermission)
            assertTrue(output.finalAnswer.contains(text))
        }
        assertEquals(0, server.requestCount)
    }

    @Test fun `locked screen stops without capture or model dispatch`() = runTest {
        val keyguard = context.getSystemService(android.app.KeyguardManager::class.java)!!
        org.robolectric.Shadows.shadowOf(keyguard).setKeyguardLocked(true)
        val output = session(read = { error("Locked screen must not be read.") }).run()
        assertEquals(NavigationOutcome.BLOCKED, output.outcome)
        assertTrue(output.finalAnswer.contains("screen is locked"))
        assertEquals(0, server.requestCount)
    }

    @Test fun `plain text and mixed completion never dispatch or report success`() = runTest {
        enqueueContent("Done!")
        enqueueCalls("tap_index" to """{"index":1}""", complete(2))
        enqueueContent("")
        val output = session().run()
        assertFalse(output.success)
        assertTrue(output.finalAnswer.contains("Invalid navigator response"))
        assertEquals(3, server.requestCount)
    }

    @Test fun `a pre-dispatch rejection does not prevent an evidence-based completion`() = runTest {
        enqueueCalls("tap_index" to """{"index":1}""")
        enqueueCalls(complete(2))
        val output = session(execute = { _, _, _ ->
            ToolResult.error("Element 1 is stale. Re-observe the screen.")
        }).run()
        assertTrue(output.finalAnswer, output.success)
        assertFalse(output.finalAnswer.contains("may already have taken effect"))
    }

    @Test fun `a stale open app request is not a launch failure`() = runTest {
        enqueueCalls("open_app" to """{"package_name":"test.app"}""")
        enqueueCalls(complete(2))
        val output = session(execute = { _, _, _ ->
            ToolResult.error("The observed screen changed. Re-observe before acting.")
        }).run()
        assertTrue(output.finalAnswer, output.success)
    }

    @Test fun `safe rejection does not warn about a possible side effect`() = runTest {
        enqueueCalls("tap_index" to """{"index":1}""")
        val output = session(
            steps = 1,
            execute = { _, _, _ -> ToolResult.error("Gesture rejected before dispatch") }
        ).run()
        assertEquals(NavigationOutcome.FAILED, output.outcome)
        assertFalse(output.finalAnswer.contains("may already have taken effect"))
    }

    @Test fun `interrupted gesture stays unverified until the screen shows a change`() = runTest {
        var applied = false
        enqueueCalls("tap_index" to """{"index":1}""")
        enqueueCalls(complete(2))
        enqueueCalls(complete(3))
        val output = session(
            read = { id ->
                if (id >= 3) applied = true
                navigatorObservation(id, label = if (applied) "Wi-Fi on" else "Wi-Fi")
            },
            execute = { _, _, _ -> ToolResult.error("Gesture interrupted").copy(effectUncertain = true) }
        ).run()
        assertTrue(output.finalAnswer, output.success)
        assertTrue(output.finalAnswer.contains("Wi-Fi on"))
        assertEquals(3, server.requestCount)
    }

    @Test fun `environmental churn does not exhaust the response contract budget`() = runTest {
        var reads = 0
        enqueueContent("First malformed reply")
        enqueueContent("Second malformed reply")
        enqueueCalls(complete(3))
        enqueueCalls(complete(4))
        val output = session(read = { id ->
            if (id == 3L && ++reads == 3) {
                navigatorObservation(id, windowId = 2)
            } else {
                navigatorObservation(id)
            }
        }).run()
        assertTrue(output.finalAnswer, output.success)
        assertEquals(4, server.requestCount)
    }

    @Test fun `a prose reply is corrected and a valid evidence based completion succeeds`() = runTest {
        enqueueContent("I can see Wi-Fi.")
        enqueueCalls(complete(2))
        val output = session().run()
        assertTrue(output.finalAnswer, output.success)
        val initial = server.takeRequest().body.readUtf8()
        val retry = server.takeRequest().body.readUtf8()
        assertFalse(initial.contains("Correction:"))
        assertTrue(retry.contains("Correction: the previous navigator response was rejected"))
        assertTrue(retry.contains("exactly one tool call and no prose"))
        assertTrue(retry.contains("observation_id=2"))
        assertTrue(retry.contains("evidence_index"))
    }

    @Test fun `repeated prose exhausts the contract budget with a clear error`() = runTest {
        repeat(3) { enqueueContent("I can see Wi-Fi.") }
        val output = session().run()
        assertFalse(output.success)
        assertTrue(
            output.finalAnswer,
            output.finalAnswer.contains(
                "Invalid navigator response: Return exactly one tool call, including when completing."
            )
        )
        assertEquals(3, server.requestCount)
    }

    @Test fun `narration alongside one tool call is dispatched`() = runTest {
        enqueueNarrated("Opening Wi-Fi now.", "tap_index" to """{"index":1}""")
        var dispatched = ""
        val output = session(steps = 1, execute = { name, _, _ ->
            dispatched = name
            ToolResult.ok("Gesture completed")
        }).run()
        assertEquals("tap_index", dispatched)
        assertEquals(1, server.requestCount)
        assertFalse(output.finalAnswer.contains("Invalid navigator response"))
    }

    @Test fun `narration does not relax the single call contract`() = runTest {
        enqueueNarrated("Tapping Wi-Fi and finishing.", "tap_index" to """{"index":1}""", complete(1))
        enqueueCalls(complete(2))
        val output = session().run() // The fixture fails if the action is dispatched.
        assertTrue(output.finalAnswer, output.success)
        assertTrue(output.steps.isEmpty())
        server.takeRequest()
        val retry = server.takeRequest().body.readUtf8()
        assertTrue(retry.contains("Correction: the previous navigator response was rejected"))
    }

    @Test fun `narration does not bypass completion evidence checks`() = runTest {
        val unverifiable =
            "ask_final_answer" to """{"status":"success","answer":"Wi-Fi is on","observation_id":1,"evidence_index":9}"""
        enqueueNarrated("Wi-Fi is on.", unverifiable)
        enqueueNarrated("Wi-Fi is on.", complete(2))
        val output = session().run()
        assertTrue(output.finalAnswer, output.success)
        server.takeRequest()
        assertTrue(server.takeRequest().body.readUtf8().contains("Success requires a labeled evidence_index"))
    }

    @Test fun `mixed action and completion are discarded before a corrected completion`() = runTest {
        enqueueCalls("tap_index" to """{"index":1}""", complete(1))
        enqueueCalls(complete(2))
        val output = session().run() // The fixture fails if any action is dispatched.
        assertTrue(output.finalAnswer, output.success)
        assertTrue(output.steps.isEmpty())
        server.takeRequest()
        assertTrue(server.takeRequest().body.readUtf8().contains("Do not combine actions with completion."))
    }

    @Test fun `failed read invalidates observation and blocks the previous index`() = runTest {
        var reads = 0
        enqueueCalls("tap_index" to """{"index":1}""")
        val output = session(read = { id -> if (++reads <= 2) navigatorObservation(id) else null }).run()
        assertFalse(output.success)
        assertEquals(1, server.requestCount)
        assertTrue(output.steps.isEmpty())
    }

    @Test fun `window change while deciding rejects the action and uses fresh completion evidence`() = runTest {
        var reads = 0
        enqueueCalls("tap_index" to """{"index":1}""")
        enqueueCalls(complete(2))
        val output = session(read = { id ->
            if (++reads <= 2) navigatorObservation(id) else navigatorObservation(id, pkg = "new.app", windowId = 2)
        }).run()
        assertTrue(output.finalAnswer, output.success)
        assertTrue(output.finalAnswer.contains("new.app"))
        assertTrue(output.steps.isEmpty())
    }

    @Test fun `permission grant keeps earlier progress and resumes with a new observation`() = runTest {
        var label = "Open"
        var applied = 0
        var grantCount = 0
        enqueueCalls("tap_index" to """{"index":1}""")
        enqueueCalls("open_setting" to """{"setting":"wifi"}""")
        enqueueCalls(complete(3))
        val output = session(
            read = { navigatorObservation(it, label = label) },
            grant = {
                assertEquals(ToolResult.WRITE_SETTINGS, it)
                grantCount++
                true
            },
            execute = { name, _, _ ->
                if (name == "tap_index") {
                    applied++
                    label = "Wi-Fi"
                    ToolResult.ok("Opened panel")
                } else {
                    ToolResult.permissionNeeded(ToolResult.WRITE_SETTINGS, "Grant required")
                }
            }
        ).run()
        assertTrue(output.finalAnswer, output.success)
        assertEquals(1, grantCount)
        assertEquals(1, applied)
        assertEquals(2, output.steps.size)
        server.takeRequest()
        server.takeRequest()
        assertTrue(server.takeRequest().body.readUtf8().contains("Opened panel"))
    }

    @Test fun `unchanged repeated action stops without replay`() = runTest {
        repeat(4) { enqueueCalls("tap_index" to """{"index":1}""") }
        var calls = 0
        val output = session(execute = { _, _, _ ->
            calls++
            ToolResult.ok("Gesture completed")
        }).run()
        assertEquals(1, calls)
        assertEquals(NavigationOutcome.PARTIAL, output.outcome)
        assertTrue(output.finalAnswer.contains("Repeated action"))
        assertTrue(output.finalAnswer.contains("may already have taken effect"))
    }

    @Test fun `step limit includes fresh post-action state`() = runTest {
        var label = "Before"
        enqueueCalls("tap_index" to """{"index":1}""")
        val output = session(steps = 1, read = { navigatorObservation(it, label = label) }, execute = { _, _, _ ->
            label = "After"
            ToolResult.ok("Gesture completed")
        }).run()
        assertEquals(NavigationOutcome.PARTIAL, output.outcome)
        assertTrue(output.finalAnswer.contains("step limit"))
        assertTrue(output.finalAnswer.contains("After"))
    }

    @Test fun `failed launch cannot be reported as a verified completion`() = runTest {
        enqueueCalls("open_app" to """{"package_name":"missing.app"}""")
        enqueueCalls(complete(2))
        val output = session(steps = 2, execute = { _, _, _ ->
            ToolResult.error("No launchable app").copy(appLaunchFailed = true)
        }).run()
        assertFalse(output.success)
        assertTrue(output.finalAnswer.contains("No launchable app"))
    }

    @Test fun `executor refuses general sub-agent actions in navigator mode`() = runTest {
        val result = ToolExecutor(
            context
        ).execute("send_sms", JsonObject(emptyMap()), isSubAgent = true, navigator = true)
        assertFalse(result.success)
        assertTrue(result.message.contains("not a navigator action"))
    }

    @Test fun `model error and secured capture stop explicitly`() = runTest {
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":{"message":"invalid model"}}"""))
        assertTrue(session().run().finalAnswer.contains("model request failed"))
        val secured = session(
            capture = { _, failure ->
                failure(
                    android.accessibilityservice.AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW
                )
                null
            }
        ).run()
        assertEquals(NavigationOutcome.BLOCKED, secured.outcome)
        assertTrue(secured.finalAnswer.contains("secure screen"))
        assertEquals(1, server.requestCount)
    }

    @Test fun `a service disconnect after an action reports possible progress and preserves the grant marker`() = runTest {
        var state = AccessibilityState.AVAILABLE
        enqueueCalls("tap_index" to """{"index":1}""")
        val result = session(state = { state }, execute = { _, _, _ ->
            state = AccessibilityState.ENABLED_BUT_NOT_BOUND
            ToolResult.ok("Gesture completed")
        }).run()
        assertEquals(NavigationOutcome.BLOCKED, result.outcome)
        assertEquals(ToolResult.ACCESSIBILITY_ACCESS, result.needsPermission)
        assertTrue(result.finalAnswer.contains("may already have taken effect"))
        assertEquals(1, server.requestCount)
    }

    @Test fun `a failed launch request reports that the expected app never appeared`() = runTest {
        enqueueCalls("open_app" to """{"package_name":"other.app"}""")
        val result = session(steps = 1, execute = { _, _, _ ->
            ToolResult.ok("Launch requested").copy(launchedPackage = "other.app")
        }).run()
        assertFalse(result.success)
        assertTrue(result.finalAnswer.contains("other.app never became the active screen"))
    }

    @Test fun `a model reporting no matching action does not succeed`() = runTest {
        enqueueCalls(
            "ask_final_answer" to """{"status":"no_match","answer":"No matching control","observation_id":1}"""
        )
        val result = session().run()
        assertEquals(NavigationOutcome.FAILED, result.outcome)
        assertTrue(result.finalAnswer.contains("No matching control"))
    }

    @Test fun `Android permission prompt waits for the user without capturing or dispatching`() = runTest {
        val permissionApp = "com.android.permissioncontroller"
        val output = session(
            read = {
                navigatorObservation(
                    it,
                    pkg = permissionApp,
                    label = "Allow",
                    resourceId = "$permissionApp:id/permission_allow_button"
                )
            },
            capture = { _, _ -> error("The permission prompt should not be captured.") }
        ).run()
        assertEquals(NavigationOutcome.BLOCKED, output.outcome)
        assertTrue(output.keepScreenVisible)
        assertEquals(0, server.requestCount)
    }

    @Test fun `debug dumps are disabled by default and retention keeps the newest frame`() {
        assertFalse(Settings().saveNavigationDebugFrames)
        val directory = temporary.newFolder()
        repeat(12) { ScreenPerception.writeNavigationDebugFrame(directory, byteArrayOf(it.toByte())) }
        val frames = directory.listFiles().orEmpty()
        assertEquals(8, frames.size)
        assertTrue(frames.any { it.readBytes().contentEquals(byteArrayOf(11)) })
    }

    @Test fun `cancellation propagates instead of becoming successful completion`() = runTest {
        enqueueCalls("tap_index" to """{"index":1}""")
        val failure = runCatching {
            session(execute = { _, _, _ -> throw CancellationException("cancelled") }).run()
        }.exceptionOrNull()
        assertTrue(failure is CancellationException)
    }

    @Test fun `screenshot-only screen blocks coordinate mutation before dispatch`() = runTest {
        enqueueCalls("tap" to """{"x":500,"y":500}""")
        var dispatched = false
        val emptyScreen = ScreenPerception.Observation(
            id = 1L,
            window = ScreenPerception.WindowIdentity(1, 1, "canvas.app", 1080, 2340),
            elements = emptyList()
        )
        val output = session(
            read = { emptyScreen.copyId(it) },
            capture = { _, _ -> ScreenPerception.CompressedScreenshot("AAAA", 1080, 2340, "jpeg", 4L) },
            execute = { _, _, _ ->
                dispatched = true
                ToolResult.ok("should not run")
            }
        ).run()
        assertFalse("coordinate mutation must not dispatch on screenshot-only screen", dispatched)
        assertEquals(NavigationOutcome.BLOCKED, output.outcome)
        assertTrue(output.finalAnswer.contains("Screenshot-only navigation is unsupported"))
        assertFalse(output.finalAnswer.contains("may already have taken effect"))
    }

    @Test fun `screenshot-only screen allows sleep and succeeds once elements appear`() = runTest {
        enqueueCalls("sleep" to """{"duration_seconds":1}""")
        enqueueCalls(complete(2))
        val output = session(
            read = { id ->
                if (id >= 2L) {
                    navigatorObservation(id, label = "Wi-Fi on")
                } else {
                    ScreenPerception.Observation(
                        id = id,
                        window = ScreenPerception.WindowIdentity(1, 1, "loading.app", 1080, 2340),
                        elements = emptyList()
                    )
                }
            },
            capture = { _, _ -> ScreenPerception.CompressedScreenshot("AAAA", 1080, 2340, "jpeg", 4L) }
        ).run()
        assertTrue(output.finalAnswer, output.success)
        assertTrue(output.finalAnswer.contains("Wi-Fi on"))
        assertEquals(1, output.steps.size)
        val firstPrompt = server.takeRequest().body.readUtf8()
        assertTrue(firstPrompt.contains("no accessibility elements (screenshot-only)"))
    }

    @Test fun `screenshot-only screen rejects success completion with clear hint and accepts blocked`() = runTest {
        enqueueCalls(
            "ask_final_answer" to """{"status":"success","answer":"Looks done","observation_id":1}"""
        )
        enqueueCalls(
            "ask_final_answer" to """{"status":"blocked","answer":"Canvas has no labels","observation_id":2}"""
        )
        val output = session(
            read = { id ->
                ScreenPerception.Observation(
                    id = id,
                    window = ScreenPerception.WindowIdentity(1, 1, "canvas.app", 1080, 2340),
                    elements = emptyList()
                )
            },
            capture = { _, _ -> ScreenPerception.CompressedScreenshot("AAAA", 1080, 2340, "jpeg", 4L) }
        ).run()
        assertEquals(NavigationOutcome.BLOCKED, output.outcome)
        assertTrue(output.finalAnswer.contains("Canvas has no labels"))
        server.takeRequest()
        val retry = server.takeRequest().body.readUtf8()
        assertTrue(retry.contains("screenshot-only screen exposes no accessibility elements"))
    }

    private fun ScreenPerception.Observation.copyId(newId: Long) =
        ScreenPerception.Observation(newId, window, elements)

    private fun session(
        steps: Int = 5,
        state: () -> AccessibilityState = { AccessibilityState.AVAILABLE },
        read: (Long) -> ScreenPerception.Observation? = { navigatorObservation(it) },
        grant: (suspend (String) -> Boolean)? = null,
        execute: suspend (String, JsonObject, ScreenPerception.Observation) -> ToolResult =
            { name, _, _ -> error("Unexpected dispatch: $name") },
        capture: suspend (
            ScreenPerception.Observation,
            (Int) -> Unit
        ) -> ScreenPerception.CompressedScreenshot? = { _, _ -> null }
    ) = AppNavigatorSession(
        context, ToolExecutor(context),
        Settings(
            provider = LlmProvider.OPENAI_COMPATIBLE,
            apiKey = "test-key",
            baseUrl = server.url("/").toString(),
            model = "gpt-4o",
            maxNavigationToolCalls = steps
        ),
        "Open Wi-Fi",
        accessibilityState = state, readScreen = read, onPermission = grant, executeAction = execute, capture = capture
    )

    private fun complete(id: Int) =
        "ask_final_answer" to """{"status":"success","answer":"Wi-Fi shown","observation_id":$id,"evidence_index":1}"""

    private fun enqueueContent(text: String) = enqueue(buildJsonObject { put("content", text) })

    private fun enqueueCalls(vararg calls: Pair<String, String>) = enqueue(
        buildJsonObject {
            putJsonArray("tool_calls") { addCalls(calls) }
        }
    )

    private fun enqueueNarrated(content: String, vararg calls: Pair<String, String>) = enqueue(
        buildJsonObject {
            put("content", content)
            putJsonArray("tool_calls") { addCalls(calls) }
        }
    )

    private fun kotlinx.serialization.json.JsonArrayBuilder.addCalls(
        calls: Array<out Pair<String, String>>
    ) {
        calls.forEachIndexed { index, (name, args) ->
            add(
                buildJsonObject {
                    put("id", "call_$index")
                    put("type", "function")
                    putJsonObject("function") {
                        put("name", name)
                        put("arguments", args)
                    }
                }
            )
        }
    }

    private fun enqueue(message: JsonObject) {
        val payload = buildJsonObject {
            put(
                "choices",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put(
                                "message",
                                buildJsonObject {
                                    put("role", "assistant")
                                    message.forEach { (k, v) -> put(k, v) }
                                }
                            )
                        }
                    )
                }
            )
        }
        server.enqueue(MockResponse().setBody(payload.toString()))
    }
}
