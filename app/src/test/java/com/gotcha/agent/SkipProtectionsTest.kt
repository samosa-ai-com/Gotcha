package com.gotcha.agent

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.Intent
import android.telephony.SmsManager
import androidx.test.core.app.ApplicationProvider
import com.gotcha.connectors.ConnectorRegistry
import com.gotcha.connectors.imap.ImapConnector
import com.gotcha.connectors.imap.ImapCredentials
import com.gotcha.data.ChatHistoryRepository
import com.gotcha.data.LlmProvider
import com.gotcha.data.Settings
import com.gotcha.llm.LLMClient
import com.gotcha.testsupport.FakeAndroidKeyStore
import com.gotcha.testsupport.ShadowExternalStorageManager
import com.gotcha.tools.AgentMode
import com.gotcha.tools.FileResolver
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

/**
 * Per-chat Skip Protections (issue #155): with the skip on, per-tool
 * confirmations and the foreground-control ask are pre-granted without
 * prompting; default-off behavior is unchanged (pinned by AgentLoopTest).
 * Voice calls never set the flag, so they are not covered here.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [ShadowExternalStorageManager::class])
class SkipProtectionsTest {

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

        workDir = File(context.filesDir, "skip-protections-test").apply {
            deleteRecursively()
            mkdirs()
        }
        savedWorkingDir = FileResolver.WORKING_DIR_BASE

        events = RecordingAgentEvents()
        engine = AgentEngine(
            appContext = context,
            events = events,
            historyRepository = ChatHistoryRepository(context, "skip-protections-test-chats"),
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
        engine.sessionId = "skip-protections-test"
        FileResolver.WORKING_DIR_BASE = workDir.absolutePath
    }

    @After
    fun tearDown() {
        server.shutdown()
        FileResolver.WORKING_DIR_BASE = savedWorkingDir
        workDir.deleteRecursively()
        ShadowExternalStorageManager.resetGranted()
    }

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
        kotlinx.serialization.json.Json.encodeToString(
            kotlinx.serialization.json.JsonPrimitive.serializer(),
            kotlinx.serialization.json.JsonPrimitive(this)
        )

    private fun installFakePackage(packageName: String, label: String) {
        val applicationInfo = android.content.pm.ApplicationInfo().apply {
            this.packageName = packageName
            this.name = label
            nonLocalizedLabel = label
        }
        shadowOf(context.packageManager).installPackage(
            android.content.pm.PackageInfo().apply {
                this.packageName = packageName
                this.applicationInfo = applicationInfo
            }
        )
    }

    @Test
    fun `skip on lets a destructive tool through with no prompt`() = runTest {
        engine.skipProtections = true
        installFakePackage("com.example.victim", "Victim App")
        enqueueToolCall("uninstall_app", """{"package_name":"com.example.victim"}""")
        enqueueTextReply("Done.")

        engine.run(AgentMode.OPERATOR)

        assertTrue(
            "no confirmation may be raised while skipped: ${events.confirmationRequests}",
            events.confirmationRequests.isEmpty()
        )
        assertTrue(
            "the action must run, not report a decline: ${events.uiMessages}",
            events.uiMessages.none { it.contains("declined", ignoreCase = true) }
        )
        val audit = File(context.filesDir, "action_log.txt").readText()
        assertTrue(
            "the skip must be audited as pre-approved:\n$audit",
            audit.contains("uninstall_app") && audit.contains("pre-approved")
        )
    }

    @Test
    fun `skip on still asks before an email is sent`() = runTest {
        val imap = ConnectorRegistry.byId("imap") as ImapConnector
        // Port 1 on this machine: nothing could go out even if the ask were missed.
        imap.connect(ImapCredentials("me@example.com", "pw", "127.0.0.1", 1, "127.0.0.1", 1))
        try {
            engine.skipProtections = true
            events.confirmationAnswer = false
            enqueueToolCall(
                "send_email",
                """{"to":["to@example.com"],"bcc":["bcc@example.com"],"subject":"S","body":"B"}"""
            )
            enqueueTextReply("Left it.")

            engine.run(AgentMode.OPERATOR)

            assertEquals("${events.uiMessages}", 1, events.confirmationRequests.size)
            assertTrue(events.confirmationRequests.single().contains("bcc@example.com"))
            assertTrue(
                "a refusal must stop the send: ${events.uiMessages}",
                events.uiMessages.any { it.contains("User declined to send the email") }
            )
        } finally {
            imap.disconnect()
        }
    }

    /** Runs one tool call with protections skipped and the user saying no. */
    private suspend fun runDeclined(tool: String, args: String, permission: String) {
        shadowOf(context as Application).grantPermissions(permission)
        engine.skipProtections = true
        events.confirmationAnswer = false
        enqueueToolCall(tool, args)
        enqueueTextReply("Left it.")
        engine.run(AgentMode.OPERATOR)
    }

    @Test
    fun `skip on still asks before a call, and a no stops it`() = runTest {
        runDeclined("call_number", """{"number":"+493023125017"}""", Manifest.permission.CALL_PHONE)

        assertTrue(events.confirmationRequests.single().contains("+493023125017"))
        assertNull("no call may start", shadowOf(context as Application).nextStartedActivity)
        assertTrue("${events.uiMessages}", events.uiMessages.any { it.contains("User declined to make the call") })
    }

    @Test
    fun `a call goes out once the user allows it`() = runTest {
        shadowOf(context as Application).grantPermissions(Manifest.permission.CALL_PHONE)
        enqueueToolCall("call_number", """{"number":"+493023125017"}""")
        enqueueTextReply("Calling.")

        engine.run(AgentMode.OPERATOR)

        assertEquals(1, events.confirmationRequests.size)
        val started = shadowOf(context as Application).nextStartedActivity
        assertEquals(Intent.ACTION_CALL, started.action)
        assertEquals("tel:+493023125017", started.data.toString())
    }

    @Test
    fun `skip on still asks before a text, and a no stops it`() = runTest {
        runDeclined(
            "send_sms",
            """{"number":"+4917604069017","message":"running late"}""",
            Manifest.permission.SEND_SMS
        )

        val asked = events.confirmationRequests.single()
        assertTrue(asked, asked.contains("+4917604069017") && asked.contains("running late"))
        val sms = shadowOf(context.getSystemService(SmsManager::class.java))
        assertNull("no text may go out", sms.lastSentTextMessageParams)
        assertTrue("${events.uiMessages}", events.uiMessages.any { it.contains("User declined to send the text") })
    }

    @Test
    fun `skip on skips the foreground ask`() = runTest {
        engine.skipProtections = true
        installFakePackage("com.example.chat", "Chat App")
        enqueueToolCall("open_app", """{"package_name":"com.example.chat"}""")
        enqueueTextReply("Opened.")

        engine.run(AgentMode.OPERATOR)

        assertTrue(
            "no foreground ask may be raised while skipped: ${events.foregroundControlRequests}",
            events.foregroundControlRequests.isEmpty()
        )
    }

    @Test
    fun `revoke re-arms both gates`() = runTest {
        engine.skipProtections = true
        installFakePackage("com.example.victim", "Victim App")
        installFakePackage("com.example.chat", "Chat App")
        enqueueToolCall("uninstall_app", """{"package_name":"com.example.victim"}""")
        enqueueTextReply("Done.")
        engine.run(AgentMode.OPERATOR)
        assertTrue(events.confirmationRequests.isEmpty())

        engine.revokeSkipProtections()

        enqueueToolCall("uninstall_app", """{"package_name":"com.example.victim"}""")
        enqueueTextReply("Left it.")
        engine.run(AgentMode.OPERATOR)
        assertTrue(
            "revoking must bring the confirmation back: ${events.confirmationRequests}",
            events.confirmationRequests.isNotEmpty()
        )

        enqueueToolCall("open_app", """{"package_name":"com.example.chat"}""")
        enqueueTextReply("Opened.")
        engine.run(AgentMode.OPERATOR)
        assertTrue(
            "revoking must bring the foreground ask back: ${events.foregroundControlRequests}",
            events.foregroundControlRequests.isNotEmpty()
        )
    }

    @Test
    fun `the prompt names the skip only when it is on`() {
        assertFalse(
            engine.agentInstructionText(AgentMode.OPERATOR).contains("Protections are OFF")
        )
        engine.skipProtections = true
        val prompt = engine.agentInstructionText(AgentMode.OPERATOR)
        assertTrue(prompt.contains("Protections are OFF"))
        assertTrue(prompt.contains("question tool"))
    }
}
