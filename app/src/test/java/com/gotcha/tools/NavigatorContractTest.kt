package com.gotcha.tools

import com.gotcha.llm.FunctionCall
import com.gotcha.llm.ToolCall
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal fun navigatorObservation(
    id: Long,
    pkg: String = "test.app",
    windowId: Int = 1,
    label: String = "Wi-Fi",
    generation: Long = 0,
    resourceId: String? = null
) = ScreenPerception.Observation(
    id,
    ScreenPerception.WindowIdentity(1, windowId, pkg, 1080, 2340, generation),
    listOf(
        ScreenPerception.UiElement(1, "Button", label, "0, 0, 100, 100", true, false, null, true, resourceId = resourceId)
    )
)

class NavigatorContractTest {
    private val screen = navigatorObservation(4)

    @Test
    fun `observation rejects failed reads and changes of window package generation or target`() {
        assertTrue(screen.matches(navigatorObservation(5)))
        assertFalse(screen.matches(null))
        assertFalse(screen.matches(navigatorObservation(5, windowId = 2)))
        assertFalse(screen.matches(navigatorObservation(5, pkg = "other.app")))
        assertFalse(screen.matches(navigatorObservation(5, generation = 1)))
        assertFalse(screen.matches(navigatorObservation(5, label = "Delete")))
        assertNull(screen.resolve(2))
    }

    @Test
    fun `single allowed action is accepted while mixed multiple missing and unknown calls fail`() {
        val tap = call("tap_index", """{"index":1}""")
        val done =
            call(
                "ask_final_answer",
                """{"status":"success","answer":"Opened Wi-Fi","observation_id":4,"evidence_index":1}"""
            )
        assertTrue(parse(tap) is NavigatorReply.Action)
        assertTrue(parse(done) is NavigatorReply.Completion)
        assertTrue(parse(tap, done) is NavigatorReply.Invalid)
        assertTrue(parse(tap, tap) is NavigatorReply.Invalid)
        assertTrue(parse() is NavigatorReply.Invalid)
        assertTrue(parse(call("send_sms", "{}")) is NavigatorReply.Invalid)
        assertTrue(parse(call("tap_index", """{"index":"1"}""")) is NavigatorReply.Invalid)
        assertTrue(parse(call("tap_index", "not json")) is NavigatorReply.Invalid)
    }

    @Test
    fun `completion requires a valid status and current labeled evidence`() {
        val invalid = listOf(
            """{"answer":"done"}""",
            """{"status":"success","answer":" ","observation_id":4,"evidence_index":1}""",
            """{"status":"success","answer":"Done","observation_id":3,"evidence_index":1}""",
            """{"status":"success","answer":"Done","observation_id":4,"evidence_index":2}""",
            """{"status":"success","answer":true,"observation_id":4,"evidence_index":1}"""
        )
        invalid.forEach { assertTrue(it, parse(call("ask_final_answer", it)) is NavigatorReply.Invalid) }
        val blocked =
            parse(call("ask_final_answer", """{"status":"blocked","answer":"Unavailable","observation_id":4}"""))
        assertEquals("blocked", (blocked as NavigatorReply.Completion).status)
    }

    @Test
    fun `catalog exposes a schema for every allowed tool`() {
        assertEquals(ToolRegistry.navigatorTools, ToolRegistry.toolsForNavigator().map { it.function.name }.toSet())
        assertTrue(parse(call("open_setting", """{"setting":"wifi"}""")) is NavigatorReply.Action)
        assertTrue(parse(call("swipe", """{"direction":"right","index":1,"distance":50}""")) is NavigatorReply.Action)
    }

    private fun parse(vararg calls: ToolCall) = NavigatorReply.parse(calls.toList(), screen)
    private fun call(name: String, args: String) = ToolCall("call", function = FunctionCall(name, args))
}
