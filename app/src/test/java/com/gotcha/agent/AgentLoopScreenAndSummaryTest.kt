package com.gotcha.agent

import com.gotcha.data.ChatHistoryRepository
import com.gotcha.llm.visionUserMessage
import com.gotcha.testsupport.ShadowExternalStorageManager
import com.gotcha.tools.AgentMode
import com.gotcha.tools.ScreenPerception
import com.gotcha.tools.ToolResult
import com.gotcha.tools.navigatorObservation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Run summaries, screen-read observation retries, MediaProjection consent, and
 * runtime/special-access permission loops split out of [AgentLoopTest].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [ShadowExternalStorageManager::class])
class AgentLoopScreenAndSummaryTest : AgentLoopTestBase() {

    // ---- run summaries (the marketing-poster raw material) ----

    @Test
    fun `a successful run emits a run summary with the tool record`() = runTest {
        val target = File(workDir, "summarized.txt")
        enqueueToolCall("write_file", """{"path":"${target.absolutePath}","content":"hello"}""")
        enqueueTextReply("Done.")

        engine.run(AgentMode.OPERATOR)

        assertEquals("exactly one summary for one run", 1, events.runSummaries.size)
        val summary = events.runSummaries.single()
        assertTrue(summary.succeeded)
        assertEquals(AgentMode.OPERATOR.name, summary.agentMode)
        assertEquals("gpt-4o", summary.model)
        assertEquals("Done.", summary.finalReply)
        assertTrue(
            "the executed tool must appear in the summary: ${summary.toolCalls}",
            summary.toolCalls.any { it.name == "write_file" && it.success }
        )
        assertTrue("the run must have a duration", summary.endedAt >= summary.startedAt)
    }

    @Test
    fun `the run summary records the user prompt and failed tools`() = runTest {
        // The engine's history has the user message appended by the host before
        // run() is called (mirrors ChatViewModel.sendMessage). Pin the title so
        // saveCurrentSession's generateTitleIfNeeded skips its extra LLM call.
        engine.restoreTitle("Wifi fix chat")
        engine.history += com.gotcha.llm.ChatMessage(
            role = "user",
            content = kotlinx.serialization.json.JsonPrimitive("Fix my wifi please")
        )
        enqueueToolCall("toggle_wifi", """{}""")
        enqueueTextReply("Could not toggle Wi-Fi directly; opened settings instead.")

        engine.run(AgentMode.OPERATOR)

        val summary = events.runSummaries.single()
        assertEquals("Fix my wifi please", summary.userPrompt)
        assertTrue(
            "the failed tool must be recorded as failed: ${summary.toolCalls}",
            summary.toolCalls.any { it.name == "toggle_wifi" && !it.success }
        )
    }

    @Test
    fun `a failed run emits a summary marked not succeeded`() = runTest {
        server.enqueue(MockResponse().setResponseCode(500).setBody("boom"))

        engine.run(AgentMode.OPERATOR)

        assertEquals(1, events.runSummaries.size)
        assertFalse(events.runSummaries.single().succeeded)
    }

    /**
     * Saving the chat at the end of a run asks the same server for a title, and the
     * run is not marked finished until that returns. After the model request has
     * just failed (a timeout, #104), asking again would hold the chat on "Thinking…"
     * for a second full timeout; the title waits for a run that reaches the model.
     */
    // runBlocking, not runTest: the title request's own timeout would expire at
    // once in runTest's virtual time while the request waits on real network I/O.
    @Test
    fun `no title is requested after the model request failed, and the next good run makes one`() = runBlocking {
        addUserMessage("Fix my wifi please")
        server.enqueue(MockResponse().setResponseCode(500).setBody("boom"))

        engine.run(AgentMode.OPERATOR)
        engine.saveCurrentSession()

        assertEquals("only the failed model request, no title request", 1, server.requestCount)
        assertEquals(null, engine.generatedTitle)

        enqueueToolCall("finish_task", """{"summary":"Done."}""")
        enqueueTextReply("Wifi fix")

        engine.run(AgentMode.OPERATOR)

        assertEquals("Wifi fix", engine.generatedTitle)
    }

