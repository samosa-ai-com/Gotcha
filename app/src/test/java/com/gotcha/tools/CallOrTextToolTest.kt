package com.gotcha.tools

import android.Manifest
import android.app.Application
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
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

/** What the user is shown before a call or text, and what never gets as far as asking. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CallOrTextToolTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val tool = CallOrTextTool(app, PhoneTool(app), SmsTool(app))

    @Before
    fun setUp() {
        shadowOf(app).grantPermissions(Manifest.permission.SEND_SMS, Manifest.permission.CALL_PHONE)
    }

    private fun args(vararg pairs: Pair<String, String>) =
        buildJsonObject { pairs.forEach { (key, value) -> put(key, value) } }

    private suspend fun question(name: String, vararg pairs: Pair<String, String>): String? {
        val result = tool.request(name, args(*pairs))!!
        assertTrue(result.message, result.message.startsWith(CallOrTextTool.CONFIRM_PREFIX))
        return tool.describe(name, result.message.removePrefix(CallOrTextTool.CONFIRM_PREFIX))
    }

    @Test
    fun `a call shows the number and starts nothing`() = runTest {
        val shown = question("call_number", "number" to "+49 30 23125017")

        assertEquals("Make a phone call\n\nNumber: +49 30 23125017", shown)
        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test
    fun `a text shows the recipient and the whole message`() = runTest {
        val long = "word ".repeat(400) + "the end"

        assertEquals(
            "Send a text message\n\nTo: +4917604069017\n\n$long",
            question("send_sms", "number" to "+4917604069017", "message" to long)
        )
    }

    @Test
    fun `a scheduled text shows when it goes out`() = runTest {
        val shown = question(
            "send_sms",
            "number" to "+4917604069017",
            "message" to "hi",
            "send_at" to "2099-01-15T14:30:00"
        )!!

        assertTrue(shown, shown.contains("Send at: ") && shown.contains("2099"))
    }

    @Test
    fun `a missing permission or a wrong number is reported without asking`() {
        shadowOf(app).denyPermissions(Manifest.permission.SEND_SMS)
        val noPermission = tool.request("send_sms", args("number" to "+4917604069017", "message" to "hi"))!!
        assertEquals(Manifest.permission.SEND_SMS, noPermission.needsPermission)

        assertFalse(tool.request("call_number", args("number" to "mum"))!!.success)
        assertNull(tool.request("send_sms", args("number" to "+4917604069017")))
    }

    @Test
    fun `a request that can't be read has nothing to approve`() = runTest {
        assertNull(tool.describe("send_sms", "not base64!"))
        assertFalse(tool.executeConfirmed("send_sms", "not base64!").success)
    }

    @Test
    fun `sub-agents can't call or text, because they can't ask`() {
        assertFalse(ToolRegistry.isAllowedForSubAgent("call_number"))
        assertFalse(ToolRegistry.isAllowedForSubAgent("send_sms"))
        assertTrue(ToolRegistry.isAllowedForAgent("call_number", AgentMode.OPERATOR))
    }
}
