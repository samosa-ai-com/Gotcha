package com.gotcha.tools

import android.Manifest
import android.app.Activity
import android.app.Application
import android.app.PendingIntent
import android.os.Looper
import android.telephony.SmsManager
import androidx.test.core.app.ApplicationProvider
import com.gotcha.testsupport.ShadowSplittingSmsManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** What `send_sms` reports once the phone has answered whether the text went out. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [ShadowSplittingSmsManager::class])
class SmsToolTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val sms get() = shadowOf(app.getSystemService(SmsManager::class.java))

    @Before
    fun setUp() {
        shadowOf(app).grantPermissions(Manifest.permission.SEND_SMS)
    }

    @After
    fun tearDown() {
        ShadowSplittingSmsManager.refusal = null
    }

    /** Sends off the main thread, as the executor does, and answers each part with [answers]. */
    private fun send(message: String, vararg answers: Int): ToolResult {
        val result = CompletableFuture.supplyAsync { SmsTool(app).sendSms("+4917604069017", message) }
        val intents = waitFor {
            check(!result.isDone) { "finished before the phone answered: ${result.get().message}" }
            sentIntents()
        }
        intents.zip(answers.toList()).forEach { (intent, code) -> intent.send(code) }
        waitFor { true.takeIf { result.isDone } }
        return result.get(1, TimeUnit.SECONDS)
    }

    private fun sentIntents(): List<PendingIntent>? =
        sms.lastSentTextMessageParams?.sentIntent?.let { listOf(it) }
            ?: sms.lastSentMultipartTextMessageParams?.sentIntents

    private fun <T : Any> waitFor(what: () -> T?): T {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            what()?.let { return it }
            Thread.sleep(10)
        }
        error("timed out")
    }

    @Test
    fun `a text the network took is reported as sent`() {
        val result = send("hello", Activity.RESULT_OK)

        assertTrue(result.message, result.success)
        assertTrue(result.message, result.message.startsWith("Sent a text to +4917604069017."))
    }

    @Test
    fun `a text the network refused is reported as not sent`() {
        val result = send("hello", SmsManager.RESULT_ERROR_GENERIC_FAILURE)

        assertFalse(result.message, result.success)
        assertTrue(result.message, result.message.contains("was not sent"))
    }

    @Test
    fun `no mobile service is named as the reason`() {
        val result = send("hello", SmsManager.RESULT_ERROR_NO_SERVICE)

        assertFalse(result.success)
        assertTrue(result.message, result.message.contains("no mobile service"))
    }

    @Test
    fun `a phone that refuses the text is not reported as a missing permission`() {
        ShadowSplittingSmsManager.refusal = SecurityException("not now")
        val granted = SmsTool(app).sendSms("+4917604069017", "hello")
        assertFalse(granted.message, granted.success)
        assertTrue(granted.message, granted.message.contains("was not sent"))
        assertEquals(null, granted.needsPermission)

        shadowOf(app).denyPermissions(Manifest.permission.SEND_SMS)
        assertEquals(Manifest.permission.SEND_SMS, SmsTool(app).sendSms("+4917604069017", "hello").needsPermission)
    }

    @Test
    fun `a long text that only partly went out is not reported as sent`() {
        val result = send("a".repeat(200), Activity.RESULT_OK, SmsManager.RESULT_ERROR_GENERIC_FAILURE)

        assertFalse(result.message, result.success)
        assertTrue(result.message, result.message.contains("Only 1 of 2 parts"))
    }
}
