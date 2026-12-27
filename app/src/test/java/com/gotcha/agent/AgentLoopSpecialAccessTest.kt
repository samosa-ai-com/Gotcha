package com.gotcha.agent

import android.content.Context
import android.os.Environment
import androidx.test.core.app.ApplicationProvider
import com.gotcha.data.ChatHistoryRepository
import com.gotcha.data.LlmProvider
import com.gotcha.data.Settings
import com.gotcha.llm.LLMClient
import com.gotcha.testsupport.FakeAndroidKeyStore
import com.gotcha.testsupport.ShadowExternalStorageManager
import com.gotcha.tools.AgentMode
import com.gotcha.tools.FileResolver
import com.gotcha.tools.ToolResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * The special-access gate inside the agent loop: a tool that needs "All files access"
 * must block until the grant actually lands, and must not retry once the user declines.
 *
 * Split out of [AgentLoopTest] rather than piled onto it. These cases differ from the
 * rest of the loop coverage in one way that matters: they write **outside** the app
 * sandbox, because that is the only path that consults the gate at all — a `filesDir`
 * target never needs a grant, so it would silently test nothing.
 *
 * Kept as a loop-level test rather than a unit test of the gate because the property
 * being defended is about the round trip: the wait has to happen between the tool call
 * and the follow-up turn, which only the real engine can show.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [ShadowExternalStorageManager::class])
class AgentLoopSpecialAccessTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private lateinit var server: MockWebServer
    private lateinit var engine: AgentEngine
    private lateinit var events: RecordingAgentEvents
    private lateinit var workDir: File
    private lateinit var savedWorkingDir: String

    @Before
    fun setUp() {
        FakeAndroidKeyStore.setUp()
        server = MockWebServer()
        server.start()

        workDir = File(context.filesDir, "agent-loop-special-access-test").apply {
            deleteRecursively()
            mkdirs()
        }
        savedWorkingDir = FileResolver.WORKING_DIR_BASE

        events = RecordingAgentEvents()
        engine = AgentEngine(
            appContext = context,
            events = events,
            historyRepository = ChatHistoryRepository(context, "agent-loop-special-access-chats"),
            settingsProvider = {
                Settings(
                    provider = LlmProvider.OPENAI_COMPATIBLE,
                    apiKey = "test-key",
                    baseUrl = server.url("/").toString(),
                    model = "gpt-4o",
                    maxToolRounds = 4
                )
            },
            clientProvider = {
                LLMClient(apiKey = "test-key", baseUrl = server.url("/").toString())
            },
            workingDirRoot = workDir.absolutePath
        )
        engine.sessionId = "agent-loop-special-access-test"
        FileResolver.WORKING_DIR_BASE = workDir.absolutePath
    }

    @After
    fun tearDown() {
        server.shutdown()
        FileResolver.WORKING_DIR_BASE = savedWorkingDir
        workDir.deleteRecursively()
        ShadowExternalStorageManager.resetGranted()
    }

    @Test
    fun `a tool needing all-files access waits for the grant without replaying the action`() = runTest {
        // Write OUTSIDE the app sandbox, as the real chat folder is: that is the
        // case that needs "All files access". A filesDir path needs no grant, so
        // it would never exercise the gate at all.
        ShadowExternalStorageManager.granted = false
        val target = File(Environment.getExternalStorageDirectory(), "Gotcha/after-grant.txt")
        target.delete()
        enqueueToolCall("write_file", """{"path":"${target.absolutePath}","content":"granted"}""")
        enqueueTextReply("Written.") // A second model turn would allow the action to be replayed.
        FileResolver.WORKING_DIR_BASE = Environment.getExternalStorageDirectory().absolutePath

        // The user flips the switch WHILE the tool is blocked: the grant must
        // arrive during the wait, not before the run, or the tool simply never
        // asks and the test would prove nothing.
        events.specialAccessAnswer = {
            ShadowExternalStorageManager.granted = true
            true
        }

        engine.run(AgentMode.OPERATOR)

        assertEquals(
            "the run must consult the special-access gate",
            listOf(ToolResult.ALL_FILES_ACCESS),
            events.specialAccessAsks
        )
        assertEquals(listOf(ToolResult.ALL_FILES_ACCESS), events.permissionRequests)
        assertEquals(1, server.requestCount)
        assertFalse("the blocked write must not be replayed after a grant", target.exists())
        assertTrue(events.assistantReplies.last().contains("now granted"))
        assertTrue(events.assistantReplies.last().contains("Ask again"))
        target.delete()
    }

    @Test
    fun `a denied all-files access reports the failure instead of retrying`() = runTest {
        ShadowExternalStorageManager.granted = false
        val target = File(Environment.getExternalStorageDirectory(), "Gotcha/never-written.txt")
        target.delete()
        enqueueToolCall("write_file", """{"path":"${target.absolutePath}","content":"x"}""")
        repeat(3) {
            enqueueToolCall("write_file", """{"path":"${target.absolutePath}","content":"x"}""")
        }
        enqueueTextReply("I still cannot write there.")
        FileResolver.WORKING_DIR_BASE = Environment.getExternalStorageDirectory().absolutePath
        events.specialAccessAnswer = { false }

        engine.run(AgentMode.OPERATOR)

        assertEquals(listOf(ToolResult.ALL_FILES_ACCESS), events.specialAccessAsks)
        assertFalse("nothing may be written without the grant", target.exists())
        assertEquals(listOf(ToolResult.ALL_FILES_ACCESS), events.permissionRequests)
        assertEquals(1, server.requestCount)
        assertTrue(events.assistantReplies.last().contains("was not granted"))
    }

    @Test
    fun `a special access denial skips sibling actions and records their results`() = runTest {
        ShadowExternalStorageManager.granted = false
        val external = File(Environment.getExternalStorageDirectory(), "Gotcha/requested.txt")
        external.parentFile?.mkdirs()
        external.writeText("test fixture")
        val sibling = File(workDir, "must-not-run.txt")
        server.enqueue(
            MockResponse().setBody(
                """{"choices":[{"message":{"role":"assistant","tool_calls":[
                {"id":"read","type":"function","function":{"name":"read_file","arguments":
                  ${("""{"path":"${external.absolutePath}"}""").toJsonStringLiteral()}}},
                {"id":"write","type":"function","function":{"name":"write_file","arguments":
                  ${("""{"path":"${sibling.absolutePath}","content":"x"}""").toJsonStringLiteral()}}}
            ]}}]}"""
            )
        )

        engine.run(AgentMode.OPERATOR)

        assertEquals(1, server.requestCount)
        assertEquals(listOf(ToolResult.ALL_FILES_ACCESS), events.permissionRequests)
        assertFalse(sibling.exists())
        assertTrue(engine.history.single { it.toolCallId == "write" }.textContent.contains("Skipped"))
        external.delete()
    }

    @Test
    fun `cancelling the special access wait does not replay and closes tool history`() = runTest {
        ShadowExternalStorageManager.granted = false
        val target = File(Environment.getExternalStorageDirectory(), "Gotcha/cancelled-write.txt")
        enqueueToolCall("write_file", """{"path":"${target.absolutePath}","content":"x"}""")
        val waiting = CompletableDeferred<Unit>()
        events.specialAccessWait = {
            waiting.complete(Unit)
            awaitCancellation()
        }

        val run = launch { engine.run(AgentMode.OPERATOR) }
        waiting.await()
        run.cancelAndJoin()

        assertEquals(1, server.requestCount)
        assertEquals(listOf(ToolResult.ALL_FILES_ACCESS), events.permissionRequests)
        assertFalse(target.exists())
        assertTrue(events.assistantReplies.isEmpty())
        assertTrue(engine.history.last { it.role == "tool" }.textContent.contains("Cancelled"))
    }

    // ---- scripting helpers (same shape as AgentLoopTest) ----

    private fun enqueueToolCall(tool: String, argsJson: String, id: String = "call_1") {
        server.enqueue(
            MockResponse().setBody(
                """
                {"choices":[{"message":{"role":"assistant","tool_calls":[
                  {"id":"$id","type":"function",
                   "function":{"name":"$tool","arguments":${argsJson.toJsonStringLiteral()}}}
                ]}}]}
                """.trimIndent()
            )
        )
    }

    private fun enqueueTextReply(text: String) {
        server.enqueue(
            MockResponse().setBody(
                """{"choices":[{"message":{"role":"assistant","content":"$text"}}]}"""
            )
        )
    }

    private fun String.toJsonStringLiteral(): String =
        "\"" + replace("\\", "\\\\").replace("\"", "\\\"") + "\""
}
