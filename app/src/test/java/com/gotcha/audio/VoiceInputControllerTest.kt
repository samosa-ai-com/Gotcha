package com.gotcha.audio

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.gotcha.data.Settings
import com.gotcha.i18n.stringLookup
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.util.UUID

/**
 * The shared voice-input pipeline: a failed transcription keeps its file and
 * its sticky failure, Retry re-sends the SAME file, Cancel is the only delete,
 * and a fresh process re-reads the failure from disk.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VoiceInputControllerTest {

    private val application: Application = ApplicationProvider.getApplicationContext()
    private lateinit var root: File
    private lateinit var store: VoiceRecordingStore
    private lateinit var settings: Settings

    @Before
    fun setUp() {
        root = File(application.filesDir, "voice_controller_test_${UUID.randomUUID()}")
        store = VoiceRecordingStore(application, root)
        settings = Settings()
    }

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    private fun controller(scope: CoroutineScope) = VoiceInputController(
        store = store,
        settingsProvider = { settings },
        stringLookup = { application.stringLookup() },
        scope = scope
    )

    private fun newCapture(controller: VoiceInputController): VoiceCapture {
        val capture = controller.beginCapture(
            origin = VoiceOrigin.CHAT,
            provider = AudioProvider.API,
            model = "whisper-1",
            language = "en",
            contentType = "audio/m4a"
        )!!
        capture.file.writeBytes(ByteArray(8192) { 3 })
        return capture
    }

    @Test
    fun `a failed transcription keeps the audio and exposes a retryable failure`() = runTest {
        val voice = controller(this)
        val capture = newCapture(voice)
        val recording = voice.markCaptured(capture, 3200)

        var delivered: Result<String>? = null
        voice.transcribe(
            recording = recording,
            transcriber = { Result.failure(IOException("HTTP 500: the server broke")) },
            onResult = { delivered = it }
        )
        advanceUntilIdle()

        assertTrue("the recording must survive a failure", capture.file.isFile)
        assertEquals(1, store.load(recording.id)?.attempts)
        assertEquals(VoiceRecordingState.FAILED, store.load(recording.id)?.state)
        val state = voice.state(VoiceOrigin.CHAT)
        assertEquals(VoiceInputPhase.FAILED, state.phase)
        val failure = state.failure
        assertNotNull(failure)
        assertTrue("Retry must be offered while the audio exists", failure!!.canRetry)
        assertFalse(failure.requiresReRecord)
        assertTrue(failure.message.contains("Server error", ignoreCase = true))
        assertTrue(delivered!!.isFailure)
    }

    @Test
    fun `retry re-transcribes the same file and then deletes it`() = runTest {
        val voice = controller(this)
        val capture = newCapture(voice)
        val recording = voice.markCaptured(capture, 1000)
        voice.transcribe(recording, transcriber = { Result.failure(IOException("boom")) })
        advanceUntilIdle()
        val savedFile = store.audioFile(store.load(recording.id)!!)

        var transcribedFile: File? = null
        var delivered: String? = null
        val retried = voice.retry(
            recordingId = recording.id,
            onResult = { result -> delivered = result.getOrNull() },
            transcriber = { file ->
                transcribedFile = file
                Result.success("hello from the retry")
            }
        )
        advanceUntilIdle()

        assertTrue(retried)
        assertEquals(savedFile.absolutePath, transcribedFile?.absolutePath)
        assertEquals("hello from the retry", delivered)
        assertFalse("a confirmed hand-off deletes the audio", savedFile.exists())
        assertTrue(store.list().isEmpty())
        assertNull(voice.state(VoiceOrigin.CHAT).failure)
        assertEquals(VoiceInputPhase.IDLE, voice.state(VoiceOrigin.CHAT).phase)
    }

    @Test
    fun `an empty transcript is a failure, not a silent drop`() = runTest {
        val voice = controller(this)
        val capture = newCapture(voice)
        val recording = voice.markCaptured(capture, 1000)

        voice.transcribe(recording, transcriber = { Result.success("   ") })
        advanceUntilIdle()

        assertTrue("the audio is kept so it can be retried", capture.file.isFile)
        val failure = voice.state(VoiceOrigin.CHAT).failure
        assertNotNull(failure)
        assertTrue(failure!!.message.contains("returned no text", ignoreCase = true))
        assertTrue(failure.canRetry)
    }

    @Test
    fun `cancel deletes the recording and clears the failure`() = runTest {
        val voice = controller(this)
        val capture = newCapture(voice)
        val recording = voice.markCaptured(capture, 1000)
        voice.transcribe(recording, transcriber = { Result.failure(IOException("boom")) })
        advanceUntilIdle()
        assertTrue(capture.file.isFile)

        voice.cancel(recording.id)

        assertFalse(capture.file.exists())
        assertTrue(store.list().isEmpty())
        assertNull(voice.state(VoiceOrigin.CHAT).failure)
    }

    @Test
    fun `a recording left by an earlier process comes back with its failure`() = runTest {
        val seed = store.create(
            origin = VoiceOrigin.CHAT,
            provider = AudioProvider.API,
            model = "whisper-1",
            language = "en"
        )!!
        store.audioFile(seed).writeBytes(ByteArray(2048) { 4 })
        store.update(seed.id) {
            it.copy(
                state = VoiceRecordingState.FAILED,
                failure = StoredFailure(SttFailureType.AUTH.name),
                attempts = 2
            )
        }

        val voice = controller(this)

        val state = voice.state(VoiceOrigin.CHAT)
        assertEquals(VoiceInputPhase.FAILED, state.phase)
        assertNotNull(state.failure)
        assertEquals(seed.id, state.failure!!.recordingId)
        assertEquals(2, state.failure!!.attempts)
        assertTrue(state.failure!!.canRetry)
        assertTrue(store.audioFile(store.load(seed.id)!!).isFile)
    }

    @Test
    fun `a recognizer session has no audio, so retry asks to re-record`() = runTest {
        val voice = controller(this)
        val recording = voice.beginRecognizer(
            origin = VoiceOrigin.CHAT,
            provider = AudioProvider.ANDROID,
            model = "android",
            language = "en-US"
        )!!
        voice.fail(
            recording,
            SttFailures.fromSpeechCode(android.speech.SpeechRecognizer.ERROR_NETWORK, application.stringLookup()),
            partial = "half a sentence"
        )

        val failure = voice.state(VoiceOrigin.CHAT).failure
        assertNotNull(failure)
        assertFalse("there is no file to retry", failure!!.canRetry)
        assertTrue(failure.requiresReRecord)
        assertEquals("half a sentence", failure.partialTranscript)
        assertFalse(voice.retry(recording.id))
    }

    @Test
    fun `a pending failure can move to the chat when a call ends`() = runTest {
        val seed = store.create(
            origin = VoiceOrigin.CALL_PTT,
            provider = AudioProvider.API,
            model = "whisper-1",
            language = "en"
        )!!
        store.audioFile(seed).writeBytes(ByteArray(2048) { 5 })
        store.update(seed.id) {
            it.copy(state = VoiceRecordingState.FAILED, failure = StoredFailure(SttFailureType.NETWORK.name))
        }
        val voice = controller(this)
        assertNotNull(voice.state(VoiceOrigin.CALL_PTT).failure)

        voice.transfer(seed.id, VoiceOrigin.CHAT)

        assertNull(voice.state(VoiceOrigin.CALL_PTT).failure)
        assertNotNull(voice.state(VoiceOrigin.CHAT).failure)
        assertEquals(VoiceOrigin.CHAT, store.load(seed.id)?.origin)
        assertTrue(store.audioFile(seed).isFile)
    }

    @Test
    fun `a missing file is reported instead of pretending to transcribe`() = runTest {
        val voice = controller(this)
        val capture = newCapture(voice)
        val recording = voice.markCaptured(capture, 1000)
        capture.file.delete()

        var delivered: Result<String>? = null
        voice.transcribe(recording, transcriber = { Result.success("never") }, onResult = { delivered = it })
        advanceUntilIdle()

        assertTrue(delivered!!.isFailure)
        val failure = voice.state(VoiceOrigin.CHAT).failure
        assertNotNull(failure)
        assertFalse(failure!!.canRetry)
    }

    @Test
    fun `a second transcribe call does not start a duplicate job`() = runTest {
        val voice = controller(this)
        val capture = newCapture(voice)
        val recording = voice.markCaptured(capture, 1000)
        var calls = 0

        val failing: suspend (File) -> Result<String> = {
            calls++
            Result.failure(IOException("boom"))
        }
        voice.transcribe(recording, transcriber = failing)
        voice.transcribe(recording, transcriber = failing)
        advanceUntilIdle()

        assertEquals(1, calls)
    }

    @Test
    fun `the default transcriber reports missing configuration without losing audio`() {
        settings = Settings(sttProvider = AudioProvider.API, sttApiBaseUrl = "", sttApiModel = "whisper-1")
        // The default transcriber hops to Dispatchers.IO, which a TestScope does
        // not drive; poll instead of advancing virtual time.
        val voice = controller(CoroutineScope(SupervisorJob() + Dispatchers.Unconfined))
        val capture = newCapture(voice)
        val recording = voice.markCaptured(capture, 1000)
        voice.fail(recording, SttFailures.of(SttFailureType.SERVER, application.stringLookup()))
        assertTrue(voice.retry(recording.id))

        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline && voice.state(VoiceOrigin.CHAT).phase != VoiceInputPhase.FAILED) {
            Thread.sleep(20)
        }

        assertTrue("a config error must not delete the audio", capture.file.isFile)
        val failure = voice.state(VoiceOrigin.CHAT).failure
        assertNotNull(failure)
        assertTrue(failure!!.message.contains("isn't configured", ignoreCase = true))
    }
}