    /**
     * An image sent with no text reaches the model as a single space (#95), so
     * there is nothing to title yet: no title request, a name that isn't blank,
     * and the first message with words in it titles the chat.
     */
    @Test
    fun `a chat that opened with an image alone is titled by its first words`() = runBlocking {
        engine.history += visionUserMessage("", "QUJD", "jpeg")
        enqueueToolCall("finish_task", """{"summary":"A red box."}""")

        engine.run(AgentMode.OPERATOR)
        engine.saveCurrentSession()

        assertEquals("only the model request, no title request", 1, server.requestCount)
        assertEquals(ChatTitle.IMAGE_CHAT, engine.currentTitle())

        addUserMessage("What colour is the box?")
        enqueueToolCall("finish_task", """{"summary":"Red."}""")
        enqueueTextReply("Box colour question")

        engine.run(AgentMode.OPERATOR)

        assertEquals("Box colour question", engine.generatedTitle)
    }

    @Test
    fun `finish_task emits a succeeded run summary`() = runTest {
        enqueueToolCall("finish_task", """{"summary":"All done."}""")

        engine.run(AgentMode.OPERATOR)

        val summary = events.runSummaries.single()
        assertTrue(summary.succeeded)
        assertEquals("All done.", summary.finalReply)
    }

    @Test
    fun `run summaries persist into the saved session`() = runTest {
        enqueueToolCall("finish_task", """{"summary":"Persisted."}""")

        engine.run(AgentMode.OPERATOR)
        engine.saveCurrentSession()

        val saved = ChatHistoryRepository(context, "agent-loop-test-chats").loadSession("agent-loop-test")
        assertTrue(saved != null)
        assertTrue("the summary must survive save/reload: ${saved!!.runSummaries}", saved.runSummaries.isNotEmpty())
    }

    // ---- screen-read chrome events ----

    /**
     * The accessibility service is final with a private `instance` setter, so a
     * real `read_screen` tool round cannot run in Robolectric. These tests drive
     * the engine's injection methods directly — same code path the loop runs on
     * a successful read — and assert the chrome-hide/restore + pulse contract.
     * The screenshot capture itself fails in Robolectric, which is exactly the
     * text-read-only path that must still fire `onScreenReadDone`.
     */
    @Test
    fun `read_screen capture hides chrome then fires the pulse`() = runTest {
        engine.injectReadScreenObservation()

        assertEquals(listOf(true, false), events.screenCaptureChrome)
        assertEquals(1, events.screenReadDoneCount)
    }

    @Test
    fun `read_screen retries after a window change and attaches only the matched frame`() = runTest {
        var reads = 0
        var captures = 0
        engine.injectReadScreenObservation(
            observe = { id -> navigatorObservation(id, pkg = if (++reads == 1) "old.app" else "new.app") },
            capture = { _, _ ->
                ScreenPerception.CompressedScreenshot(
                    if (++captures == 1) "stale-frame" else "fresh-frame",
                    100,
                    100,
                    "jpeg",
                    20
                )
            }
        )

        assertEquals(2, captures)
        val message = engine.history.last().content.toString()
        assertTrue(message.contains("new.app"))
        assertTrue(message.contains("fresh-frame"))
        assertFalse(message.contains("stale-frame"))
    }

    @Test
    fun `read_screen keeps fresh text but no frame after two window changes`() = runTest {
        var window = 0
        engine.injectReadScreenObservation(
            observe = { id -> navigatorObservation(id, windowId = ++window, label = "Window $window") },
            capture = { _, _ -> ScreenPerception.CompressedScreenshot("stale-frame", 100, 100, "jpeg", 20) }
        )

        val message = engine.history.last().content.toString()
        assertTrue(message.contains("Window 4"))
        assertFalse(message.contains("stale-frame"))
    }

    @Test
    fun `compressed read with an observation still consumes the projection fallback token`() = runTest {
        val savedContext = ScreenPerception.appContext
        try {
            ScreenPerception.appContext = context
            ScreenPerception.mediaProjectionResultData = android.content.Intent()
            ScreenPerception.compressScreenshot(observation = navigatorObservation(1))
            assertEquals(null, ScreenPerception.mediaProjectionResultData)
        } finally {
            ScreenPerception.appContext = savedContext
            ScreenPerception.mediaProjectionResultData = null
        }
    }

    @Test
    fun `read_screen_raw capture hides chrome and fires the pulse even when the screenshot fails`() = runTest {
        engine.injectFullResScreenshot(
            ToolResult.ok("read_screen_raw:On-screen text\n- Test screen text")
        )

        assertEquals(listOf(true, false), events.screenCaptureChrome)
        assertEquals(1, events.screenReadDoneCount)
    }

