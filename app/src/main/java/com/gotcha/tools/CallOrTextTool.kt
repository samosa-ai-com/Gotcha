package com.gotcha.tools

import android.content.Context
import com.gotcha.R
import com.gotcha.i18n.stringLookup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import java.text.DateFormat
import java.util.Base64

/**
 * `call_number` and `send_sms` never act directly: a call that connects or a text that arrives
 * can't be taken back, and the words that led to it may come from a page or message Gotcha read
 * rather than from the user. A valid request becomes a [CONFIRM_PREFIX] marker; `AgentEngine`
 * shows it to the user and comes back to [executeConfirmed] only on a yes.
 */
internal class CallOrTextTool(
    private val context: Context,
    private val phone: PhoneTool,
    private val sms: SmsTool
) {

    /**
     * The marker to ask the user with, or what already stands in the way (a wrong number, a
     * missing permission). Null when a required argument is missing.
     */
    fun request(name: String, args: JsonObject): ToolResult? {
        val number = args.text("number") ?: return null
        val problem = if (name == CALL) {
            phone.callProblem(number)
        } else {
            sms.sendProblem(number, args.text("message") ?: return null, args.text("send_at"))
        }
        return problem ?: ToolResult.ok(
            CONFIRM_PREFIX + Base64.getEncoder().encodeToString(args.toString().toByteArray())
        )
    }

    /**
     * The request as the confirmation dialog shows it. The user approves exactly this, so the
     * number is always there, also next to a saved name, and the text is not shortened; the
     * dialog scrolls. Null when it can't be read, and then there is nothing to approve.
     */
    suspend fun describe(name: String, payload: String): String? = withContext(Dispatchers.IO) {
        decode(payload)?.let { describe(name, it) }
    }

    private fun describe(name: String, args: JsonObject): String? {
        val number = args.text("number") ?: return null
        val strings = context.stringLookup()
        val shown = number.trim().replace(WHITESPACE, " ")
        val who = phone.resolveContactName(number.trim())?.let { "$shown (${it.replace(WHITESPACE, " ")})" } ?: shown
        if (name == CALL) {
            return strings(R.string.call_confirm_heading) + "\n\n" + strings(R.string.call_confirm_number, who)
        }
        val message = args.text("message") ?: return null
        val sendAt = args.text("send_at")
        val time = sendAt?.let { sms.sendTime(it) ?: return null }
        return buildList {
            add(strings(R.string.sms_confirm_heading))
            add("")
            add(strings(R.string.sms_confirm_to, who))
            time?.let {
                val format = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
                add(strings(R.string.sms_confirm_time, format.format(it)))
            }
            add("")
            add(message)
        }.joinToString("\n")
    }

    /** Does what the user approved in [describe]. */
    suspend fun executeConfirmed(name: String, payload: String): ToolResult = withContext(Dispatchers.IO) {
        val args = decode(payload)
        val number = args?.text("number")
        if (number == null) {
            ToolResult.error("The confirmed request could not be read.")
        } else if (name == CALL) {
            phone.callNumber(
                number,
                speakerphone = (args["speakerphone"] as? JsonPrimitive)?.booleanOrNull,
                simSlot = args.text("sim_slot")
            )
        } else {
            sms.sendSms(number, args.text("message").orEmpty(), args.text("send_at"))
        }
    }

    private fun decode(payload: String): JsonObject? = runCatching {
        Json.parseToJsonElement(String(Base64.getDecoder().decode(payload))) as JsonObject
    }.getOrNull()

    private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

    companion object {
        const val CONFIRM_PREFIX = "CONFIRM_CALL_OR_TEXT:"
        const val CALL = "call_number"
        const val TEXT = "send_sms"
        private val WHITESPACE = Regex("\\s+")
    }
}
