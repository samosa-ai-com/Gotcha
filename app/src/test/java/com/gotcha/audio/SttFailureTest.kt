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
    fun `a recovered API server failure keeps the HTTP message, not the device one`() {
        // The reported after-relaunch bug: sidecar FAILED / SERVER / HTTP 500
        // was rendered as "Device speech recognition server error".
        val live = SttFailures.fromHttpCode(500, "upstream boom", strings)
        val stored = live.stored(provider = AudioProvider.API.name)

        val recovered = SttFailures.fromStored(stored, strings)

        assertEquals(SttFailureType.SERVER, recovered.type)
        assertEquals(live.message, recovered.message)
        assertTrue(recovered.message.contains("500"))
        assertFalse(recovered.message.contains("Device speech", ignoreCase = true))
        assertEquals(500, recovered.httpCode)
        assertTrue("a saved recording is retryable", recovered.retryable)
    }

    @Test
    fun `a sidecar from before the provider field still recovers the HTTP message`() {
        // 3bd93f05 wrote no provider; the status alone must be enough.
        val stored = StoredFailure(
            type = SttFailureType.SERVER.name,
            detail = "upstream boom",
            httpCode = 500
        )

        val recovered = SttFailures.fromStored(stored, strings)

        assertEquals(SttFailures.fromHttpCode(500, "upstream boom", strings).message, recovered.message)
        assertFalse(recovered.message.contains("Device speech", ignoreCase = true))
    }

    @Test
    fun `an API server failure without a status is not called a device error`() {
        val stored = StoredFailure(
            type = SttFailureType.SERVER.name,
            provider = AudioProvider.SAMOSA_AI.name
        )

        val recovered = SttFailures.fromStored(stored, strings)

        assertEquals(strings(com.gotcha.R.string.voice_error_server), recovered.message)
        assertFalse(recovered.message.contains("Device speech", ignoreCase = true))
        assertTrue(recovered.retryable)
    }

    @Test
    fun `recovered API network, auth, empty and unknown failures stay accurate`() {
        val network = SttFailures.fromStored(
            StoredFailure(type = SttFailureType.NETWORK.name, provider = AudioProvider.API.name),
            strings
        )
        assertEquals(SttFailureType.NETWORK, network.type)
        assertEquals(SttFailures.of(SttFailureType.NETWORK, strings).message, network.message)
        assertTrue(network.retryable)

        val auth = SttFailures.fromStored(
            StoredFailure(
                type = SttFailureType.AUTH.name,
                httpCode = 401,
                provider = AudioProvider.API.name
            ),
            strings
        )
        assertEquals(SttFailureType.AUTH, auth.type)
        assertEquals(SttFailures.fromHttpCode(401, null, strings).message, auth.message)
        assertFalse("a credential problem is not retryable as-is", auth.retryable)

        val empty = SttFailures.fromStored(
            StoredFailure(type = SttFailureType.EMPTY_TRANSCRIPT.name, provider = AudioProvider.API.name),
            strings
        )
        assertEquals(SttFailures.of(SttFailureType.EMPTY_TRANSCRIPT, strings).message, empty.message)

        val unknown = SttFailures.fromStored(
            StoredFailure(type = SttFailureType.UNKNOWN.name, provider = AudioProvider.API.name),
            strings
        )
        assertEquals(SttFailures.of(SttFailureType.UNKNOWN, strings).message, unknown.message)
    }

    @Test
    fun `a recovered device recognizer failure keeps its wording`() {
        val live = SttFailures.fromSpeechCode(SpeechRecognizer.ERROR_SERVER, strings)
        val stored = live.stored(provider = AudioProvider.ANDROID.name)

        val recovered = SttFailures.fromStored(stored, strings)

        assertEquals(live.message, recovered.message)
        assertEquals(SpeechRecognizer.ERROR_SERVER, recovered.recognizerCode)
        assertTrue(recovered.message.contains("Device speech", ignoreCase = true))

        // A code-less device failure keeps the legacy type-based sentence.
        val legacy = SttFailures.fromStored(StoredFailure(type = SttFailureType.CONFIG.name), strings)
        assertEquals(SttFailures.messageFor(SttFailureType.CONFIG, strings), legacy.message)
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
        assertFalse(SttFailureType.EMPTY_AUDIO.retryable)
        assertFalse(SttFailureType.MISSING_AUDIO.retryable)
        assertFalse(SttFailureType.CANCELLED.retryable)
    }

    @Test
    fun `empty recording stop is classified distinctly from recorder error`() {
        val zeroByte = java.io.File.createTempFile("empty-stop", ".m4a")
        try {
            val withError = SttFailures.fromEmptyStop(
                RecordingStop(zeroByte, RuntimeException("stop failed")),
                strings
            )
            assertEquals(SttFailureType.EMPTY_AUDIO, withError.type)
            assertEquals(strings(com.gotcha.R.string.voice_error_empty_recording), withError.message)
            assertEquals("stop failed", withError.detail)
            assertFalse(withError.retryable)

            val cleanNoFile = SttFailures.fromEmptyStop(RecordingStop(null, null), strings)
            assertEquals(SttFailureType.EMPTY_AUDIO, cleanNoFile.type)
            assertEquals("no audio captured", cleanNoFile.detail)

            val errorNoFile = SttFailures.fromEmptyStop(
                RecordingStop(null, RuntimeException("recorder broke")),
                strings
            )
            assertEquals(SttFailureType.AUDIO, errorNoFile.type)
            assertEquals("recorder broke", errorNoFile.detail)
        } finally {
            zeroByte.delete()
        }
    }

    @Test
    fun `card messages stay concise and single-line across all failure types`() {
        for (type in SttFailureType.entries) {
            val failure = SttFailures.of(type, strings, detail = "technical stacktrace detail")
            val retryableCard = SttFailures.cardMessage(
                failure = failure,
                audioAvailable = true,
                recordingHasAudio = true,
                fileExists = true,
                strings = strings
            )
            val reRecordCard = SttFailures.cardMessage(
                failure = failure,
                audioAvailable = false,
                recordingHasAudio = false,
                fileExists = false,
                strings = strings
            )
            for (msg in listOf(retryableCard, reRecordCard)) {
                assertTrue("$type produced blank message", msg.isNotBlank())
                assertFalse("$type produced multiline message: $msg", msg.contains('\n'))
                assertTrue("$type message too long (${msg.length}): $msg", msg.length <= 60)
                assertFalse("$type leaked diagnostic detail: $msg", msg.contains("stacktrace"))
            }
        }

        // Zero-byte audio file left behind after a SERVER failure reports empty recording.
        assertEquals(
            strings(com.gotcha.R.string.voice_error_empty_recording),
            SttFailures.cardMessage(
                failure = SttFailures.fromHttpCode(500, "boom", strings),
                audioAvailable = false,
                recordingHasAudio = true,
                fileExists = true,
                strings = strings
            )
        )
        // Missing audio file left behind after a SERVER failure reports missing recording.
        assertEquals(
            strings(com.gotcha.R.string.voice_error_missing_audio),
            SttFailures.cardMessage(
                failure = SttFailures.fromHttpCode(500, "boom", strings),
                audioAvailable = false,
                recordingHasAudio = true,
                fileExists = false,
                strings = strings
            )
        )
        // Blank transcript wording is distinct from empty recording wording.
        assertEquals(
            strings(com.gotcha.R.string.voice_error_empty_transcript),
            SttFailures.cardMessage(
                failure = SttFailures.of(SttFailureType.EMPTY_TRANSCRIPT, strings),
                audioAvailable = true,
                recordingHasAudio = true,
                fileExists = true,
                strings = strings
            )
        )
        assertEquals(
            strings(com.gotcha.R.string.voice_error_retry_or_cancel),
            SttFailures.cardMessage(
                failure = SttFailures.fromHttpCode(500, "boom", strings),
                audioAvailable = true,
                recordingHasAudio = true,
                fileExists = true,
                strings = strings
            )
        )
        assertEquals(
            strings(com.gotcha.R.string.voice_error_try_again_or_cancel),
            SttFailures.cardMessage(
                failure = SttFailures.fromSpeechCode(SpeechRecognizer.ERROR_NETWORK, strings),
                audioAvailable = false,
                recordingHasAudio = false,
                fileExists = false,
                strings = strings
            )
        )
    }
}