    // ---- MediaProjection consent is requested on demand, never at launch ----

    /**
     * Consent is no longer requested in `MainActivity.onCreate`, so a failed capture
     * with no token held is the only thing that can ask for it. If this stops firing,
     * `read_screen` loses its screenshot for good on devices without accessibility.
     */
    @Test
    fun `a failed capture with no consent token asks for screenshot consent`() = runTest {
        ScreenPerception.mediaProjectionResultData = null

        engine.injectReadScreenObservation()

        assertTrue(
            "expected a consent request, got ${events.permissionRequests}",
            events.permissionRequests.contains("special:screenshot_consent")
        )
    }

    // ---- permissions, asked for when they are needed (issue #79) ----

    /**
     * The whole point of dropping the first-launch permission burst: a tool that
     * needs a runtime permission asks for it *here*, mid-turn, and the call is
     * retried the moment it is granted. Without the retry the grant lands a beat
     * too late — the model has already been told the tool failed, and the user
     * has to repeat themselves after saying yes.
     */
    @Test
    fun `a missing runtime permission is asked for mid-turn and the call retried on a grant`() = runTest {
        enqueueToolCall("get_location", "{}")
        enqueueTextReply("Here's where you are.")
        events.permissionAnswer = { permission ->
            org.robolectric.Shadows.shadowOf(
                org.robolectric.RuntimeEnvironment.getApplication()
            ).grantPermissions(permission)
            true
        }

        engine.run(AgentMode.OPERATOR)

        assertEquals(
            "the tool's own permission should have been asked for, not a Settings marker",
            listOf(android.Manifest.permission.ACCESS_FINE_LOCATION),
            events.permissionAsks
        )
        assertEquals(
            "the call should have run twice: once to discover the gap, once with the grant",
            2,
            events.activities.count { it == "Running: get_location…" }
        )
        server.takeRequest()
        val followUp = server.takeRequest().body.readUtf8()
        assertFalse(
            "the model was told about a permission that had just been granted:\n$followUp",
            followUp.contains("Location permission is not granted")
        )
    }

    /**
     * "Not now" is a real answer. The tool's own message stands, the model is
     * told, and nothing is retried behind the user's back.
     */
    @Test
    fun `declining a permission leaves the tool failure as the answer`() = runTest {
        enqueueToolCall("get_location", "{}")
        enqueueTextReply("I can't see your location.")
        events.permissionAnswer = { false }

        engine.run(AgentMode.OPERATOR)

        assertEquals(1, events.activities.count { it == "Running: get_location…" })
        server.takeRequest()
        val followUp = server.takeRequest().body.readUtf8()
        assertTrue(
            "the model should have been told the permission is missing:\n$followUp",
            followUp.contains("Location permission is not granted")
        )
    }

    /**
     * A special access has no runtime dialog — it lives on a Settings screen —
     * so it goes out as a marker and the turn continues. It must be emitted
     * exactly once: it used to be emitted twice per call, which opened the
     * system settings screen, then opened it again.
     */
    @Test
    fun `a special-access marker is emitted once and never asked as a runtime permission`() = runTest {
        // Accessibility is off in this environment, so `tap` is withheld and the
        // executor answers with the capability's marker.
        enqueueToolCall("tap", """{"x":10,"y":10}""")
        enqueueTextReply("I need accessibility access first.")

        engine.run(AgentMode.OPERATOR)

        assertEquals(
            listOf(ToolResult.ACCESSIBILITY_ACCESS),
            events.permissionRequests
        )
        assertTrue("a special access must never reach the runtime path", events.permissionAsks.isEmpty())
    }

    /**
     * From API 34 a consent token backs exactly one capture session. Holding on to a
     * spent token would keep the request above from ever firing again, so the token
     * must be dropped as it is consumed. (The capture itself cannot succeed under
     * Robolectric; only the token bookkeeping is under test.)
     */
    @Test
    fun `a consumed MediaProjection token is not reused for the next capture`() = runTest {
        val savedContext = ScreenPerception.appContext
        ScreenPerception.appContext = context
        ScreenPerception.mediaProjectionResultData = android.content.Intent()
        try {
            ScreenPerception.captureRawScreenshotBytes()

            assertEquals(null, ScreenPerception.mediaProjectionResultData)
        } finally {
            ScreenPerception.appContext = savedContext
            ScreenPerception.mediaProjectionResultData = null
        }
    }
}
