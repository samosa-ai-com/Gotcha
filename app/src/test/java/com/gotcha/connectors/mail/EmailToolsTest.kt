package com.gotcha.connectors.mail

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.gotcha.i18n.stringLookup
import com.gotcha.tools.ToolResult
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

private class FakeBackend(override val idPrefix: String) : MailBackend {
    var lastListQuery: String? = null
    var lastUnreadOnly: Boolean = false
    var lastMax: Int = -1
    var sentMessage: OutgoingEmail? = null
    val markedRead = mutableMapOf<String, Boolean>()
    var listResult: List<EmailSummary> = emptyList()
    var readResult: EmailFull? = null

    override suspend fun list(query: String?, unreadOnly: Boolean, max: Int): List<EmailSummary> {
        lastListQuery = query
        lastUnreadOnly = unreadOnly
        lastMax = max
        return listResult
    }

    override suspend fun read(id: String): EmailFull = readResult ?: error("no read result set")

    override suspend fun send(message: OutgoingEmail): String {
        sentMessage = message
        return "sent to ${message.to.joinToString()}"
    }

    override suspend fun markRead(id: String, read: Boolean) {
        markedRead[id] = read
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class EmailToolsTest {

    private fun buildArgs(block: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit): JsonObject =
        buildJsonObject(block)

    @Test
    fun `list_emails prefers gmail backend over imap`() = runTest {
        val gmail = FakeBackend("gmail").apply {
            listResult = listOf(EmailSummary("gmail:1", "a@b.com", "Hi", "2024-01-01", true, "snip"))
        }
        val imap = FakeBackend("imap")
        val tools = EmailTools(
            gmailBackend = { gmail },
            microsoftBackend = { null },
            imapBackend = { imap },
            composeLauncher = { _, _, _ -> ToolResult.ok("composed") }
        )
        val result = tools.execute("list_emails", buildArgs {})
        assertTrue(result.success)
        assertTrue(result.message.contains("gmail:1"))
        assertEquals(-1, imap.lastMax) // imap never called
    }

    @Test
    fun `list_emails falls back to imap when gmail not connected`() = runTest {
        val imap = FakeBackend("imap").apply {
            listResult = listOf(EmailSummary("imap:INBOX:5", "c@d.com", "Yo", "2024-01-02", false, "snip2"))
        }
        val tools = EmailTools(
            gmailBackend = { null },
            microsoftBackend = { null },
            imapBackend = { imap },
            composeLauncher = { _, _, _ -> ToolResult.ok("composed") }
        )
        val result = tools.execute("list_emails", buildArgs { put("max", 5) })
        assertTrue(result.success)
        assertTrue(result.message.contains("imap:INBOX:5"))
        assertEquals(5, imap.lastMax)
    }

    @Test
    fun `list_emails with no backend steers to settings`() = runTest {
        val tools = EmailTools(
            gmailBackend = { null },
            microsoftBackend = { null },
            imapBackend = { null },
            composeLauncher = { _, _, _ -> ToolResult.ok("composed") }
        )
        val result = tools.execute("list_emails", buildArgs {})
        assertTrue(!result.success)
        assertTrue(result.message.contains("Settings"))
        assertTrue(result.message.contains("compose_email"))
    }

    @Test
    fun `list_emails prefers microsoft over imap when gmail absent`() = runTest {
        val microsoft = FakeBackend("ms").apply {
            listResult = listOf(EmailSummary("ms:AAA", "e@f.com", "Hey", "2024-02-01", true, "snip3"))
        }
        val imap = FakeBackend("imap")
        val tools = EmailTools(
            gmailBackend = { null },
            microsoftBackend = { microsoft },
            imapBackend = { imap },
            composeLauncher = { _, _, _ -> ToolResult.ok("composed") }
        )
        val result = tools.execute("list_emails", buildArgs {})
        assertTrue(result.success)
        assertTrue(result.message.contains("ms:AAA"))
        assertEquals(-1, imap.lastMax) // imap never called
    }

    @Test
    fun `gmail still outranks microsoft`() = runTest {
        val gmail = FakeBackend("gmail").apply {
            listResult = listOf(EmailSummary("gmail:9", "a@b.com", "G", "2024-01-01", false, "s"))
        }
        val microsoft = FakeBackend("ms")
        val tools = EmailTools(
            gmailBackend = { gmail },
            microsoftBackend = { microsoft },
            imapBackend = { null },
            composeLauncher = { _, _, _ -> ToolResult.ok("composed") }
        )
        val result = tools.execute("list_emails", buildArgs {})
        assertTrue(result.message.contains("gmail:9"))
        assertEquals(-1, microsoft.lastMax)
    }

    @Test
    fun `read_email routes ms ids to the microsoft backend`() = runTest {
        val microsoft = FakeBackend("ms").apply {
            readResult = EmailFull("ms:AAA", "e@f.com", "me@x.com", "", "S", "2024-02-01", "Graph body")
        }
        val gmail = FakeBackend("gmail")
        val tools = EmailTools(
            gmailBackend = { gmail },
            microsoftBackend = { microsoft },
            imapBackend = { null },
            composeLauncher = { _, _, _ -> ToolResult.ok("composed") }
        )
        val result = tools.execute("read_email", buildArgs { put("id", "ms:AAA") })
        assertTrue(result.success)
        assertTrue(result.message.contains("Graph body"))
    }

    @Test
    fun `mark_email_read routes ms ids to the microsoft backend`() = runTest {
        val microsoft = FakeBackend("ms")
        val tools = EmailTools(
            gmailBackend = { FakeBackend("gmail") },
            microsoftBackend = { microsoft },
            imapBackend = { null },
            composeLauncher = { _, _, _ -> ToolResult.ok("composed") }
        )
        val result = tools.execute("mark_email_read", buildArgs { put("id", "ms:AAA") })
        assertTrue(result.success)
        assertEquals(true, microsoft.markedRead["ms:AAA"])
    }

    @Test
    fun `read_email routes by id prefix`() = runTest {
        val gmail = FakeBackend("gmail").apply {
            readResult = EmailFull("gmail:1", "a@b.com", "me@x.com", "", "Subj", "2024-01-01", "Body text")
        }
        val imap = FakeBackend("imap")
        val tools = EmailTools(
            gmailBackend = { gmail },
            microsoftBackend = { null },
            imapBackend = { imap },
            composeLauncher = { _, _, _ -> ToolResult.ok("composed") }
        )
        val result = tools.execute("read_email", buildArgs { put("id", "gmail:1") })
        assertTrue(result.success)
        assertTrue(result.message.contains("Body text"))
    }

    @Test
    fun `read_email with disconnected backend for id prefix errors`() = runTest {
        val tools = EmailTools(
            gmailBackend = { null },
            microsoftBackend = { null },
            imapBackend = { null },
            composeLauncher = { _, _, _ -> ToolResult.ok("composed") }
        )
        val result = tools.execute("read_email", buildArgs { put("id", "gmail:1") })
        assertTrue(!result.success)
    }

    @Test
    fun `send_email returns confirm payload without sending`() = runTest {
        val gmail = FakeBackend("gmail")
        val tools = EmailTools(
            gmailBackend = { gmail },
            microsoftBackend = { null },
            imapBackend = { null },
            composeLauncher = { _, _, _ -> ToolResult.ok("composed") }
        )
        val args = buildArgs {
            putJsonArray("to") { add("x@y.com") }
            put("subject", "Subj")
            put("body", "Body")
        }
        val result = tools.execute("send_email", args)
        assertTrue(result.success)
        assertTrue(result.message.startsWith(EmailTools.CONFIRM_SEND_PREFIX))
        assertEquals(null, gmail.sentMessage) // not sent yet
    }

    @Test
    fun `executeSendConfirmed sends via primary backend`() = runTest {
        val gmail = FakeBackend("gmail")
        val tools = EmailTools(
            gmailBackend = { gmail },
            microsoftBackend = { null },
            imapBackend = { null },
            composeLauncher = { _, _, _ -> ToolResult.ok("composed") }
        )
        val args = buildArgs {
            putJsonArray("to") { add("x@y.com") }
            put("subject", "Subj")
            put("body", "Body")
        }
        val confirm = tools.execute("send_email", args)
        val payload = confirm.message.removePrefix(EmailTools.CONFIRM_SEND_PREFIX)
        val result = tools.executeSendConfirmed(payload)
        assertTrue(result.success)
        assertEquals("x@y.com", gmail.sentMessage?.to?.first())
    }

    /** The CONFIRM payload send_email returns for [args]. */
    private suspend fun EmailTools.pendingSend(args: JsonObject): String =
        execute("send_email", args).message.removePrefix(EmailTools.CONFIRM_SEND_PREFIX)

    private fun gmailTools(backend: FakeBackend = FakeBackend("gmail")) = EmailTools(
        gmailBackend = { backend },
        microsoftBackend = { null },
        imapBackend = { null },
        composeLauncher = { _, _, _ -> ToolResult.ok("composed") }
    )

    private val strings = ApplicationProvider.getApplicationContext<Context>().stringLookup()

    @Test
    fun `the send question names every recipient before the text`() = runTest {
        val gmail = FakeBackend("gmail")
        val tools = gmailTools(gmail)
        val payload = tools.pendingSend(
            buildArgs {
                putJsonArray("to") {
                    add("to1@example.com")
                    add("to2@example.com")
                }
                putJsonArray("cc") { add("cc@example.com") }
                putJsonArray("bcc") {
                    add("bcc1@example.com")
                    add("bcc2@example.com")
                }
                put("subject", "Lunch")
                put("body", "See you at noon.")
            }
        )

        assertEquals(
            """
            Send an email

            To: to1@example.com, to2@example.com
            Cc: cc@example.com
            Bcc (hidden from the others): bcc1@example.com, bcc2@example.com
            Subject: Lunch

            See you at noon.
            """.trimIndent(),
            tools.describeSend(payload, strings)
        )
        // What was shown is what goes out.
        tools.executeSendConfirmed(payload)
        assertEquals(listOf("bcc1@example.com", "bcc2@example.com"), gmail.sentMessage?.bcc)
    }

    @Test
    fun `the send question shows a bcc given as one string`() = runTest {
        val tools = gmailTools()
        val payload = tools.pendingSend(
            buildArgs {
                put("to", "to@example.com")
                put("bcc", "a@example.com, b@example.com")
                put("subject", "S")
                put("body", "B")
            }
        )
        assertTrue(tools.describeSend(payload, strings)!!.contains("others): a@example.com, b@example.com\n"))
    }

    @Test
    fun `the send question leaves out cc and bcc when there are none`() = runTest {
        val tools = gmailTools()
        val payload = tools.pendingSend(
            buildArgs {
                put("to", "to@example.com")
                put("subject", "S")
                put("body", "B")
            }
        )
        assertFalse(tools.describeSend(payload, strings)!!.contains("cc", ignoreCase = true))
    }

    @Test
    fun `the send question shows a long body to the last line`() = runTest {
        val body = (1..200).joinToString("\n") { "Line $it of the message." } + "\n\n\n\nThe very end."
        val tools = gmailTools()
        val payload = tools.pendingSend(
            buildArgs {
                put("to", "to@example.com")
                put("bcc", "bcc@example.com")
                put("subject", "Long")
                put("body", body)
            }
        )
        val question = tools.describeSend(payload, strings)!!
        assertTrue("the body must be whole, with its line breaks", question.endsWith("\n\n$body"))
        assertTrue(question.indexOf("bcc@example.com") < question.indexOf("Line 1 "))
    }

    @Test
    fun `the send question writes out characters an address could hide behind`() = runTest {
        val tools = gmailTools()
        val payload = tools.pendingSend(
            buildArgs {
                putJsonArray("to") { add("to@example.com\n\nBcc: x@example.com") }
                putJsonArray("bcc") { add("\u202Emoc.elpmaxe@a\uDB40\uDC41") }
                put("subject", "One\nBcc: nobody")
                put("body", "B")
            }
        )
        val lines = tools.describeSend(payload, strings)!!.lines()
        assertEquals("To: to@example.com[U+000A][U+000A]Bcc: x@example.com", lines[2])
        assertEquals("Bcc (hidden from the others): [U+202E]moc.elpmaxe@a[U+E0041]", lines[3])
        assertEquals("Subject: One Bcc: nobody", lines[4])
    }

    @Test
    fun `a send that cannot be read has no question and is not sent`() = runTest {
        val gmail = FakeBackend("gmail")
        val tools = gmailTools(gmail)
        assertNull(tools.describeSend("not base64!", strings))
        assertFalse(tools.executeSendConfirmed("not base64!").success)
        assertNull(gmail.sentMessage)
    }

    @Test
    fun `mark_email_read routes to correct backend by prefix`() = runTest {
        val imap = FakeBackend("imap")
        val tools = EmailTools(
            gmailBackend = { null },
            microsoftBackend = { null },
            imapBackend = { imap },
            composeLauncher = { _, _, _ -> ToolResult.ok("composed") }
        )
        val result = tools.execute(
            "mark_email_read",
            buildArgs {
                put("id", "imap:INBOX:9")
                put("read", false)
            }
        )
        assertTrue(result.success)
        assertEquals(false, imap.markedRead["imap:INBOX:9"])
    }

    @Test
    fun `compose_email delegates to compose launcher`() = runTest {
        var capturedTo: String? = null
        val tools = EmailTools(
            gmailBackend = { null },
            microsoftBackend = { null },
            imapBackend = { null },
            composeLauncher = { to, _, _ ->
                capturedTo = to
                ToolResult.ok("opened")
            }
        )
        val result = tools.execute("compose_email", buildArgs { put("to", "z@z.com") })
        assertTrue(result.success)
        assertEquals("z@z.com", capturedTo)
    }
}
