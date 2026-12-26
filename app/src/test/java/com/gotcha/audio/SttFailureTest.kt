package com.gotcha.audio

import android.app.Application
import android.speech.SpeechRecognizer
import androidx.test.core.app.ApplicationProvider
import com.gotcha.i18n.stringLookup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.FileNotFoundException
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * Contract for [SttFailures]: every way a transcription can fail lands in a
 * category with a readable sentence, so no entry point has to invent one (or
 * swallow it).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SttFailureTest {

    private val strings = ApplicationProvider.getApplicationContext<Application>().stringLookup()

    @Test
    fun `recognizer codes keep their meaning`() {
        assertEquals(
            SttFailureType.NETWORK,
            SttFailures.fromSpeechCode(SpeechRecognizer.ERROR_NETWORK, strings).type
        )
        assertEquals(
            SttFailureType.TIMEOUT,
            SttFailures.fromSpeechCode(SpeechRecognizer.ERROR_NETWORK_TIMEOUT, strings).type
        )
        assertEquals(
            SttFailureType.AUDIO,
            SttFailures.fromSpeechCode(SpeechRecognizer.ERROR_AUDIO, strings).type
        )
        assertEquals(
            SttFailureType.SERVER,
            SttFailures.fromSpeechCode(SpeechRecognizer.ERROR_SERVER, strings).type
        )
        assertEquals(
            SttFailureType.CONFIG,
            SttFailures.fromSpeechCode(SpeechRecognizer.ERROR_CLIENT, strings).type
        )
        assertEquals(
            SttFailureType.NO_SPEECH,
            SttFailures.fromSpeechCode(SpeechRecognizer.ERROR_SPEECH_TIMEOUT, strings).type
        )
        assertEquals(
            SttFailureType.NO_MATCH,
            SttFailures.fromSpeechCode(SpeechRecognizer.ERROR_NO_MATCH, strings).type
        )
        assertEquals(
            SttFailureType.PERMISSION,
            SttFailures.fromSpeechCode(SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS, strings).type
        )
        assertEquals(
            SttFailureType.RATE_LIMITED,
            SttFailures.fromSpeechCode(SpeechRecognizer.ERROR_TOO_MANY_REQUESTS, strings).type
        )
        assertEquals(
            SttFailureType.CONFIG,
            SttFailures.fromSpeechCode(SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE, strings).type
        )
        assertEquals(
            SttFailureType.CANCELLED,
            SttFailures.fromSpeechCode(SttEngine.ERROR_CANCELLED, strings).type
        )
        assertEquals(SttFailureType.UNKNOWN, SttFailures.fromSpeechCode(12345, strings).type)
    }

    @Test
    fun `http statuses map to auth, size, rate-limit and server failures`() {
        assertEquals(SttFailureType.AUTH, SttFailures.fromHttpCode(401, null, strings).type)
        assertEquals(SttFailureType.AUTH, SttFailures.fromHttpCode(403, "nope", strings).type)
        assertEquals(SttFailureType.TIMEOUT, SttFailures.fromHttpCode(504, null, strings).type)
        assertEquals(SttFailureType.TOO_LARGE, SttFailures.fromHttpCode(413, null, strings).type)
        assertEquals(SttFailureType.RATE_LIMITED, SttFailures.fromHttpCode(429, null, strings).type)
        assertEquals(SttFailureType.SERVER, SttFailures.fromHttpCode(500, null, strings).type)
        assertEquals(SttFailureType.CONFIG, SttFailures.fromHttpCode(400, null, strings).type)
        assertEquals(413, SttFailures.fromHttpCode(413, null, strings).httpCode)
        assertTrue(SttFailures.fromHttpCode(500, null, strings).message.isNotBlank())
    }

    @Test
    fun `exceptions are classified instead of being shown raw`() {
        assertEquals(
            SttFailureType.TIMEOUT,
            SttFailures.fromThrowable(SocketTimeoutException("timeout"), strings).type
        )
        assertEquals(
            SttFailureType.NETWORK,
            SttFailures.fromThrowable(UnknownHostException("api.example"), strings).type
        )
        assertEquals(
            SttFailureType.AUTH,
            SttFailures.fromThrowable(IOException("HTTP 401: bad token"), strings).type
        )
        assertEquals(
            SttFailureType.SERVER,
            SttFailures.fromThrowable(AudioHttpException(503, "down"), strings).type
        )
        assertEquals(
            SttFailureType.TOO_LARGE,
            SttFailures.fromThrowable(AudioTooLargeException(900, 200), strings).type
        )
        assertEquals(
            SttFailureType.AUDIO,
            SttFailures.fromThrowable(AudioFileException(SttFailureType.AUDIO, "empty"), strings).type
        )
        assertEquals(
            SttFailureType.MISSING_AUDIO,
            SttFailures.fromThrowable(FileNotFoundException("gone"), strings).type
        )
        assertEquals(
            SttFailureType.PERMISSION,
            SttFailures.fromThrowable(SecurityException("no mic"), strings).type
        )
        assertEquals(
            SttFailureType.NO_SPEECH,
            SttFailures.fromThrowable(Exception("No speech detected"), strings).type
        )
        assertEquals(
            SttFailureType.CONFIG,
            SttFailures.fromThrowable(Exception("API not configured"), strings).type
        )
        assertEquals(SttFailureType.UNKNOWN, SttFailures.fromThrowable(null, strings).type)
    }

    @Test
    fun `a classified failure survives a Result without losing its type`() {
        val original = SttFailures.fromHttpCode(429, null, strings)
        val roundTrip = SttFailures.fromThrowable(SttFailureException(original), strings)
        assertEquals(SttFailureType.RATE_LIMITED, roundTrip.type)
        assertEquals(original.message, roundTrip.message)
    }

    @Test
    fun `stored failures re-render in the current language`() {
        val stored = StoredFailure(
            type = SttFailureType.AUTH.name,
            detail = "401",
            httpCode = 401
        )
        val failure = SttFailures.fromStored(stored, strings)
        assertEquals(SttFailureType.AUTH, failure.type)
        assertEquals(401, failure.httpCode)
        assertTrue(failure.message.isNotBlank())
        // An unknown name from a newer/older build must not crash the reader.
        assertEquals(
            SttFailureType.UNKNOWN,
            SttFailures.fromStored(StoredFailure(type = "NOT_A_TYPE"), strings).type
        )
    }

    @Test
    fun `silence is benign and real failures are not`() {
        assertTrue(
            SttEngine.isBenignSttError(
                SttFailureException(SttFailures.of(SttFailureType.NO_SPEECH, strings))
            )
        )
        assertTrue(
            SttEngine.isBenignSttError(
                SttFailureException(SttFailures.of(SttFailureType.NO_MATCH, strings))
            )
        )
        assertFalse(
            SttEngine.isBenignSttError(
                SttFailureException(SttFailures.of(SttFailureType.AUTH, strings))
            )
        )
    }

    @Test
    fun `retryability follows the category`() {
        assertTrue(SttFailureType.NETWORK.retryable)
        assertTrue(SttFailureType.TIMEOUT.retryable)
        assertTrue(SttFailureType.SERVER.retryable)
        assertFalse(SttFailureType.AUTH.retryable)
        assertFalse(SttFailureType.PERMISSION.retryable)
        assertFalse(SttFailureType.MISSING_AUDIO.retryable)
        assertFalse(SttFailureType.CANCELLED.retryable)
    }
}
